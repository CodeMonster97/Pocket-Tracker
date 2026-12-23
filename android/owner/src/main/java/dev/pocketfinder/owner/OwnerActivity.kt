package dev.pocketfinder.owner

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * PocketFinder Owner: a dark, map-first owner dashboard for Android.
 *
 * It talks to the same owner API as the React dashboard (JWT bearer token, HTTPS only).
 * The session token lives in app-private SharedPreferences; no password is stored.
 */
class OwnerActivity : Activity() {

    private enum class Sheet { NONE, DEVICES, ADD, SETTINGS, REMOVE }
    private enum class BannerKind { ERROR, WARN, INFO }

    companion object {
        private const val MAP_BASE_URL = "https://appassets.androidplatform.net/"
    }

    private lateinit var root: FrameLayout
    private lateinit var api: ApiClient
    private lateinit var prefs: SharedPreferences
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ticker = Ticker { onTick() }
    private var resumed = false

    // ---------------------------------------------------------------- state

    private var token: String? = null
    private var email: String = ""
    private val devices = mutableListOf<Device>()
    private var selectedId: String? = null
    private var viewState: DeviceView? = null
    private var polling = false
    private var finding = false
    private var loadingDevices = false
    private var errorText: String? = null
    private var pollDeadline = 0L
    private var pollGeneration = 0
    private var pollRunnable: Runnable? = null
    private var waitingStartedAt = 0L
    private var backendHealth: String? = null

    private val waiting: Boolean
        get() = finding || polling || viewState?.request?.status == "pending"

    // ---------------------------------------------------------------- auth refs

    private var authMode = "login"
    private var authBusy = false
    private var authNotice: String? = null
    private var authEmailField: EditText? = null
    private var authPasswordField: EditText? = null
    private var authSecretField: EditText? = null
    private var authSecretWrap: LinearLayout? = null
    private var authPasswordLabel: TextView? = null
    private var authHint: TextView? = null
    private var authErrorText: TextView? = null
    private var authSubmitBtn: LinearLayout? = null
    private var authTabLogin: TextView? = null
    private var authTabRegister: TextView? = null

    // ---------------------------------------------------------------- main refs

    private var mapWebView: WebView? = null
    private var mapPageReady = false
    private var markerShown = false
    private var mapPadTop = -1
    private var mapPadBottom = -1
    private var devicePillHost: FrameLayout? = null
    private var recenterHost: FrameLayout? = null
    private var panelScroll: MaxHeightScrollView? = null
    private var panelContent: LinearLayout? = null
    private var sheetHost: FrameLayout? = null
    private var sheet: Sheet = Sheet.NONE
    private var removeTargetId: String? = null
    private var lastLocatedKey: String? = null

    private var panelAgeText: TextView? = null
    private var panelAgeLocation: LocationInfo? = null
    private var panelElapsedText: TextView? = null
    private var pulseView: PulseView? = null

    // ---------------------------------------------------------------- lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        api = ApiClient(BuildConfig.OWNER_BACKEND_URL)
        prefs = getSharedPreferences("owner_session", MODE_PRIVATE)

        root = FrameLayout(this).apply { setBackgroundColor(Palette.BG) }
        setContentView(root)
        applyWindowInsets()

