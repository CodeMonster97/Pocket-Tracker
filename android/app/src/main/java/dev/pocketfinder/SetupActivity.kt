package dev.pocketfinder

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The whole UI. One screen, no XML, no AndroidX: a compass dial, setup state,
 * permission state, claim code, and the last lookup. Nothing here polls or
 * tracks. The dial reads motion sensors only while this screen is visible.
 */
class SetupActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var headlineView: TextView
    private lateinit var statusView: TextView
    private lateinit var detailView: TextView
    private lateinit var codeView: TextView
    private lateinit var headingView: TextView
    private lateinit var statusDot: TextView
    private lateinit var primary: Button
    private lateinit var secondary: Button
    private lateinit var compass: CompassView
    private var busy = false
    private var lastHeading = -1

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        window.statusBarColor = BG
        window.navigationBarColor = BG
        window.setBackgroundDrawable(ColorDrawable(BG))
        window.decorView.systemUiVisibility = 0
        setContentView(buildUi())
    }

    override fun onResume() {
        super.onResume()
        compass.setActive(true)
        render()
        autoSetup()
    }

    override fun onPause() {
        compass.setActive(false)
        super.onPause()
    }

    // ---------------------------------------------------------------- UI

    private fun buildUi(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(BG)
            isFillViewport = true
            setOnApplyWindowInsetsListener { view, insets ->
                @Suppress("DEPRECATION")
                view.setPadding(0, insets.systemWindowInsetTop, 0, insets.systemWindowInsetBottom)
                insets
            }
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(28))
        }
        scroll.addView(column, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

        // Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(TextView(this).apply {
            text = "Compass"
            textSize = 30f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(INK)
            letterSpacing = 0.01f
        })
        titles.addView(TextView(this).apply {
            text = "Find this phone only when you ask."
            textSize = 13.5f
            setTextColor(MUTED)
            setPadding(0, dp(2), 0, 0)
        })
        header.addView(titles, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        statusDot = TextView(this).apply {
            text = "●"
            textSize = 22f
            setTextColor(MUTED)
            gravity = Gravity.CENTER
        }
        header.addView(statusDot, LinearLayout.LayoutParams(dp(34), dp(34)))
        column.addView(header)

        // Dial
        headingView = TextView(this).apply {
            text = "N · 0°"
            textSize = 16f
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.12f
            setTextColor(ACCENT)
            gravity = Gravity.CENTER
        }
        compass = CompassView(this).apply {
            onHeadingChanged = { degrees ->
                val rounded = ((degrees.roundToInt() % 360) + 360) % 360
                if (rounded != lastHeading) {
                    lastHeading = rounded
                    headingView.text = headingLabel(rounded)
                }
            }
            onSensorState = { available ->
                if (!available) headingView.text = "Compass sensor unavailable"
            }
        }
        column.addView(
            compass,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(286)).apply {
                topMargin = dp(10)
            }
        )
        column.addView(
            headingView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(2)
                bottomMargin = dp(18)
            }
        )

        // Status card
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = outlined(CARD, BORDER, dp(18))
            setPadding(dp(18), dp(16), dp(18), dp(16))
        }
        headlineView = TextView(this).apply {
            textSize = 17f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(ACCENT)
        }
        card.addView(headlineView)
        statusView = TextView(this).apply {
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setTextColor(INK2)
            setLineSpacing(dp(4).toFloat(), 1f)
            setPadding(0, dp(10), 0, 0)
        }
        card.addView(statusView)
        column.addView(
            card,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        detailView = TextView(this).apply {
            textSize = 13f
            setTextColor(MUTED)
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(2), dp(14), dp(2), dp(18))
        }
        column.addView(detailView)

        // Manual claim code, only shown when the backend is not auto-linking.
        codeView = TextView(this).apply {
            textSize = 27f
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.18f
            setTextColor(INK)
            gravity = Gravity.CENTER
            background = outlined(CARD_2, ACCENT_DIM, dp(16))
            setPadding(0, dp(16), 0, dp(16))
            visibility = View.GONE
        }
        column.addView(
            codeView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(18)
            }
        )

        primary = Button(this).apply {
            isAllCaps = false
            textSize = 16f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(ON_ACCENT)
            backgroundTintList = null
            background = ripple(rounded(ACCENT, dp(16)), 0x33000000)
            stateListAnimator = null
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(16), 0, dp(16), 0)
            setOnClickListener { if (!busy) onPrimary() }
        }
        column.addView(
            primary,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(54))
        )

        secondary = Button(this).apply {
            isAllCaps = false
            text = "Open Android settings"
            textSize = 14f
            setTextColor(ACCENT)
            backgroundTintList = null
            background = ripple(outlined(Color.TRANSPARENT, ACCENT_DIM, dp(16)), 0x335EEAD4)
            stateListAnimator = null
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(16), 0, dp(16), 0)
            setOnClickListener { openAppSettings() }
        }
        column.addView(
            secondary,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                topMargin = dp(10)
            }
        )

        column.addView(TextView(this).apply {
            text = "No continuous tracking · no polling · each lookup stops by itself\n" +
                "The compass uses motion sensors only while this screen is open."
            textSize = 11.5f
            setTextColor(FAINT)
            gravity = Gravity.CENTER
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(20), 0, 0)
        })

        return scroll
    }

    private fun render() {
        val fine = Perms.fine(this)
        val coarse = Perms.coarse(this)
        val hasLocation = fine || coarse
        val locationOn = Perms.locationEnabled(this)
        val background = Perms.background(this)
        val notifications = Perms.notifications(this)
        val registered = prefs.registered && prefs.deviceId != null
        val claimed = prefs.claimed
        val code = prefs.claimCode
        val ready = registered && claimed

        headlineView.text = if (ready) "Ready to be found" else "Setup needs attention"
        headlineView.setTextColor(if (ready) ACCENT else WARN)
        statusDot.setTextColor(if (ready) ACCENT else WARN)

        val lines = StringBuilder()
        lines.append(row("Registration", if (registered) "registered" else "not registered"))
        lines.append(row("Account", if (claimed) "linked" else "not linked"))
        lines.append(
            row(
                "Location",
                when {
                    fine -> "precise"
                    coarse -> "approximate only"
                    else -> "not granted"
                }
            )
        )
        lines.append(row("Background", if (background) "allowed" else "not allowed"))
        lines.append(row("Notifications", if (notifications) "allowed" else "optional"))
        lines.append(row("Services", if (locationOn) "on" else "off"))
        lines.append(row("Push", if (prefs.fcmOk) "token ready" else "waiting for token"))
        prefs.lastResult?.let { lines.append(row("Last lookup", describeLast(it))) }
        prefs.lastError?.let { lines.append(row("Last error", it)) }
        if (PfConfig.commandPublicKeyB64.isEmpty()) {
            lines.append("\n⚠ This build has no command-signing key; pushes will be rejected.")
        }
        statusView.text = lines.toString().trimEnd()

        codeView.visibility = if (!claimed && !code.isNullOrEmpty()) View.VISIBLE else View.GONE
        if (codeView.visibility == View.VISIBLE) {
            codeView.text = code!!.chunked(4).joinToString(" ")
        }

        detailView.text = when {
            !hasLocation ->
                "Compass needs location permission. It is used only while you request a lookup — never continuously."
            !locationOn ->
                "Location services are off. Android cannot return a position until they are turned on."
            !registered ->
                "Registering this device automatically…"
            !claimed && !code.isNullOrEmpty() ->
                "Open the dashboard, sign in, choose “Add device” and enter the code above. That links this phone to your account."
            !claimed ->
                "Finishing automatic setup… This backend has not linked the phone to an account yet. Sign in to the dashboard, then refresh this screen."
            !background ->
                "For lookups while the screen is off, allow location “all the time” in Android settings (Permissions → Location). Without it, lookups only work while Compass is open."
            else ->
                "Compass is dormant. Nothing runs until you press Find in the dashboard. Each lookup stops by itself."
        }

        primary.text = when {
            !hasLocation -> "Allow location access"
            !locationOn -> "Turn on location"
            !registered -> "Retry registration"
            !background -> "Allow background location"
            !claimed -> "Check link status"
            else -> "Refresh status"
        }
        primary.isEnabled = !busy
        secondary.isEnabled = !busy
        primary.alpha = if (busy) 0.6f else 1f
        secondary.alpha = if (busy) 0.6f else 1f
        secondary.visibility = if (hasLocation) View.VISIBLE else View.GONE
    }

    private fun onPrimary() {
        val hasLocation = Perms.fine(this) || Perms.coarse(this)
        when {
            !hasLocation -> requestLocationPermissions()
            !Perms.locationEnabled(this) -> openLocationSettings()
            !prefs.registered || prefs.deviceId == null -> startRegistration()
            !Perms.background(this) -> requestBackgroundLocation()
            else -> refreshStatus()
        }
    }

    /**
     * Plug-and-play: register as soon as the app opens - location permission is not
     * needed to enroll. On a single-owner backend the device is linked to the owner
     * automatically in the registration response; permission is only needed to answer
     * a lookup. If the app is not linked yet, ask the backend once for its status.
     */
    private fun autoSetup() {
        if (busy) return
        when {
            prefs.deviceId == null -> startRegistration()
            !prefs.claimed -> refreshStatus(silent = true)
        }
    }

    private fun startRegistration() {
        if (busy) return
        busy = true
        render()
        Registrar.ensureRegistered(this) {
            busy = false
            render()
        }
    }

    private fun refreshStatus(silent: Boolean = false) {
        if (busy) return
        if (prefs.deviceId == null) return
        busy = true
        if (!silent) render()
        Registrar.refreshStatus(this) {
            busy = false
            render()
        }
    }

    // --------------------------------------------------------- permissions

    private fun requestLocationPermissions() {
        val permissions = if (Build.VERSION.SDK_INT >= 33 && !Perms.notifications(this)) {
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.POST_NOTIFICATIONS
            )
        } else {
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
        }
        requestPermissions(permissions, RC_LOCATION)
    }

    private fun requestBackgroundLocation() {
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
            // Android 10 still offers a runtime dialog for background location.
            requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), RC_BACKGROUND)
        } else {
            // Android 11+ only allows "Allow all the time" from the settings page.
            openAppSettings()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == RC_LOCATION) {
            render()
            if (Perms.fine(this) || Perms.coarse(this)) {
                if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q && !Perms.background(this)) {
                    requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), RC_BACKGROUND)
                    return
                }
                autoSetup()
            }
        } else if (requestCode == RC_BACKGROUND) {
            render()
            autoSetup()
        }
    }

    // ------------------------------------------------------------ intents

    private fun openAppSettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            )
        } catch (_: Exception) {
        }
    }

    private fun openLocationSettings() {
        try {
            startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------- helpers

    private fun row(label: String, value: String): String = label.padEnd(14) + value + "\n"

    private fun headingLabel(deg: Int): String {
        val direction = when {
            deg >= 338 || deg < 23 -> "N"
            deg < 68 -> "NE"
            deg < 113 -> "E"
            deg < 158 -> "SE"
            deg < 203 -> "S"
            deg < 248 -> "SW"
            deg < 293 -> "W"
            else -> "NW"
        }
        return "$direction · $deg°"
    }

    private fun describeLast(raw: String): String = try {
        val json = JSONObject(raw)
        val at = json.optLong("at", 0L)
        val time = SimpleDateFormat("d MMM HH:mm:ss", Locale.getDefault()).format(Date(at))
        val delivered = json.optBoolean("delivered", false)
        val errorCode = json.optString("error_code").orEmpty()
        when {
            errorCode.isNotEmpty() -> "$time · failed: $errorCode" + if (delivered) "" else " (not delivered)"
            json.has("latitude") -> {
                val accuracy = json.optDouble("accuracy", -1.0).roundToInt()
                val cached = if (json.optBoolean("cached")) "cached" else "fresh"
                "$time · ±$accuracy m · $cached" + if (delivered) "" else " · queued"
            }
            else -> "$time · no result"
        }
    } catch (_: Exception) {
        "unavailable"
    }

    private fun rounded(color: Int, radius: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius.toFloat()
            setColor(color)
        }

    private fun outlined(fillColor: Int, strokeColor: Int, radius: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius.toFloat()
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
        }

    private fun ripple(content: GradientDrawable, color: Int): RippleDrawable =
        RippleDrawable(ColorStateList.valueOf(color), content, null)

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private companion object {
        const val RC_LOCATION = 10
        const val RC_BACKGROUND = 11

        val BG = Color.parseColor("#07101D")
        val CARD = Color.parseColor("#0E1C2F")
        val CARD_2 = Color.parseColor("#12243D")
        val BORDER = Color.parseColor("#1C3350")
        val INK = Color.parseColor("#EAF2FF")
        val INK2 = Color.parseColor("#C3D3E8")
        val MUTED = Color.parseColor("#8AA0BD")
        val FAINT = Color.parseColor("#6E86A3")
        val ACCENT = Color.parseColor("#5EEAD4")
        val ACCENT_DIM = Color.parseColor("#2A5F5A")
        val ON_ACCENT = Color.parseColor("#04231D")
        val WARN = Color.parseColor("#FBBF24")
    }
}
