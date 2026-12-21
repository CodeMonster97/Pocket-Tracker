package dev.pocketfinder

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.google.firebase.messaging.FirebaseMessaging
import org.json.JSONObject

/**
 * Idempotent device registration / token maintenance.
 *
 * Never registers twice for the same installation, tolerates token rotation and
 * revoked credentials, and retries with exponential backoff via a single inexact
 * alarm (no polling, no periodic work).
 */
object Registrar {

    fun ensureRegistered(ctx: Context, cb: ((Boolean) -> Unit)? = null) {
        val app = ctx.applicationContext
        val prefs = Prefs(app)
        FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
            val token = if (task.isSuccessful) task.result else null
            prefs.fcmOk = token != null
            if (token != null) prefs.liveToken = token

            when {
                prefs.deviceId == null -> {
                    if (token == null) {
                        prefs.lastError = "FCM token unavailable"
                        scheduleRetry(app, prefs)
                        cb?.invoke(false)
                    } else {
                        register(app, prefs, token, cb)
                    }
                }
                token != null && token != prefs.registeredToken -> updateToken(app, prefs, token, cb)
                else -> refreshStatus(app, prefs, cb)
            }
        }
    }

    /** Called from FcmService.onNewToken(); never trusts the token as a credential. */
    fun onTokenRefreshed(ctx: Context, token: String) {
        val app = ctx.applicationContext
        val prefs = Prefs(app)
        prefs.fcmOk = true
        prefs.liveToken = token
        if (prefs.deviceId == null) {
            ensureRegistered(app, null)
            return
        }
        if (token == prefs.registeredToken) return
        updateToken(app, prefs, token, null)
    }

    /** Cheap, signed status refresh. Called when the app is opened, never in a loop. */
    fun refreshStatus(ctx: Context, cb: ((Boolean) -> Unit)? = null) {
        val app = ctx.applicationContext
        refreshStatus(app, Prefs(app), cb)
    }

    fun scheduleRetry(ctx: Context) {
        scheduleRetry(ctx.applicationContext, Prefs(ctx.applicationContext))
    }

    private fun register(app: Context, prefs: Prefs, token: String, cb: ((Boolean) -> Unit)?) {
        val body = JSONObject()
            .put("installation_id", prefs.installationId())
            .put("fcm_token", token)
            .put("app_version", PfConfig.VERSION)
            .put("android_version", Build.VERSION.RELEASE ?: "")
            .put("sdk_int", Build.VERSION.SDK_INT)
            .put("manufacturer", Build.MANUFACTURER ?: "")
            .put("model", Build.MODEL ?: "")
            .put("permissions", Perms.snapshot(app))

        val publicKey: String
        try {
            publicKey = DeviceKeys.publicKeyB64()
        } catch (t: Throwable) {
            prefs.lastError = "Keystore unavailable: ${t.javaClass.simpleName}"
            cb?.invoke(false)
            return
        }
        val ts = System.currentTimeMillis()
        body.put("public_key", publicKey)
        body.put("timestamp_ms", ts)
        body.put(
            "enrollment_sig",
            DeviceKeys.sign("PFENROLL1\n${body.getString("installation_id")}\n$publicKey\n$ts")
        )

        Backend.post(app, "/api/devices/register", body, signed = false) { r ->
            val json = r.json
            val deviceId = json?.optString("device_id").orEmpty()
            if (r.ok && deviceId.isNotEmpty()) {
                prefs.deviceId = deviceId
                prefs.claimCode = json?.optString("claim_code").orEmpty().takeIf { it.isNotEmpty() }
                prefs.claimed = json?.optBoolean("claimed", false) ?: false
                if (prefs.claimed) prefs.claimCode = null
                prefs.registered = true
                prefs.registeredToken = token
                prefs.retryCount = 0
                prefs.lastRegistrationMs = System.currentTimeMillis()
                prefs.lastError = null
                cancelRetry(app)
                cb?.invoke(true)
            } else {
                handleFailure(app, prefs, r, cb)
            }
        }
    }

    private fun updateToken(app: Context, prefs: Prefs, token: String, cb: ((Boolean) -> Unit)?) {
        Backend.put(app, "/api/devices/token", JSONObject().put("fcm_token", token), signed = true) { r ->
            if (r.ok) {
                prefs.registeredToken = token
                prefs.retryCount = 0
                prefs.lastError = null
                prefs.registered = true
                cancelRetry(app)
                cb?.invoke(true)
            } else {
                handleFailure(app, prefs, r, cb)
            }
        }
    }

    private fun refreshStatus(app: Context, prefs: Prefs, cb: ((Boolean) -> Unit)?) {
        if (prefs.deviceId == null) {
            cb?.invoke(false)
            return
        }
        Backend.get(app, "/api/devices/me", signed = true) { r ->
            if (r.ok && r.json != null) {
                prefs.claimed = r.json.optBoolean("claimed", prefs.claimed)
                val code = r.json.optString("claim_code").orEmpty()
                if (code.isNotEmpty() && !prefs.claimed) prefs.claimCode = code
                if (prefs.claimed) prefs.claimCode = null
                prefs.registered = true
                prefs.lastError = null
                cb?.invoke(true)
            } else if (r.code == 401 || r.code == 403) {
                // Device key revoked or unknown: drop the binding and re-enroll once.
                prefs.deviceId = null
                prefs.registered = false
                prefs.claimCode = null
                prefs.claimed = false
                prefs.registeredToken = null
                scheduleRetry(app, prefs)
                cb?.invoke(false)
            } else {
                if (!prefs.registered) scheduleRetry(app, prefs)
                cb?.invoke(false)
            }
        }
    }

    private fun handleFailure(app: Context, prefs: Prefs, r: Backend.Result, cb: ((Boolean) -> Unit)?) {
        prefs.lastError = "${r.code}: ${r.errorCode()} — ${r.errorMessage()}"
        when {
            r.code == 0 || r.code >= 500 || r.code == 429 || r.code == 408 -> scheduleRetry(app, prefs)
            r.code == 401 || r.code == 403 || r.code == 409 -> {
                prefs.deviceId = null
                prefs.registered = false
                prefs.registeredToken = null
                scheduleRetry(app, prefs)
            }
            else -> Unit // 4xx: retrying the same payload cannot help; surface the error.
        }
        cb?.invoke(false)
    }

    private fun scheduleRetry(app: Context, prefs: Prefs) {
        val attempt = prefs.retryCount
        if (attempt >= PfConfig.MAX_RETRY_ATTEMPTS) return
        prefs.retryCount = attempt + 1
        val delayMs = (30_000L shl attempt.coerceAtMost(7)).coerceAtMost(6 * 3_600_000L)
        val pi = PendingIntent.getBroadcast(
            app,
            RETRY_REQUEST_CODE,
            Intent(app, RetryReceiver::class.java).setAction(RetryReceiver.ACTION_RETRY),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        try {
            (app.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
                .set(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + delayMs, pi)
        } catch (_: Throwable) {
            // If alarms are unavailable we simply wait for the next app open.
        }
    }

    private fun cancelRetry(app: Context) {
        val pi = PendingIntent.getBroadcast(
            app,
            RETRY_REQUEST_CODE,
            Intent(app, RetryReceiver::class.java).setAction(RetryReceiver.ACTION_RETRY),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        try {
            (app.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(pi)
        } catch (_: Throwable) {
        }
    }

    private const val RETRY_REQUEST_CODE = 1
}
