package dev.pocketfinder

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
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
 * The whole UI. One screen, no XML, no AndroidX: setup state, permission state,
 * claim code, and the last lookup. Nothing here polls or tracks.
 */
class SetupActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var statusView: TextView
    private lateinit var detailView: TextView
    private lateinit var codeView: TextView
    private lateinit var primary: Button
    private lateinit var secondary: Button
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        setContentView(buildUi())
    }

    override fun onResume() {
        super.onResume()
        render()
        autoSetup()
    }

    // ---------------------------------------------------------------- UI

    private fun buildUi(): View {
        val scroll = ScrollView(this).apply { setBackgroundColor(BG) }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(32), dp(24), dp(32))
        }
        scroll.addView(column, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

        column.addView(TextView(this).apply {
            text = "PocketFinder"
            textSize = 30f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ACCENT)
        })

        column.addView(TextView(this).apply {
            text = "Finds this phone only when you ask. Otherwise it sleeps."
            textSize = 15f
            setTextColor(MUTED)
            setPadding(0, dp(6), 0, dp(20))
        })

        codeView = TextView(this).apply {
            textSize = 26f
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.18f
            setTextColor(INK)
            gravity = Gravity.CENTER
            setBackgroundColor(0xFFE8F0EC.toInt())
            setPadding(0, dp(16), 0, dp(16))
            visibility = View.GONE
        }
        column.addView(codeView, LinearLayout.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        column.addView(spacer(16))

        statusView = TextView(this).apply {
            textSize = 14f
            setTextColor(INK)
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        column.addView(statusView)

        detailView = TextView(this).apply {
            textSize = 14f
            setTextColor(MUTED)
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(16), 0, dp(20))
        }
        column.addView(detailView)

        primary = Button(this).apply {
            isAllCaps = false
            textSize = 16f
            backgroundTintList = ColorStateList.valueOf(ACCENT)
            setTextColor(Color.WHITE)
            setOnClickListener { if (!busy) onPrimary() }
        }
        column.addView(primary, LinearLayout.LayoutParams.MATCH_PARENT, dp(52))

        secondary = Button(this).apply {
            isAllCaps = false
            text = "Open Android settings"
            textSize = 14f
            setTextColor(ACCENT)
            backgroundTintList = ColorStateList.valueOf(0xFFE8F0EC.toInt())
            setOnClickListener { openAppSettings() }
        }
        column.addView(secondary, LinearLayout.LayoutParams.MATCH_PARENT, dp(48))

        column.addView(TextView(this).apply {
            text = "No continuous tracking · no polling · each lookup stops by itself"
            textSize = 12f
            setTextColor(0xFF8A968F.toInt())
            gravity = Gravity.CENTER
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

        val lines = StringBuilder()
        lines.append(if (registered && claimed) "● Setup complete" else "○ Setup needs attention").append('\n')
        lines.append("Registration: ").append(if (registered) "registered" else "not registered").append('\n')
        lines.append("Owner: ").append(if (claimed) "linked to your account" else "not linked yet").append('\n')
        lines.append("Location permission: ").append(
            when {
                fine -> "precise"
                coarse -> "approximate only"
                else -> "not granted"
            }
        ).append('\n')
        lines.append("Background location: ").append(if (background) "allowed" else "not allowed").append('\n')
        lines.append("Notifications: ").append(if (notifications) "allowed" else "not granted (optional)").append('\n')
        lines.append("Location services: ").append(if (locationOn) "on" else "off").append('\n')
        lines.append("Push: ").append(if (prefs.fcmOk) "token ready" else "waiting for token").append('\n')

        prefs.lastResult?.let { lines.append("Last lookup: ").append(describeLast(it)).append('\n') }
        prefs.lastError?.let { lines.append("Last error: ").append(it).append('\n') }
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
                "PocketFinder needs location permission. It is used only while you request a lookup — never continuously."
            !locationOn ->
                "Location services are off. Android cannot return a position until they are turned on."
            !registered ->
                "Registering this device automatically…"
            !claimed && !code.isNullOrEmpty() ->
                "Open the PocketFinder dashboard, sign in, choose “Add device” and enter the code above. That links this phone to your account."
            !claimed ->
                "Finishing automatic setup… This backend has not linked the phone to an account yet. Sign in to the dashboard, then refresh this screen."
            !background ->
                "For lookups while the screen is off, allow location “all the time” in Android settings (Permissions → Location). Without it, lookups only work while PocketFinder is open."
            else ->
                "PocketFinder is dormant. Nothing runs until you press Find in the dashboard. Each lookup stops by itself."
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

    private fun spacer(heightDp: Int) = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(heightDp))
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private companion object {
        const val RC_LOCATION = 10
        const val RC_BACKGROUND = 11
        val ACCENT = Color.parseColor("#0F3D2E")
        val INK = Color.parseColor("#14201B")
        val MUTED = Color.parseColor("#5C6B64")
        val BG = Color.parseColor("#F7F8F7")
    }
}
