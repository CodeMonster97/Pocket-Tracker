package dev.pocketfinder

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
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
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import kotlin.math.roundToInt

/**
 * The whole UI: a full-screen compass dial and one settings button that opens
 * Android's app settings. Registration, auto-linking, permissions and the
 * lookup path are unchanged; nothing here polls or tracks.
 */
class SetupActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var compass: CompassView
    private lateinit var settingsButton: ImageButton
    private var busy = false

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
        autoSetup()
        requestFirstRunPermission()
    }

    override fun onPause() {
        compass.setActive(false)
        super.onPause()
    }

    // ---------------------------------------------------------------- UI

    private fun buildUi(): View {
        val root = FrameLayout(this).apply { setBackgroundColor(BG) }

        compass = CompassView(this)
        root.addView(
            compass,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        settingsButton = ImageButton(this).apply {
            setImageResource(R.drawable.ic_settings)
            imageTintList = ColorStateList.valueOf(ACCENT)
            scaleType = ImageView.ScaleType.CENTER
            contentDescription = "Open Android settings"
            backgroundTintList = null
            background = RippleDrawable(
                ColorStateList.valueOf(0x335EEAD4),
                oval(CARD, BORDER, dp(1)),
                null
            )
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setOnClickListener { openAppSettings() }
        }
        val lp = FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END).apply {
            topMargin = dp(16)
            rightMargin = dp(16)
        }
        root.addView(settingsButton, lp)

        // Keep the button below the status bar in edge-to-edge mode (Android 15+)
        // and clear of a display cutout / right-side system bar.
        root.setOnApplyWindowInsetsListener { _, insets ->
            @Suppress("DEPRECATION")
            val top = insets.systemWindowInsetTop
            @Suppress("DEPRECATION")
            val right = insets.systemWindowInsetRight
            lp.topMargin = dp(16) + top
            lp.rightMargin = dp(16) + right
            settingsButton.layoutParams = lp
            insets
        }

        return root
    }

    // ---------------------------------------------------------- setup flow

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
            !prefs.claimed -> refreshStatus()
        }
    }

    private fun startRegistration() {
        if (busy) return
        busy = true
        Registrar.ensureRegistered(this) {
            busy = false
        }
    }

    private fun refreshStatus() {
        if (busy) return
        if (prefs.deviceId == null) return
        busy = true
        Registrar.refreshStatus(this) {
            busy = false
        }
    }

    /**
     * Ask once (per install) for location on first run, without a button. If the
     * user declines, the top-right settings button opens Android's app settings
     * where permissions can be granted, including "Allow all the time".
     */
    private fun requestFirstRunPermission() {
        if (prefs.locationPrompted) return
        if (Perms.fine(this) || Perms.coarse(this)) return
        prefs.locationPrompted = true
        requestLocationPermissions()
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
            if (Perms.fine(this) || Perms.coarse(this)) {
                if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q && !Perms.background(this)) {
                    requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), RC_BACKGROUND)
                    return
                }
                autoSetup()
            }
        } else if (requestCode == RC_BACKGROUND) {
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

    // ------------------------------------------------------------- helpers

    private fun oval(fillColor: Int, strokeColor: Int, strokeWidth: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fillColor)
            setStroke(strokeWidth, strokeColor)
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private companion object {
        const val RC_LOCATION = 10
        const val RC_BACKGROUND = 11

        val BG = Color.parseColor("#07101D")
        val CARD = Color.parseColor("#0E1C2F")
        val BORDER = Color.parseColor("#1E3552")
        val ACCENT = Color.parseColor("#5EEAD4")
    }
}