        token = prefs.getString("token", null)
        email = prefs.getString("email", "").orEmpty()
        if (!token.isNullOrBlank()) {
            showMain()
            loadDevices(preferId = null)
        } else {
            showAuth(null)
        }
    }

    private fun applyWindowInsets() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT
        }
        if (Build.VERSION.SDK_INT >= 29) {
            window.isNavigationBarContrastEnforced = false
        }
        if (Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        mapWebView?.onResume()
        ticker.start()
    }

    override fun onPause() {
        ticker.stop()
        if (resumed) {
            mapWebView?.onPause()
        }
        resumed = false
        super.onPause()
    }

    override fun onDestroy() {
        stopPolling()
        ticker.stop()
        releaseMap()
        super.onDestroy()
    }

    /** Stop the Google Maps JavaScript WebView and clear its references. */
    private fun releaseMap() {
        mapWebView?.let { web ->
            if (resumed) web.onPause()
            web.stopLoading()
            web.removeAllViews()
            web.destroy()
        }
        mapWebView = null
        mapPageReady = false
        markerShown = false
        mapPadTop = -1
        mapPadBottom = -1
        removeTargetId = null
        lastLocatedKey = null
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (sheet != Sheet.NONE) {
            closeSheet()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    private fun onTick() {
        if (mapWebView == null) return
        if (waiting) {
            panelElapsedText?.text = elapsedCopy()
        }
        val loc = panelAgeLocation
        val tv = panelAgeText
        val dev = selectedDevice()
        if (loc != null && tv != null && dev != null) {
            tv.text = ageLineText(dev, loc)
        }
    }

    // ================================================================ AUTH

    private fun showAuth(notice: String?) {
        stopPolling()
        finding = false
        polling = false
        authNotice = notice
        sheet = Sheet.NONE
        removeTargetId = null
        sheetHost?.removeAllViews()
        sheetHost?.visibility = View.GONE
        sheetHost = null

        releaseMap()
        devicePillHost = null
        recenterHost = null
        panelScroll = null
        panelContent = null
        panelAgeText = null
        panelAgeLocation = null
        panelElapsedText = null
        pulseView?.setActive(false)
        pulseView = null
        lastLocatedKey = null

        clearAuthRefs()
        authMode = "login"
        authBusy = false
        authNotice = notice

        root.removeAllViews()
        root.addView(GlowBackgroundView(this), FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(22), dp(44), dp(22), dp(28))
        }
        scroll.addView(content, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(scroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        content.addView(brandBadge(this, 66))
        content.addView(textView("PocketFinder", 30f, Palette.TEXT, bold = true).margin(top = 16))
        content.addView(
            textView("OWNER DASHBOARD", 10.5f, Palette.CYAN, medium = true).apply { letterSpacing = 0.2f }.margin(top = 6)
        )
        content.addView(
            textView("Locate your Android phone privately, only when you ask.", 13f, Palette.MUTED).apply {
                gravity = Gravity.CENTER
                setLineSpacing(dpf(2f), 1f)
            }.margin(top = 10)
        )

        if (!notice.isNullOrBlank()) {
            content.addView(
                bannerView(notice, BannerKind.WARN),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(16) }
            )
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Palette.SURFACE, 24f, Palette.BORDER)
            setPadding(dp(18), dp(18), dp(18), dp(18))
            elevation = dpf(10)
            clipToOutline = true
        }
        content.addView(
            card,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(22) }
        )

        // Segmented tabs
        val tabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(Palette.SURFACE_2, 14f, Palette.BORDER_SOFT)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        val loginTab = TextView(this).apply {
            text = "Sign in"
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(11), dp(6), dp(11))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (authMode != "login") {
                    authMode = "login"
                    clearAuthError()
                    applyAuthMode()
                }
            }
        }
        val registerTab = TextView(this).apply {
            text = "Create account"
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(11), dp(6), dp(11))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (authMode != "register") {
                    authMode = "register"
                    clearAuthError()
                    applyAuthMode()
                }
            }
        }
        authTabLogin = loginTab
        authTabRegister = registerTab
        tabs.addView(loginTab, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        tabs.addView(registerTab, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        card.addView(tabs, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Email
        card.addView(labelView("Email").margin(top = 16))
        val emailInput = editText(
            "you@example.com",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            EditorInfo.IME_ACTION_NEXT
        ).apply {
            setAutofillHints(View.AUTOFILL_HINT_EMAIL_ADDRESS)
            setOnEditorActionListener { _, _, _ ->
                authPasswordField?.requestFocus()
                false
            }
        }
        authEmailField = emailInput
        card.addView(
            emailInput,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) }
        )

        // Password
        val passLabel = labelView("Password")
        authPasswordLabel = passLabel
        card.addView(passLabel.margin(top = 14))
        val passwordInput = editText(
            "Enter your password",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            EditorInfo.IME_ACTION_DONE
        ).apply {
            setAutofillHints(View.AUTOFILL_HINT_PASSWORD)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    if (authMode == "login") submitAuth() else authSecretField?.requestFocus()
                    true
                } else {
                    false
                }
            }
        }
        authPasswordField = passwordInput
        card.addView(
            passwordInput,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) }
        )

        // Registration secret (register only)
        val secretWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        secretWrap.addView(
            textView("REGISTRATION SECRET (ONLY IF YOUR SERVER REQUIRES ONE)", 10.5f, Palette.MUTED, medium = true)
                .apply { letterSpacing = 0.08f }
        )
        val secretInput = editText(
            "Optional",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            EditorInfo.IME_ACTION_DONE
        ).apply {
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    submitAuth()
                    true
                } else {
                    false
                }
            }
        }
        authSecretField = secretInput
        authSecretWrap = secretWrap
        secretWrap.addView(
            secretInput,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) }
        )
        card.addView(
            secretWrap,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14) }
        )

        // Inline error banner
        val err = TextView(this).apply {
            text = ""
            style(12.5f, Color.parseColor("#FCA5A5"))
            setLineSpacing(dpf(2f), 1f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(Palette.RED.alpha(28), 12f, Palette.RED.alpha(90))
            visibility = View.GONE
        }
        authErrorText = err
        card.addView(
            err,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14) }
        )

        // Submit
        val submit = pillButton(
            "Sign in",
            { submitAuth() },
            gradient = Palette.GRADIENT,
            heightDp = 54,
            radiusDp = 16f,
            sizeSp = 15.5f
        )
        authSubmitBtn = submit
        card.addView(
            submit,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(16) }
        )

        // Register hint
        val hint = textView(
            "Account creation is only open for the first owner, or with your server's registration secret. " +
                "Single-owner servers link newly installed phones to this account automatically.",
            11.5f,
            Palette.MUTED
        ).apply {
            setLineSpacing(dpf(2f), 1f)
            visibility = View.GONE
        }
        authHint = hint
        card.addView(
            hint,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) }
        )

        // Footer
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(4), 0, dp(4), 0)
        }
        footer.addView(iconView(R.drawable.ic_lock, Palette.MUTED, 13))
        footer.addView(
            textView("HTTPS only  ·  Location is shared only when you ask.", 11f, Palette.MUTED).apply {
                layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(6) }
            }
        )
        content.addView(
            footer,
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(18) }
        )
        content.addView(
            textView("Owner app ${BuildConfig.VERSION_NAME}", 10f, Palette.MUTED.alpha(160))
                .apply { gravity = Gravity.CENTER }.margin(top = 8),
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
        )

        applyAuthMode()
    }

    private fun clearAuthRefs() {
        authEmailField = null
        authPasswordField = null
        authSecretField = null
        authSecretWrap = null
        authPasswordLabel = null
        authHint = null
        authErrorText = null
        authSubmitBtn = null
        authTabLogin = null
        authTabRegister = null
    }

    private fun applyAuthMode() {
        val login = authMode == "login"
        styleTab(authTabLogin, login)
        styleTab(authTabRegister, !login)
        authSecretWrap?.visibility = if (login) View.GONE else View.VISIBLE
        authPasswordLabel?.text = if (login) "PASSWORD" else "PASSWORD (10+ CHARACTERS)"
        authHint?.visibility = if (login) View.GONE else View.VISIBLE
        buttonLabel(authSubmitBtn)?.text = when {
            authBusy -> "Please wait…"
            login -> "Sign in"
            else -> "Create account"
        }
        val btn = authSubmitBtn
        if (btn != null) {
            btn.isEnabled = !authBusy
            btn.isClickable = !authBusy
            btn.alpha = if (authBusy) 0.7f else 1f
        }
    }

    private fun styleTab(tv: TextView?, active: Boolean) {
        tv ?: return
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        tv.typeface = Typeface.create("sans-serif", if (active) Typeface.BOLD else Typeface.NORMAL)
        tv.setTextColor(if (active) Color.parseColor("#EAF2FF") else Palette.MUTED)
        tv.background = if (active) {
            rounded(Palette.ACCENT.alpha(48), 11f, Palette.ACCENT.alpha(120))
        } else {
            null
        }
    }

    private fun submitAuth() {
        if (authBusy) return
        val emailText = authEmailField?.text?.toString()?.trim().orEmpty()
        val pass = authPasswordField?.text?.toString().orEmpty()
        val secretText = authSecretField?.text?.toString().orEmpty()

        if (!emailText.contains("@") || emailText.length < 3) {
            showAuthError("Enter a valid email address.")
            return
        }
        if (pass.isEmpty()) {
            showAuthError("Enter your password.")
            return
        }
        if (authMode == "register" && pass.length < 10) {
            showAuthError("Password must be at least 10 characters.")
            return
        }
        hideKeyboard()
        clearAuthError()
        authBusy = true
        applyAuthMode()

        val callback: (AuthResponse?, ApiError?) -> Unit = { res, err ->
            if (!isFinishing && !isDestroyed) {
                if (res != null) {
                    authBusy = false
                    onSignedIn(res)
                } else {
                    authBusy = false
                    applyAuthMode()
                    showAuthError(authErrorMessage(err))
                }
            }
        }
        if (authMode == "login") {
            api.login(emailText, pass, callback)
        } else {
            api.register(emailText, pass, secretText, callback)
        }
    }

    private fun onSignedIn(res: AuthResponse) {
        token = res.token
        email = res.email.ifBlank { authEmailField?.text?.toString()?.trim().orEmpty() }
        prefs.edit().putString("token", token).putString("email", email).apply()
        authNotice = null
        authBusy = false
        showMain()
        loadDevices(preferId = null)
    }

    private fun showAuthError(message: String) {
        val tv = authErrorText ?: return
        tv.text = message
        tv.visibility = View.VISIBLE
    }

    private fun clearAuthError() {
        val tv = authErrorText ?: return
        tv.text = ""
        tv.visibility = View.GONE
    }

    private fun authErrorMessage(err: ApiError?): String {
        if (err == null) return "Something went wrong. Try again."
        return when (err.code) {
            "NETWORK" -> Errors.explain("NETWORK")
            "UNAUTHORIZED", "FORBIDDEN", "BAD_REQUEST", "EMAIL_TAKEN", "RATE_LIMITED" ->
                err.message.ifBlank { Errors.explain(err.code, err.message) }
            else -> Errors.explain(err.code, err.message)
        }
    }

    private fun signOut() {
        stopPolling()
        token = null
        email = ""
        prefs.edit().clear().apply()
        devices.clear()
        selectedId = null
        viewState = null
        errorText = null
        finding = false
        waitingStartedAt = 0L
        backendHealth = null
        showAuth(null)
    }

    private fun expireSession() {
        if (mapWebView == null) return
        stopPolling()
        token = null
        email = ""
        prefs.edit().clear().apply()
        devices.clear()
        selectedId = null
        viewState = null
        errorText = null
        finding = false
        waitingStartedAt = 0L
        showAuth("Your session has expired. Sign in again.")
    }

    // ================================================================ MAIN

    private fun selectedDevice(): Device? = devices.firstOrNull { it.id == selectedId }

    private fun showMain() {
        stopPolling()
        finding = false
        polling = false
        errorText = null
        sheet = Sheet.NONE
        removeTargetId = null

        clearAuthRefs()
        releaseMap()
        root.removeAllViews()

        val web = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#EEF1F6"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(false)
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.builtInZoomControls = false
            settings.displayZoomControls = false
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    // Keep map clicks inside the map; never navigate the main frame away.
                    return request?.isForMainFrame != false
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    if (view != null && mapWebView === view) initMapPage(view)
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(message: ConsoleMessage?): Boolean {
                    if (message != null) {
                        Log.d("PFMap", "${message.message()} (${message.sourceId()}:${message.lineNumber()})")
                    }
                    return true
                }
            }
            setOnLongClickListener { true }
        }
        mapWebView = web
        mapPageReady = false
        markerShown = false
        mapPadTop = -1
        mapPadBottom = -1
        lastLocatedKey = null
        root.addView(web, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        val html = try {
            assets.open("owner_map.html").bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            ""
        }
        if (html.isNotBlank()) {
            web.loadDataWithBaseURL(MAP_BASE_URL, html, "text/html", "utf-8", null)
        } else {
            Log.e("PFMap", "owner_map.html is missing from APK assets")
        }

        // Soft gradients so overlays stay readable over the map.
        val topFade = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#EE070B14"), Color.parseColor("#99070B14"), Color.TRANSPARENT)
            )
            isClickable = false
        }
        root.addView(topFade, FrameLayout.LayoutParams(MATCH_PARENT, dp(220), Gravity.TOP))

        val bottomFade = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(Color.parseColor("#E6070B14"), Color.parseColor("#66070B14"), Color.TRANSPARENT)
            )
            isClickable = false
        }
        root.addView(bottomFade, FrameLayout.LayoutParams(MATCH_PARENT, dp(340), Gravity.BOTTOM))

        // Top bar
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), 0)
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(brandBadge(this, 40))
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(textView("PocketFinder", 19f, Palette.TEXT, bold = true))
        titleCol.addView(
            textView("OWNER DASHBOARD", 9.5f, Palette.CYAN, medium = true)
                .apply { letterSpacing = 0.16f }
                .margin(top = 2)
        )
        header.addView(
            titleCol,
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(10) }
        )
        val settingsBtn = circleButton(R.drawable.ic_settings, Palette.TEXT_2) { showSheet(Sheet.SETTINGS) }
        header.addView(settingsBtn, LinearLayout.LayoutParams(dp(42), dp(42)))
        top.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val pillHost = FrameLayout(this)
        devicePillHost = pillHost
        top.addView(
            pillHost,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14) }
        )
        root.addView(top, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))

        // Floating recenter button (above the bottom panel)
        val recenter = FrameLayout(this).apply {
            setPadding(0, 0, dp(16), 0)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM).apply {
                bottomMargin = dp(320)
            }
        }
        val recenterBtn = FrameLayout(this).apply {
            background = ripple(rounded(Palette.SURFACE, 16f, Palette.BORDER))
            elevation = dpf(8)
            clipToOutline = true
            isClickable = true
            isFocusable = true
            contentDescription = "Center map on phone"
            setOnClickListener { recenterMap() }
        }
        recenterBtn.addView(
            iconView(R.drawable.ic_my_location, Palette.CYAN, 22),
            FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER)
        )
        recenter.addView(
            recenterBtn,
            FrameLayout.LayoutParams(dp(48), dp(48), Gravity.END or Gravity.CENTER_VERTICAL)
        )
        recenterHost = recenter
        root.addView(recenter)

        // Bottom panel
        val panel = MaxHeightScrollView(this).apply {
            maxHeightFraction = 0.68f
            background = rounded(Color.parseColor("#0E1729"), 24f, Palette.BORDER)
            clipToOutline = true
            elevation = dpf(14)
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = false
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(16))
        }
        panel.addView(content, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        panelContent = content
        panelScroll = panel
        root.addView(
            panel,
            FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM).apply {
                marginStart = dp(10)
                marginEnd = dp(10)
                bottomMargin = dp(10)
            }
        )
        panel.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> layoutRecenter() }

        // Full-screen sheet host. Elevation must exceed the bottom panel's 14dp,
        // otherwise Android draws the elevated lookup panel above the sheet.
        val host = FrameLayout(this).apply {
            visibility = View.GONE
            elevation = dpf(40)
        }
        sheetHost = host
        root.addView(host, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        renderMain()
    }

    private fun initMapPage(web: WebView) {
        if (mapWebView !== web || mapPageReady) return
        val styleJson = try {
            resources.openRawResource(R.raw.map_style).bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            "[]"
        }
        mapPageReady = true
        web.evaluateJavascript(
            "window.PFMap && window.PFMap.init(" +
                JSONObject.quote(BuildConfig.MAPS_API_KEY) + "," +
                JSONObject.quote(styleJson) + ")",
            null
        )
        renderMap(selectedDevice())
        renderRecenter()
    }

    private fun mapJs(script: String) {
        val web = mapWebView ?: return
        if (!mapPageReady) return
        web.evaluateJavascript(script, null)
    }

    private fun jsNumber(value: Double): String = if (value.isFinite()) value.toString() else "0"

    private fun renderMain() {
        if (mapWebView == null) return
        val dev = selectedDevice()
        renderPill(dev)
        renderPanel(dev)
        renderMap(dev)
        renderRecenter()
        // Do not rebuild an open sheet here: polling calls renderMain() every second
        // while locating, which would reset the device picker mid-tap.
    }

    // ---------------------------------------------------------------- device pill

    private fun renderPill(dev: Device?) {
        val host = devicePillHost ?: return
        host.removeAllViews()
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(12), dp(12))
            background = ripple(rounded(Palette.SURFACE, 18f, Palette.BORDER))
            elevation = dpf(8)
            clipToOutline = true
            isClickable = true
            isFocusable = true
        }
        val iconWrap = FrameLayout(this).apply {
            background = rounded(Palette.ACCENT.alpha(34), 12f)
        }
        iconWrap.addView(
            iconView(R.drawable.ic_phone, Palette.CYAN, 20),
            FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
        )
        row.addView(iconWrap, LinearLayout.LayoutParams(dp(38), dp(38)))

        val name: String
        val status: String
        val dotColor: Int
        if (dev != null) {
            name = dev.displayName
            val seen = dev.lastSeenAt?.let { Formats.parseIsoMillis(it) }?.let {
                "seen " + Formats.age(((System.currentTimeMillis() - it) / 1000).coerceAtLeast(0))
            }
            status = if (dev.pushReady) {
                listOfNotNull("Push ready", seen).joinToString(" · ")
            } else {
                "Push not ready · open Compass"
            }
            dotColor = if (dev.pushReady) Palette.GREEN else Palette.AMBER
        } else if (loadingDevices) {
            name = "Checking for linked phones…"
            status = "Looking up your account"
            dotColor = Palette.CYAN
        } else {
            name = "No phone linked"
            status = "Tap to link your phone"
            dotColor = Palette.AMBER
        }

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(
            textView(name, 15f, Palette.TEXT, bold = true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        )
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        statusRow.addView(dot(dotColor, 7))
        statusRow.addView(
            textView(status, 11.5f, Palette.MUTED).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(6) }
        )
        col.addView(
            statusRow,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(3) }
        )
        row.addView(
            col,
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(11) }
        )

        if (devices.size > 1) {
            val count = textView(devices.size.toString(), 11f, Palette.TEXT_2, medium = true).apply {
                gravity = Gravity.CENTER
                background = rounded(Palette.SURFACE_3, 10f)
            }
            row.addView(count, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(6) })
        }
        row.addView(iconView(R.drawable.ic_chevron_down, Palette.MUTED, 20))

        row.setOnClickListener {
            if (loadingDevices && devices.isEmpty()) {
                loadDevices(preferId = null)
            } else {
                showSheet(Sheet.DEVICES)
            }
        }
        host.addView(row, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    // ---------------------------------------------------------------- bottom panel

    private fun renderPanel(dev: Device?) {
        val content = panelContent ?: return
        pulseView?.setActive(false)
        pulseView = null
        panelAgeText = null
        panelAgeLocation = null
        panelElapsedText = null
        content.removeAllViews()
        content.addView(handleBar())

        val err = errorText
        if (err != null) {
            content.addView(bannerView(err, BannerKind.ERROR), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            content.addView(space(this, 12))
        }

        when {
            loadingDevices && dev == null -> buildLoadingPanel(content)
            dev == null -> buildNoDevicePanel(content)
            waiting -> buildWaitingPanel(content, dev)
            else -> {
                val req = viewState?.request
                val loc = viewState?.location
                when {
                    req == null -> buildIdlePanel(content, dev)
                    req.status == "completed" && loc != null -> buildResultPanel(content, dev, req, loc)
                    req.status == "completed" -> buildFailedPanel(
                        content, dev, "No location stored",
                        "The lookup completed but no location was stored. Try again.", null
                    )
                    req.status == "failed" -> buildFailedPanel(
                        content, dev, "Lookup failed",
                        Errors.explain(req.errorCode, req.errorMessage), req.errorCode
                    )
                    req.status == "expired" -> buildFailedPanel(
                        content, dev, "No answer in time",
                        Errors.explain("REQUEST_EXPIRED"), "REQUEST_EXPIRED"
                    )
                    else -> buildIdlePanel(content, dev)
                }
            }
        }

        panelScroll?.post { layoutRecenter() }
    }

    private fun buildLoadingPanel(c: LinearLayout) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val pb = ProgressBar(this).apply {
            indeterminateTintList = ColorStateList.valueOf(Palette.ACCENT)
        }
        row.addView(pb, LinearLayout.LayoutParams(dp(28), dp(28)))
        row.addView(
            textView("Checking for linked phones…", 14f, Palette.TEXT_2, medium = true).margin(start = 12)
        )
        c.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        c.addView(
            textView("Looking up devices linked to $email.", 12f, Palette.MUTED).margin(top = 8),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        )
    }

    private fun buildNoDevicePanel(c: LinearLayout) {
        val radar = PulseView(this)
        c.addView(
            radar,
            LinearLayout.LayoutParams(dp(86), dp(86)).apply { gravity = Gravity.CENTER_HORIZONTAL }
        )
        c.addView(
            textView("Link your phone", 21f, Palette.TEXT, bold = true)
                .apply { gravity = Gravity.CENTER }
                .margin(top = 10),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        )
        c.addView(
            textView(
                "Install Compass on your Android phone and open it once. On a single-owner server it registers and links to this account automatically.",
                13f,
                Palette.MUTED
            ).apply {
                gravity = Gravity.CENTER
                setLineSpacing(dpf(2f), 1f)
            }.margin(top = 6),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        )
        c.addView(space(this, 14))

        val steps = listOf(
            "Install and open Compass on the phone",
            "Allow precise location access",
            "Refresh here — your phone appears automatically"
        )
        val stepWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Palette.SURFACE_2, 16f, Palette.BORDER_SOFT)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        steps.forEachIndexed { i, s ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val num = textView("${i + 1}", 12f, Palette.CYAN, bold = true).apply {
                gravity = Gravity.CENTER
                background = rounded(Palette.ACCENT.alpha(36), 10f, Palette.ACCENT.alpha(90))
            }
            row.addView(num, LinearLayout.LayoutParams(dp(24), dp(24)))
            row.addView(
                textView(s, 12.5f, Palette.TEXT_2).margin(start = 10),
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
            )
            stepWrap.addView(
                row,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    if (i < steps.lastIndex) bottomMargin = dp(10)
                }
            )
        }
        c.addView(stepWrap, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        c.addView(space(this, 14))

        c.addView(
            pillButton(
                "Refresh devices",
                { loadDevices(preferId = null) },
                gradient = Palette.GRADIENT,
                iconRes = R.drawable.ic_refresh,
                heightDp = 52,
                radiusDp = 16f,
                sizeSp = 15f
            ),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        )
        c.addView(space(this, 8))
        c.addView(
            pillButton(
                "Add device with code",
                { showSheet(Sheet.ADD) },
                gradient = null,
                fill = Palette.SURFACE_2,
                stroke = Palette.BORDER,
                iconRes = R.drawable.ic_link,
                iconTint = Palette.CYAN,
                heightDp = 48,
                radiusDp = 15f,
                sizeSp = 14f
            ),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        )
        c.addView(
            textView("Manual codes are only needed when auto-link is disabled on your server.", 11f, Palette.MUTED)
                .apply { gravity = Gravity.CENTER }
                .margin(top = 10),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        )
    }

    private fun buildIdlePanel(c: LinearLayout, dev: Device) {
        c.addView(textView("Ready when you are", 21f, Palette.TEXT, bold = true))
        c.addView(
            textView(
                "Ask ${dev.shortName} for its current location. Compass stays asleep until you tap Find.",
                13f,
                Palette.MUTED
            ).apply { setLineSpacing(dpf(2f), 1f) }.margin(top = 6),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        )
        c.addView(space(this, 12))

        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Palette.SURFACE_2, 16f, Palette.BORDER_SOFT)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val pushRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        pushRow.addView(dot(if (dev.pushReady) Palette.GREEN else Palette.AMBER, 8))
        pushRow.addView(
            textView(
                if (dev.pushReady) "Push ready" else "Push not ready — open Compass on the phone once",
                13f,
                if (dev.pushReady) Palette.TEXT else Palette.AMBER,
                medium = true
            ).margin(start = 8)
        )
        statusCard.addView(pushRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        val details = dev.detailsLine
        if (details.isNotBlank()) {
            statusCard.addView(
                textView(details, 11.5f, Palette.MUTED).margin(top = 5),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            )
        }
        val problems = mutableListOf<String>()
        if (!dev.finePermission) problems.add("Precise location is not granted on the phone.")
        if (!dev.backgroundPermission) problems.add("Background location is not granted — lookups may fail while idle.")
        if (!dev.locationEnabled) problems.add("Location services are turned off on the phone.")
        for (p in problems) {
            statusCard.addView(
                textView("•  $p", 12f, Palette.AMBER).margin(top = 6),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            )
        }
        c.addView(statusCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        c.addView(space(this, 16))

        c.addView(
            pillButton(
                "Find my phone",
                { findPhone() },
                gradient = Palette.GRADIENT,
                iconRes = R.drawable.ic_pin,
                heightDp = 54,
                radiusDp = 16f,
                sizeSp = 16f
            ),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        )
        c.addView(
            textView("Uses a high-priority push and one fresh GPS fix.", 11f, Palette.MUTED)
                .apply { gravity = Gravity.CENTER }
                .margin(top = 10),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        )
    }

    private fun buildWaitingPanel(c: LinearLayout, dev: Device) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val pulse = PulseView(this).apply { setActive(true) }
        pulseView = pulse
        row.addView(pulse, LinearLayout.LayoutParams(dp(76), dp(76)))
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(
            textView("Locating ${dev.shortName}…", 20f, Palette.TEXT, bold = true).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
        )
        col.addView(
            textView(
                "Waking the phone and waiting for a fresh GPS fix. This usually takes 5–30 seconds.",
                12.5f,
                Palette.MUTED
            ).apply { setLineSpacing(dpf(2f), 1f) }.margin(top = 6)
        )
        row.addView(
            col,
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(12) }
        )
        c.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val elapsed = textView(elapsedCopy(), 12f, Palette.CYAN, medium = true)
        panelElapsedText = elapsed
        c.addView(elapsed.margin(top = 8), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        c.addView(space(this, 14))

        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(Palette.ACCENT)
        }
        c.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, dp(6)))
        c.addView(space(this, 14))

        val disabled = pillButton(
            "Locating…",
            {},
            gradient = null,
            fill = Palette.SURFACE_3,
            textColor = Palette.MUTED,
            iconRes = R.drawable.ic_pin,
            iconTint = Palette.MUTED,
            heightDp = 54,
            radiusDp = 16f,
            sizeSp = 16f
        ).apply {
            isEnabled = false
            isClickable = false
        }
        c.addView(disabled, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        c.addView(
            textView("The request stops by itself if the phone doesn't answer.", 11f, Palette.MUTED)
                .apply { gravity = Gravity.CENTER }
                .margin(top = 10),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        )
    }

    private fun elapsedCopy(): String {
        val s = ((System.currentTimeMillis() - waitingStartedAt) / 1000).coerceAtLeast(0)
        return when {
            s < 3 -> "Starting secure lookup…"
            s < 60 -> "Waiting $s s · usually 5–30 s"
            else -> "Still waiting · ${s / 60} min ${s % 60} s"
        }
    }

    private fun buildResultPanel(c: LinearLayout, dev: Device, req: RequestInfo, loc: LocationInfo) {
        val capturedMs = Formats.parseIsoMillis(loc.capturedAt)
        val ageSeconds = if (capturedMs != null) {
            ((System.currentTimeMillis() - capturedMs) / 1000).coerceAtLeast(0)
        } else {
            loc.ageSeconds
        }
        val fresh = !loc.isCached && ageSeconds <= 30
        val acc = accuracyLabel(loc.accuracy)

        // Header
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(textView("Phone located", 21f, Palette.TEXT, bold = true))
        val chips = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        chips.addView(tagView(if (fresh) "Fresh fix" else "Cached fix", if (fresh) Palette.GREEN else Palette.AMBER))
        chips.addView(tagView(acc.first, acc.second).margin(start = 8))
        titleCol.addView(
            chips,
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(8) }
        )
        head.addView(titleCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val refresh = circleButton(R.drawable.ic_refresh, Palette.TEXT_2, 36) { loadView(dev.id) }
        head.addView(
            refresh,
            LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginStart = dp(8) }
        )
        c.addView(head, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val ageLine = textView(ageLineText(dev, loc), 12f, Palette.MUTED)
        panelAgeText = ageLine
        panelAgeLocation = loc
        c.addView(
            ageLine,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) }
        )

        if (!fresh) {
            c.addView(
                bannerView(
                    "This position wasn't acquired just now. It is shown with its real timestamp, not as a live location.",
                    BannerKind.WARN
                ),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) }
            )
        }
        if (loc.requestId != null && req.id != null && loc.requestId != req.id) {
            c.addView(
                bannerView(
                    "This position is from an earlier lookup, not the one that just finished.",
                    BannerKind.WARN
                ),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) }
            )
        }
        c.addView(space(this, 12))

        // Coordinates card
        val coordCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(Palette.SURFACE_2, 16f, Palette.BORDER_SOFT)
            setPadding(dp(14), dp(12), dp(10), dp(12))
        }
        val coordRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val latCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        latCol.addView(labelView("Latitude"))
        latCol.addView(
            textView("%.6f".format(LocaleHolder.US, loc.latitude), 16.5f, Palette.TEXT, medium = true)
                .margin(top = 3)
        )
        val lonCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        lonCol.addView(labelView("Longitude"))
        lonCol.addView(
            textView("%.6f".format(LocaleHolder.US, loc.longitude), 16.5f, Palette.TEXT, medium = true)
                .margin(top = 3)
        )
        coordRow.addView(latCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        coordRow.addView(lonCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        coordCard.addView(coordRow, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        val copyBtn = FrameLayout(this).apply {
            background = ripple(rounded(Palette.SURFACE_3, 12f, Palette.BORDER))
            isClickable = true
            isFocusable = true
            contentDescription = "Copy coordinates"
            setOnClickListener { copyCoordinates(loc) }
        }
        copyBtn.addView(
            iconView(R.drawable.ic_copy, Palette.CYAN, 18),
            FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
        )
        coordCard.addView(
            copyBtn,
            LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginStart = dp(8) }
        )
        c.addView(coordCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        c.addView(space(this, 10))

        // Stats
        val stats = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        stats.addView(
            statTile("Accuracy", accuracyValue(loc.accuracy)),
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        )
        stats.addView(spaceH(8))
        stats.addView(
            statTile("Battery", loc.batteryPercentage?.let { "$it%" } ?: "—"),
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        )
        stats.addView(spaceH(8))
        val provider = loc.provider.replaceFirstChar { it.uppercase() }.take(10)
        stats.addView(
            statTile("Provider", provider.ifBlank { "Unknown" }),
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        )
        c.addView(stats, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val extra = buildList {
            loc.altitude?.let { add("Altitude ${Math.round(it)} m") }
            loc.speed?.let { add("Speed ${"%.1f".format(LocaleHolder.US, it * 3.6)} km/h") }
            loc.bearing?.let { add("Bearing ${Math.round(it)}°") }
        }
        if (extra.isNotEmpty()) {
            c.addView(
                textView(extra.joinToString("  ·  "), 11.5f, Palette.MUTED).margin(top = 8),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            )
        }
        c.addView(space(this, 14))

        // Actions
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        actions.addView(
            pillButton(
                "Find again",
                { findPhone() },
                gradient = Palette.GRADIENT,
                iconRes = R.drawable.ic_pin,
                heightDp = 50,
                radiusDp = 15f,
                sizeSp = 14f
            ),
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        )
        actions.addView(spaceH(10))
        actions.addView(
            pillButton(
                "Open in Maps",
                { openInMaps(loc) },
                gradient = null,
                fill = Palette.SURFACE_2,
                stroke = Palette.BORDER,
                iconRes = R.drawable.ic_nav,
                iconTint = Palette.CYAN,
                heightDp = 50,
                radiusDp = 15f,
                sizeSp = 14f
            ),
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        )
        c.addView(actions, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun ageLineText(dev: Device, loc: LocationInfo): String {
        val capturedMs = Formats.parseIsoMillis(loc.capturedAt)
        val age = if (capturedMs != null) {
            ((System.currentTimeMillis() - capturedMs) / 1000).coerceAtLeast(0)
        } else {
            loc.ageSeconds
        }
        val parts = mutableListOf("Captured ${Formats.age(age)}", "via ${loc.provider}")
        loc.batteryPercentage?.let { parts.add("battery $it%") }
        return parts.joinToString("  ·  ")
    }

    private fun buildFailedPanel(c: LinearLayout, dev: Device, title: String, message: String, code: String?) {
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(
            textView(title, 21f, Palette.TEXT, bold = true),
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        )
        if (!code.isNullOrBlank()) {
            head.addView(tagView(code, Palette.RED))
        }
        c.addView(head, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        c.addView(
            bannerView(message, BannerKind.ERROR),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) }
        )
        val compassHint = when (code) {
            "PERMISSION_DENIED", "BACKGROUND_PERMISSION_DENIED", "LOCATION_DISABLED",
            "APPROXIMATE_ONLY", "FGS_BLOCKED" ->
                "Open Compass on the phone and fix this setting, then try again."
            else -> null
        }
        if (compassHint != null) {
            c.addView(
                textView(compassHint, 12.5f, Palette.TEXT_2).margin(top = 10),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            )
        }
        c.addView(space(this, 16))
        c.addView(
            pillButton(
                "Try again",
                { findPhone() },
                gradient = Palette.GRADIENT,
                iconRes = R.drawable.ic_refresh,
                heightDp = 52,
                radiusDp = 16f,
                sizeSp = 15f
            ),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        )
        c.addView(
            textView(
                "Checking ${dev.shortName} · ${if (dev.pushReady) "push ready" else "push not ready"}",
                11f,
                Palette.MUTED
            ).apply { gravity = Gravity.CENTER }.margin(top = 10),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        )
    }

    private fun accuracyLabel(accuracy: Double): Pair<String, Int> {
        val a = accuracy.coerceAtLeast(0.0)
        return when {
            a <= 10.0 -> "±${if (a < 10.0) "%.1f".format(LocaleHolder.US, a) else Math.round(a).toString()} m · precise" to Palette.GREEN
            a <= 30.0 -> "±${Math.round(a)} m · good" to Palette.CYAN
            a <= 100.0 -> "±${Math.round(a)} m · usable" to Palette.AMBER
            a <= 1000.0 -> "±${Math.round(a)} m · low accuracy" to Palette.AMBER
            else -> "±${"%.1f".format(LocaleHolder.US, a / 1000.0)} km · approximate" to Palette.RED
        }
    }

    private fun accuracyValue(accuracy: Double): String {
        val a = accuracy.coerceAtLeast(0.0)
        return when {
            a < 10.0 -> "±${"%.1f".format(LocaleHolder.US, a)} m"
            a < 1000.0 -> "±${Math.round(a)} m"
            else -> "±${"%.1f".format(LocaleHolder.US, a / 1000.0)} km"
        }
    }

    private fun statTile(label: String, value: String): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(Palette.SURFACE_2, 14f, Palette.BORDER_SOFT)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        addView(labelView(label), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(
            textView(value, 14f, Palette.TEXT, bold = true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4) }
        )
    }

    private fun copyCoordinates(loc: LocationInfo) {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("PocketFinder coordinates", loc.coordsText))
        Toast.makeText(this, "Coordinates copied", Toast.LENGTH_SHORT).show()
    }

    private fun openInMaps(loc: LocationInfo) {
        val uri = Uri.parse(
            "geo:${loc.latitude},${loc.longitude}?q=${loc.latitude},${loc.longitude}(${Uri.encode("Phone location")})"
        )
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: Exception) {
            Toast.makeText(this, "No maps app is available", Toast.LENGTH_SHORT).show()
        }
    }

    // ---------------------------------------------------------------- map

    /** Keep the camera target clear of the top bar and bottom panel in the map page. */
    private fun applyMapPadding() {
        if (!mapPageReady) return
        // WebView CSS pixels are density-independent pixels; convert Android px to dp.
        val density = resources.displayMetrics.density
        val top = (dp(146) / density).roundToInt()
        val bottomPx = (panelScroll?.height?.takeIf { it > 0 } ?: dp(220)) + dp(28)
        val bottom = (bottomPx / density).roundToInt()
        if (mapPadTop == top && mapPadBottom == bottom) return
        mapPadTop = top
        mapPadBottom = bottom
        mapJs("window.PFMap && window.PFMap.setInsets(${jsNumber(top.toDouble())},${jsNumber(bottom.toDouble())})")
    }

    private fun renderMap(dev: Device?) {
        if (mapWebView == null || !mapPageReady) return
        val req = viewState?.request
        val loc = viewState?.location
        val show = dev != null && !waiting && req?.status == "completed" && loc != null
        if (!show || loc == null || req == null || dev == null) {
            if (markerShown) {
                mapJs("window.PFMap && window.PFMap.clearMarker()")
                markerShown = false
            }
            lastLocatedKey = null
            return
        }

        val key = dev.id + ":" + req.id + ":" + loc.capturedAt
        val animate = lastLocatedKey != key
        mapJs(
            "window.PFMap && window.PFMap.showMarker(" +
                jsNumber(loc.latitude) + "," + jsNumber(loc.longitude) + "," +
                jsNumber(loc.accuracy) + "," + animate + ")"
        )
        markerShown = true
        lastLocatedKey = key
    }

    private fun renderRecenter() {
        val host = recenterHost ?: return
        val loc = viewState?.location
        val show = sheet == Sheet.NONE && selectedDevice() != null && !waiting &&
            viewState?.request?.status == "completed" && loc != null
        host.visibility = if (show) View.VISIBLE else View.GONE
        layoutRecenter()
    }

    private fun layoutRecenter() {
        val host = recenterHost ?: return
        val panelHeight = panelScroll?.height ?: 0
        val lp = host.layoutParams as? FrameLayout.LayoutParams ?: return
        val want = panelHeight + dp(14)
        if (lp.bottomMargin != want) {
            lp.bottomMargin = want
            host.layoutParams = lp
        }
        applyMapPadding()
    }

    private fun recenterMap() {
        val loc = viewState?.location ?: return
        mapJs("window.PFMap && window.PFMap.recenter(${jsNumber(loc.latitude)},${jsNumber(loc.longitude)})")
    }

    // ---------------------------------------------------------------- sheets

    private fun showSheet(kind: Sheet) {
        if (mapWebView == null) return
        if (kind != Sheet.REMOVE) removeTargetId = null
        sheet = kind
        renderSheet()
        renderRecenter()
        if (kind == Sheet.ADD) {
            sheetHost?.post {
                val input = sheetHost?.findViewWithTag<EditText>("claim_input")
                input?.requestFocus()
                val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    private fun closeSheet() {
        val host = sheetHost ?: return
        sheet = Sheet.NONE
        removeTargetId = null
        host.animate().cancel()
        host.removeAllViews()
        host.visibility = View.GONE
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(host.windowToken, 0)
        renderRecenter()
    }

    private fun renderSheet() {
        val host = sheetHost ?: return
        host.animate().cancel()
        host.removeAllViews()
        if (sheet == Sheet.NONE) {
            host.visibility = View.GONE
            return
        }
        host.bringToFront()
        host.visibility = View.VISIBLE
        host.alpha = 1f

        val scrim = View(this).apply {
            setBackgroundColor(Color.parseColor("#B3050812"))
            isClickable = true
            setOnClickListener { closeSheet() }
        }
        host.addView(scrim, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        val card = MaxHeightScrollView(this).apply {
            maxHeightFraction = 0.78f
            background = rounded(Color.parseColor("#0E1729"), 26f, Palette.BORDER)
            clipToOutline = true
            elevation = dpf(18)
            isClickable = true
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(18))
        }
        card.addView(inner, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        when (sheet) {
            Sheet.DEVICES -> buildDevicesSheet(inner)
            Sheet.ADD -> buildAddSheet(inner)
            Sheet.SETTINGS -> buildSettingsSheet(inner)
            Sheet.REMOVE -> buildRemoveSheet(inner)
            Sheet.NONE -> Unit
        }

        host.addView(
            card,
            FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM).apply {
                marginStart = dp(10)
                marginEnd = dp(10)
                bottomMargin = dp(10)
            }
        )
        card.translationY = dpf(36).toFloat()
        card.alpha = 0f
        card.animate()
            .translationY(0f)
            .alpha(1f)
            .setDuration(220)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
            .start()
    }

    private fun buildSheetHeader(inner: LinearLayout, title: String, subtitle: String?) {
        inner.addView(handleBar())
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(textView(title, 20f, Palette.TEXT, bold = true))
        if (!subtitle.isNullOrBlank()) {
            col.addView(
                textView(subtitle, 12.5f, Palette.MUTED).margin(top = 4),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            )
        }
        row.addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val close = circleButton(R.drawable.ic_close, Palette.TEXT_2, 36) { closeSheet() }
        row.addView(close, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginStart = dp(10) })
        inner.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun buildDevicesSheet(inner: LinearLayout) {
        buildSheetHeader(inner, "Your devices", "Choose which phone to locate.")
        inner.addView(space(this, 14))

        if (devices.isEmpty()) {
            inner.addView(
                bannerView(
                    "No phone is linked yet. Open Compass on the phone once; on a single-owner server it links automatically.",
                    BannerKind.INFO
                ),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            )
            inner.addView(space(this, 12))
        } else {
            devices.forEach { d ->
                val selected = d.id == selectedId
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = ripple(
                        rounded(
                            if (selected) Palette.SURFACE_2 else Color.TRANSPARENT,
                            16f,
                            if (selected) Palette.ACCENT.alpha(120) else Palette.BORDER_SOFT
                        )
                    )
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        closeSheet()
                        selectDevice(d.id)
                    }
                }
                val iconWrap = FrameLayout(this).apply {
                    background = rounded(
                        if (selected) Palette.ACCENT.alpha(42) else Palette.SURFACE_3,
                        12f
                    )
                }
                iconWrap.addView(
                    iconView(R.drawable.ic_phone, if (selected) Palette.CYAN else Palette.MUTED, 20),
                    FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
                )
                row.addView(iconWrap, LinearLayout.LayoutParams(dp(38), dp(38)))

                val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                col.addView(
                    textView(d.displayName, 14.5f, Palette.TEXT, bold = true).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
                )
                val seen = d.lastSeenAt?.let { Formats.parseIsoMillis(it) }?.let {
                    "seen " + Formats.age(((System.currentTimeMillis() - it) / 1000).coerceAtLeast(0))
                }
                val status = listOfNotNull(
                    if (d.pushReady) "Push ready" else "Push not ready",
                    seen
                ).joinToString(" · ")
                col.addView(
                    textView(status, 11.5f, Palette.MUTED).margin(top = 3),
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
                )
                row.addView(
                    col,
                    LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(11) }
                )
                if (selected) {
                    val check = FrameLayout(this).apply {
                        background = rounded(Palette.ACCENT.alpha(42), 14f)
                    }
                    check.addView(
                        iconView(R.drawable.ic_check, Palette.CYAN, 17),
                        FrameLayout.LayoutParams(dp(17), dp(17), Gravity.CENTER)
                    )
                    row.addView(check, LinearLayout.LayoutParams(dp(28), dp(28)))
                }
                val remove = FrameLayout(this).apply {
                    background = ripple(
                        rounded(Palette.RED.alpha(24), 12f, Palette.RED.alpha(70)),
                        Palette.RED.alpha(60)
                    )
                    isClickable = true
                    isFocusable = true
                    contentDescription = "Remove ${d.displayName}"
                    setOnClickListener {
                        removeTargetId = d.id
                        showSheet(Sheet.REMOVE)
                    }
                }
                remove.addView(
                    iconView(R.drawable.ic_delete, Palette.RED, 17),
                    FrameLayout.LayoutParams(dp(17), dp(17), Gravity.CENTER)
                )
                row.addView(
                    remove,
                    LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginStart = dp(8) }
                )
                inner.addView(
                    row,
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) }
                )
            }
        }

        inner.addView(divider(this).margin(top = 4, bottom = 12))
        inner.addView(
            actionRow(
                R.drawable.ic_link,
                "Add device with code",
                "Link manually with an 8-character claim code",
                Palette.CYAN
            ) { showSheet(Sheet.ADD) },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        )
    }

    private fun buildRemoveSheet(inner: LinearLayout) {
        val target = devices.firstOrNull { it.id == removeTargetId }
        if (target == null) {
            buildSheetHeader(inner, "Remove device", null)
            inner.addView(space(this, 12))
            inner.addView(
                bannerView("That phone is no longer linked to your account.", BannerKind.WARN),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            )
            inner.addView(
                pillButton(
                    "Close",
                    { closeSheet() },
                    gradient = null,
                    fill = Palette.SURFACE_2,
                    textColor = Palette.TEXT_2,
                    stroke = Palette.BORDER,
                    heightDp = 48,
                    radiusDp = 15f,
                    sizeSp = 14f
                ),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14) }
            )
            return
        }

        buildSheetHeader(inner, "Remove device?", target.displayName)
        inner.addView(space(this, 12))
        inner.addView(
            bannerView(
                "This unlinks the phone from your account and deletes its stored locations and lookup history. The phone can link again when Compass is opened.",
                BannerKind.WARN
            ),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        )

        val errorView = TextView(this).apply {
            text = ""
            style(12.5f, Color.parseColor("#FCA5A5"))
            setLineSpacing(dpf(2f), 1f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(Palette.RED.alpha(28), 12f, Palette.RED.alpha(90))
            visibility = View.GONE
        }
        inner.addView(
            errorView,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) }
        )

        val removeBtn = pillButton(
            "Remove device",
            {},
            gradient = null,
            fill = Palette.RED.alpha(34),
            textColor = Color.parseColor("#FCA5A5"),
            stroke = Palette.RED.alpha(150),
            iconRes = R.drawable.ic_delete,
            iconTint = Palette.RED,
            heightDp = 52,
            radiusDp = 16f,
            sizeSp = 15f
        )
        val removeLabel = buttonLabel(removeBtn)
        inner.addView(
            removeBtn,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14) }
        )

        val cancelBtn = pillButton(
            "Cancel",
            { closeSheet() },
            gradient = null,
            fill = Palette.SURFACE_2,
            textColor = Palette.TEXT_2,
            stroke = Palette.BORDER,
            heightDp = 48,
            radiusDp = 15f,
            sizeSp = 14f
        )
        inner.addView(
            cancelBtn,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) }
        )

        var busy = false
        fun setBusy(b: Boolean) {
            busy = b
            removeBtn.isEnabled = !b
            removeBtn.isClickable = !b
            cancelBtn.isEnabled = !b
            cancelBtn.isClickable = !b
            removeBtn.alpha = if (b) 0.65f else 1f
            cancelBtn.alpha = if (b) 0.65f else 1f
            removeLabel?.text = if (b) "Removing…" else "Remove device"
        }

        removeBtn.setOnClickListener {
            if (busy) return@setOnClickListener
            val t = token
            if (t == null) {
                errorView.text = "Your session has expired. Sign in again."
                errorView.visibility = View.VISIBLE
                return@setOnClickListener
            }
            errorView.visibility = View.GONE
            setBusy(true)
            val removedId = target.id
            api.removeDevice(t, removedId) { ok, err ->
                if (isFinishing || isDestroyed) return@removeDevice
                if (err?.status == 401) {
                    expireSession()
                    return@removeDevice
                }
                if (err != null || ok != true) {
                    setBusy(false)
                    errorView.text = if (err != null) {
                        Errors.explain(err.code, err.message)
                    } else {
                        "Could not remove the device. Try again."
                    }
                    errorView.visibility = View.VISIBLE
                    return@removeDevice
                }
                closeSheet()
                val wasSelected = selectedId == removedId
                devices.removeAll { it.id == removedId }
                if (wasSelected) {
                    stopPolling()
                    finding = false
                    polling = false
                    selectedId = devices.firstOrNull()?.id
                    viewState = null
                    lastLocatedKey = null
                    errorText = null
                    waitingStartedAt = 0L
                    selectedId?.let { loadView(it) }
                    renderMain()
                }
                Toast.makeText(this, "Device removed", Toast.LENGTH_SHORT).show()
                loadDevices(preferId = selectedId)
            }
        }
    }

    private fun buildAddSheet(inner: LinearLayout) {
        buildSheetHeader(inner, "Add a device", "Enter the 8-character claim code for the phone.")
        inner.addView(labelView("8-character code").margin(top = 16))

        val input = editText(
            "ABCD2345",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
            EditorInfo.IME_ACTION_DONE
        ).apply {
            filters = arrayOf(InputFilter.LengthFilter(8), InputFilter.AllCaps())
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            tag = "claim_input"
            style(20f, Palette.TEXT, medium = true, mono = true)
            letterSpacing = 0.18f
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(16), dp(15), dp(16), dp(15))
        }
        inner.addView(
            input,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) }
        )

        val errorView = TextView(this).apply {
            text = ""
            style(12.5f, Color.parseColor("#FCA5A5"))
            setLineSpacing(dpf(2f), 1f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(Palette.RED.alpha(28), 12f, Palette.RED.alpha(90))
            visibility = View.GONE
        }
        inner.addView(
            errorView,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) }
        )

        val btn = pillButton(
            "Link device",
            {},
            gradient = Palette.GRADIENT,
            iconRes = R.drawable.ic_link,
            heightDp = 52,
            radiusDp = 16f,
            sizeSp = 15f
        )
        val btnLabel = buttonLabel(btn)
        inner.addView(
            btn,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14) }
        )

        var busy = false

        fun showErr(msg: String) {
            errorView.text = msg
            errorView.visibility = View.VISIBLE
        }

        fun setBusy(b: Boolean) {
            busy = b
            btn.isEnabled = !b
            btn.isClickable = !b
            btn.alpha = if (b) 0.65f else 1f
            btnLabel?.text = if (b) "Linking…" else "Link device"
        }

        fun doSubmit() {
            if (busy) return
            val t = token
            if (t == null) {
                showErr("Your session has expired. Sign in again.")
                return
            }
            val code = input.text.toString().trim().uppercase()
            if (code.length != 8) {
                showErr("Enter the 8-character code shown for the phone.")
                return
            }
            hideKeyboard()
            errorView.visibility = View.GONE
            setBusy(true)
            api.claim(t, code) { device, err ->
                if (isFinishing || isDestroyed) return@claim
                setBusy(false)
                if (err?.status == 401) {
                    expireSession()
                    return@claim
                }
                if (device != null) {
                    closeSheet()
                    loadDevices(preferId = device.id)
                } else {
                    showErr(claimErrorMessage(err))
                }
            }
        }

        btn.setOnClickListener { doSubmit() }
        input.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_DONE ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                doSubmit()
                true
            } else {
                false
            }
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (errorView.visibility == View.VISIBLE) errorView.visibility = View.GONE
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        inner.addView(
            textView(
                "On a single-owner server, new phones link automatically — no code is needed.",
                11f,
                Palette.MUTED
            ).apply { gravity = Gravity.CENTER }.margin(top = 12),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        )
    }

    private fun claimErrorMessage(err: ApiError?): String {
        if (err == null) return "Something went wrong. Try again."
        return when (err.code) {
            "CLAIM_INVALID" -> Errors.explain("CLAIM_INVALID")
            "NETWORK" -> Errors.explain("NETWORK")
            "BAD_REQUEST", "RATE_LIMITED", "FORBIDDEN", "UNAUTHORIZED" ->
                err.message.ifBlank { Errors.explain(err.code, err.message) }
            else -> Errors.explain(err.code, err.message)
        }
    }

    private fun buildSettingsSheet(inner: LinearLayout) {
        buildSheetHeader(inner, "Settings", null)
        inner.addView(space(this, 14))

        // Account card
        val account = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(Palette.SURFACE_2, 18f, Palette.BORDER_SOFT)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        account.addView(avatarView(this, email, 46))
        val accCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        accCol.addView(
            textView(email.ifBlank { "Owner account" }, 14f, Palette.TEXT, bold = true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        )
        val signedRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        signedRow.addView(dot(Palette.GREEN, 7))
        signedRow.addView(
            textView("Signed in · owner account", 11.5f, Palette.MUTED).margin(start = 6),
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
        )
        accCol.addView(
            signedRow,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4) }
        )
        account.addView(
            accCol,
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(12) }
        )
        inner.addView(account, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        inner.addView(space(this, 14))

        inner.addView(
            actionRow(
                R.drawable.ic_refresh,
                "Refresh devices",
                "Re-check phones linked to this account",
                Palette.CYAN
            ) {
                closeSheet()
                loadDevices(preferId = selectedId)
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        )
        inner.addView(space(this, 8))

        // Backend health row with updatable subtitle
        val healthSubtitle = textView(
            backendHealth ?: "Tap to check connection",
            11.5f,
            if (backendHealth != null) Palette.GREEN else Palette.MUTED
        )
        var checkingHealth = false
        val healthRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = ripple(rounded(Palette.SURFACE_2, 16f, Palette.BORDER_SOFT))
            isClickable = true
            isFocusable = true
        }
        val healthIconWrap = FrameLayout(this).apply { background = rounded(Palette.GREEN.alpha(28), 12f) }
        healthIconWrap.addView(
            iconView(R.drawable.ic_lock, Palette.GREEN, 20),
            FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
        )
        healthRow.addView(healthIconWrap, LinearLayout.LayoutParams(dp(38), dp(38)))
        val healthCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        healthCol.addView(textView("Backend status", 14.5f, Palette.TEXT, medium = true))
        healthCol.addView(
            healthSubtitle,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(3) }
        )
        healthRow.addView(
            healthCol,
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(11) }
        )
        healthRow.addView(
            iconView(R.drawable.ic_chevron_down, Palette.MUTED, 18).apply { rotation = -90f },
            LinearLayout.LayoutParams(dp(18), dp(18))
        )
        healthRow.setOnClickListener {
            if (checkingHealth) return@setOnClickListener
            checkingHealth = true
            healthSubtitle.text = "Checking…"
            healthSubtitle.setTextColor(Palette.MUTED)
            api.health { msg, err ->
                checkingHealth = false
                if (isFinishing || isDestroyed) return@health
                val result = msg ?: Errors.explain(err?.code, err?.message)
                backendHealth = result
                if (sheet == Sheet.SETTINGS) {
                    healthSubtitle.text = result
                    healthSubtitle.setTextColor(
                        if (result.startsWith("Backend online")) Palette.GREEN else Palette.AMBER
                    )
                }
            }
        }
        inner.addView(healthRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        inner.addView(space(this, 8))

        inner.addView(
            actionRow(
                R.drawable.ic_link,
                "Add device with code",
                "Link a phone manually with a claim code",
                Palette.CYAN
            ) { showSheet(Sheet.ADD) },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        )
        inner.addView(space(this, 8))

        inner.addView(
            actionRow(
                R.drawable.ic_logout,
                "Sign out",
                "Remove this session from the app",
                Palette.RED,
                titleColor = Palette.RED
            ) {
                closeSheet()
                signOut()
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        )

        inner.addView(
            textView("PocketFinder Owner ${BuildConfig.VERSION_NAME}", 11f, Palette.MUTED)
                .apply { gravity = Gravity.CENTER }
                .margin(top = 16),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        )
        val host = BuildConfig.OWNER_BACKEND_URL.removePrefix("https://").removePrefix("http://").trimEnd('/')
        inner.addView(
            textView(host, 10f, Palette.MUTED.alpha(160)).apply {
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
            }.margin(top = 3),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        )
    }

    private fun actionRow(
        iconRes: Int,
        title: String,
        subtitle: String?,
        tint: Int,
        titleColor: Int = Palette.TEXT,
        onClick: () -> Unit
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(12), dp(12), dp(12), dp(12))
        background = ripple(rounded(Palette.SURFACE_2, 16f, Palette.BORDER_SOFT))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }

        val iconWrap = FrameLayout(this@OwnerActivity).apply { background = rounded(tint.alpha(28), 12f) }
        iconWrap.addView(
            iconView(iconRes, tint, 20),
            FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
        )
        addView(iconWrap, LinearLayout.LayoutParams(dp(38), dp(38)))

        val col = LinearLayout(this@OwnerActivity).apply { orientation = LinearLayout.VERTICAL }
        col.addView(textView(title, 14.5f, titleColor, medium = true))
        if (!subtitle.isNullOrBlank()) {
            col.addView(
                textView(subtitle, 11.5f, Palette.MUTED).margin(top = 3),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            )
        }
        addView(
            col,
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(11) }
        )
        addView(
            iconView(R.drawable.ic_chevron_down, Palette.MUTED, 18).apply { rotation = -90f },
            LinearLayout.LayoutParams(dp(18), dp(18))
        )
    }

    // ================================================================ NETWORK ACTIONS

    private fun loadDevices(preferId: String?) {
        val t = token ?: return
        loadingDevices = true
        if (mapWebView != null) {
            renderPill(selectedDevice())
            if (devices.isEmpty()) {
                renderPanel(null)
            }
        }
        api.me(t) { me, err ->
            if (isFinishing || isDestroyed) return@me
            loadingDevices = false
            if (err != null) {
                if (err.status == 401) {
                    expireSession()
                    return@me
                }
                errorText = Errors.explain(err.code, err.message)
                if (mapWebView != null) renderMain()
                return@me
            }
            if (me == null) {
                loadingDevices = false
                return@me
            }
            devices.clear()
            devices.addAll(me.devices)
            if (me.email.isNotBlank()) {
                email = me.email
                prefs.edit().putString("email", email).apply()
            }
            val want = preferId ?: selectedId
            val newSelected = if (want != null && devices.any { it.id == want }) {
                want
            } else {
                devices.firstOrNull()?.id
            }
            errorText = null
            if (newSelected != selectedId) {
                selectedId = newSelected
                viewState = null
                waitingStartedAt = 0L
                lastLocatedKey = null
                stopPolling()
                if (newSelected != null) {
                    renderMain()
                    loadView(newSelected)
                } else {
                    renderMain()
                }
            } else {
                if (selectedId != null) {
                    val d = selectedDevice()
                    val old = viewState
                    if (d != null && old != null) viewState = old.copy(device = d)
                }
                renderMain()
            }
        }
    }

    private fun selectDevice(id: String) {
        if (id == selectedId) return
        selectedId = id
        viewState = null
        errorText = null
        waitingStartedAt = 0L
        lastLocatedKey = null
        stopPolling()
        finding = false
        renderMain()
        loadView(id)
    }

    private fun loadView(id: String) {
        val t = token ?: return
        api.location(t, id) { view, err ->
            if (isFinishing || isDestroyed) return@location
            if (selectedId != id) return@location
            if (err != null) {
                if (err.status == 401) {
                    expireSession()
                    return@location
                }
                if (err.code == "DEVICE_NOT_FOUND") {
                    loadDevices(preferId = null)
                    return@location
                }
                if (!polling) {
                    viewState = null
                    errorText = Errors.explain(err.code, err.message)
                    renderMain()
                }
                return@location
            }
            if (view == null) return@location
            applyView(view)
        }
    }

    private fun applyView(view: DeviceView) {
        viewState = view
        val idx = devices.indexOfFirst { it.id == view.device.id }
        if (idx >= 0) devices[idx] = view.device
        errorText = null
        val req = view.request
        if (req?.status == "pending") {
            if (!polling) {
                waitingStartedAt = Formats.parseIsoMillis(req.createdAt) ?: System.currentTimeMillis()
                val deadline = (Formats.parseIsoMillis(req.expiresAt) ?: System.currentTimeMillis()) + 130_000L
                startPolling(view.device.id, deadline)
            }
        } else if (!finding) {
            stopPolling()
        }
        renderMain()
    }

    private fun findPhone() {
        val id = selectedId ?: return
        val t = token ?: return
        if (waiting) return
        errorText = null
        finding = true
        waitingStartedAt = System.currentTimeMillis()
        renderMain()
        api.find(t, id) { expiresAt, err ->
            if (isFinishing || isDestroyed) return@find
            if (selectedId != id) {
                finding = false
                return@find
            }
            if (err != null) {
                finding = false
                if (err.status == 401) {
                    expireSession()
                    return@find
                }
                if (err.code == "REQUEST_IN_PROGRESS") {
                    // A lookup is already running (for example from the web dashboard).
                    viewState = null
                    waitingStartedAt = System.currentTimeMillis()
                    startPolling(id, System.currentTimeMillis() + 190_000L)
                    renderMain()
                    return@find
                }
                errorText = Errors.explain(err.code, err.message)
                renderMain()
                return@find
            }
            finding = false
            viewState = null
            val deadline = (Formats.parseIsoMillis(expiresAt) ?: System.currentTimeMillis()) + 130_000L
            startPolling(id, deadline)
            renderMain()
        }
    }

    private fun startPolling(deviceId: String, deadline: Long) {
        stopPolling()
        val gen = pollGeneration
        polling = true
        pollDeadline = deadline
        schedulePoll(deviceId, gen, 0, 500)
        renderRecenter()
    }

    private fun schedulePoll(deviceId: String, gen: Int, failures: Int, delayMs: Long) {
        val run = object : Runnable {
            override fun run() {
                if (gen != pollGeneration || !polling) return
                pollTick(deviceId, gen, failures)
            }
        }
        pollRunnable = run
        mainHandler.postDelayed(run, delayMs)
    }

    private fun stopPolling() {
        pollGeneration++
        polling = false
        pollRunnable?.let { mainHandler.removeCallbacks(it) }
        pollRunnable = null
    }

    private fun pollTick(deviceId: String, gen: Int, failures: Int) {
        val t = token ?: return
        api.location(t, deviceId) { view, err ->
            if (isFinishing || isDestroyed) return@location
            if (gen != pollGeneration || !polling || selectedId != deviceId) return@location
            if (err != null) {
                if (err.status == 401) {
                    expireSession()
                    return@location
                }
                val transient = err.status == 0 || err.status >= 500
                if (transient && failures < 10 && System.currentTimeMillis() < pollDeadline) {
                    schedulePoll(deviceId, gen, failures + 1, 1500)
                    return@location
                }
                polling = false
                pollRunnable = null
                errorText = Errors.explain(err.code, err.message)
                renderMain()
                return@location
            }
            if (view == null) return@location
            viewState = view
            val idx = devices.indexOfFirst { it.id == view.device.id }
            if (idx >= 0) devices[idx] = view.device
            val status = view.request?.status
            if (status != null && status != "pending") {
                polling = false
                pollRunnable = null
                errorText = null
                renderMain()
                return@location
            }
            if (System.currentTimeMillis() > pollDeadline) {
                polling = false
                pollRunnable = null
                // Fetch the authoritative final state; the server marks overdue
                // pending requests as expired when this endpoint is read.
                loadView(deviceId)
                return@location
            }
            schedulePoll(deviceId, gen, 0, 1000)
        }
    }

    // ================================================================ UI HELPERS

    private fun handleBar(): View = View(this).apply {
        background = rounded(Palette.MUTED.alpha(90), 3f)
        layoutParams = LinearLayout.LayoutParams(dp(42), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(14)
        }
    }

    private fun dot(color: Int, sizeDp: Int): View = View(this).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    }

    private fun spaceH(widthDp: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(widthDp), 1)
    }

    private fun labelView(text: String): TextView =
        textView(text.uppercase(), 10.5f, Palette.MUTED, medium = true).apply {
            letterSpacing = 0.12f
        }

    private fun circleButton(iconRes: Int, tint: Int, sizeDp: Int = 42, onClick: () -> Unit): FrameLayout {
        val btn = FrameLayout(this).apply {
            background = ripple(rounded(Palette.SURFACE_2, 50f, Palette.BORDER))
            elevation = dpf(4)
            clipToOutline = true
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        val iconSize = if (sizeDp <= 38) 18 else 20
        btn.addView(
            iconView(iconRes, tint, iconSize),
            FrameLayout.LayoutParams(dp(iconSize), dp(iconSize), Gravity.CENTER)
        )
        return btn
    }

    private fun bannerView(text: String, kind: BannerKind): TextView {
        val bg: Int
        val border: Int
        val ink: Int
        when (kind) {
            BannerKind.ERROR -> {
                bg = Palette.RED.alpha(28)
                border = Palette.RED.alpha(90)
                ink = Color.parseColor("#FCA5A5")
            }
            BannerKind.WARN -> {
                bg = Palette.AMBER.alpha(24)
                border = Palette.AMBER.alpha(80)
                ink = Color.parseColor("#FDE68A")
            }
            BannerKind.INFO -> {
                bg = Palette.ACCENT.alpha(24)
                border = Palette.ACCENT.alpha(80)
                ink = Color.parseColor("#BFDBFE")
            }
        }
        return textView(text, 12.5f, ink).apply {
            setLineSpacing(dpf(2f), 1f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(bg, 12f, border)
        }
    }

    private fun buttonLabel(btn: LinearLayout?): TextView? {
        btn ?: return null
        for (i in btn.childCount - 1 downTo 0) {
            val child = btn.getChildAt(i)
            if (child is TextView) return child
        }
        return null
    }

    private fun hideKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        currentFocus?.let { imm.hideSoftInputFromWindow(it.windowToken, 0) }
    }

    private fun <T : View> T.margin(top: Int = 0, bottom: Int = 0, start: Int = 0, end: Int = 0): T {
        var lp = layoutParams
        if (lp == null) lp = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
        if (lp is ViewGroup.MarginLayoutParams) {
            lp.topMargin = dp(top)
            lp.bottomMargin = dp(bottom)
            lp.leftMargin = dp(start)
            lp.rightMargin = dp(end)
        }
        layoutParams = lp
        return this
    }
}
