package dev.pocketfinder.owner

import android.os.Handler
import android.os.Looper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Errors {
    private val messages = mapOf(
        "PERMISSION_DENIED" to "Location permission is not granted on the phone. Open Compass there and allow precise location.",
        "BACKGROUND_PERMISSION_DENIED" to "The phone only allows location \"while using the app\". Open Compass → Android settings → Permissions → Location → Allow all the time.",
        "LOCATION_DISABLED" to "Location services are turned off on the phone. Turn on Location in Android settings.",
        "LOCATION_TIMEOUT" to "The phone could not get a fresh fix in time. It may be indoors, underground, or without signal. Try again.",
        "LOCATION_UNAVAILABLE" to "The phone has no usable location provider right now. Check that Location is on and try again.",
        "APPROXIMATE_ONLY" to "Only approximate location was available, so the position may be far off.",
        "FGS_BLOCKED" to "Android blocked the background lookup (battery restrictions or manufacturer policy). Open Compass on the phone, or allow background activity for it.",
        "COMMAND_REJECTED" to "The phone rejected the command signature. Check that Compass was built with this backend's command public key.",
        "COMMAND_EXPIRED" to "The command reached the phone after it had already expired.",
        "COMMAND_REPLAY" to "The phone ignored a replayed command.",
        "CLOCK_SKEW" to "The phone's clock is too far from the server's clock. Fix the time on the phone and try again.",
        "DEVICE_UNREACHABLE" to "The phone did not receive the push. Open Compass on the phone once to refresh its push connection, and check battery restrictions.",
        "DEVICE_REVOKED" to "This device's key is no longer accepted. Open Compass on the phone to register again.",
        "DEVICE_NOT_REGISTERED" to "The phone is not registered yet. Open Compass on the phone.",
        "DEVICE_NOT_FOUND" to "That phone is no longer linked to your account. Refresh your devices.",
        "EMAIL_TAKEN" to "An account with this email already exists. Sign in instead.",
        "PUSH_FAILED" to "The push service did not accept the message. Try again in a moment.",
        "REQUEST_EXPIRED" to "The phone did not answer in time. It may be offline, powered off, in deep sleep, force-stopped, or restricted by battery settings.",
        "REQUEST_NOT_FOUND" to "That lookup request no longer exists on the server.",
        "RATE_LIMITED" to "Too many lookups in a short time. Wait a moment and try again.",
        "REQUEST_IN_PROGRESS" to "A lookup is already running for this phone.",
        "CLAIM_INVALID" to "That code is not valid or has expired. Open Compass on the phone for a fresh code.",
        "FORBIDDEN" to "You do not have access to that device.",
        "UNAUTHORIZED" to "Your session has expired. Sign in again.",
        "BAD_REQUEST" to "The request was not valid.",
        "INTERNAL" to "The server hit an unexpected error. Try again.",
        "NETWORK" to "Cannot reach the server. Check your connection and try again.",
        "UPSTREAM_UNAVAILABLE" to "Cannot reach the backend right now. Check your connection and try again."
    )

    fun explain(code: String?, fallback: String? = null): String {
        if (code != null && messages.containsKey(code)) return messages.getValue(code)
        return fallback?.takeIf { it.isNotBlank() } ?: "Something went wrong. Try again."
    }
}

object Formats {
    fun age(seconds: Long): String {
        val s = seconds.coerceAtLeast(0)
        return when {
            s < 5 -> "just now"
            s < 60 -> "$s s ago"
            s < 3600 -> "${s / 60} min ago"
            s < 86400 -> "${s / 3600} h ${(s % 3600) / 60} min ago"
            else -> "${s / 86400} d ago"
        }
    }

    fun parseIsoMillis(iso: String?): Long? {
        if (iso.isNullOrBlank()) return null
        return try {
            val clean = iso.replace("Z", "+00:00")
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US)
            fmt.parse(clean)?.time ?: SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).parse(clean)?.time
        } catch (_: Exception) {
            null
        }
    }

    fun clock(iso: String?): String {
        val ms = parseIsoMillis(iso) ?: return ""
        return SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ms))
    }
}

/** Simple 1 Hz main-thread ticker used for elapsed/age labels. */
class Ticker(private val onTick: () -> Unit) {
    private val handler = Handler(Looper.getMainLooper())
    private var running = false
    private val runnable = object : Runnable {
        override fun run() {
            if (!running) return
            onTick()
            handler.postDelayed(this, 1000)
        }
    }

    fun start() {
        if (running) return
        running = true
        handler.post(runnable)
    }

    fun stop() {
        running = false
        handler.removeCallbacks(runnable)
    }
}
