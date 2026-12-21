package dev.pocketfinder

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import org.json.JSONObject
import java.time.Instant

/**
 * Builds and uploads signed lookup results (success or failure).
 *
 * A failed upload is queued (max 3, 15 min TTL) and retried by the same backoff
 * alarm used for registration. Nothing is ever reported as fresh unless it is.
 */
object Reporter {

    fun send(ctx: Context, requestId: String, outcome: LocationAcquirer.Outcome, cb: (() -> Unit)? = null) {
        val app = ctx.applicationContext
        val prefs = Prefs(app)
        val deviceId = prefs.deviceId
        if (deviceId == null) {
            cb?.invoke()
            return
        }

        val body = JSONObject()
            .put("request_id", requestId)
            .put("device_id", deviceId)
            .put("sent_at", Instant.now().toString())

        val battery = batteryPercentage(app)
        if (battery >= 0) body.put("battery_percentage", battery)

        when (outcome) {
            is LocationAcquirer.Outcome.Success -> {
                body.put("location", fixJson(outcome.fix))
                body.put("error", JSONObject.NULL)
            }
            is LocationAcquirer.Outcome.Failure -> {
                body.put("location", JSONObject.NULL)
                body.put("error", JSONObject().put("code", outcome.code).put("message", outcome.message))
            }
        }

        upload(app, prefs, body, cb)
    }

    fun reportError(
        ctx: Context,
        requestId: String,
        code: String,
        message: String,
        cb: (() -> Unit)? = null
    ) = send(ctx, requestId, LocationAcquirer.Outcome.Failure(code, message), cb)

    fun flushPending(ctx: Context, cb: (() -> Unit)? = null) {
        val app = ctx.applicationContext
        val prefs = Prefs(app)
        val items = prefs.pendingUploads()
        if (items.isEmpty()) {
            cb?.invoke()
            return
        }

        var remaining = items.size
        var needsRetry = false
        val now = System.currentTimeMillis()

        fun oneDone(keep: Boolean) {
            if (keep) needsRetry = true
            remaining -= 1
            if (remaining == 0) {
                if (needsRetry) Registrar.scheduleRetry(app)
                cb?.invoke()
            }
        }

        for (item in items) {
            val queuedAt = item.optLong("q", 0L)
            val body = item.optJSONObject("b")
            val requestId = body?.optString("request_id").orEmpty()
            if (body == null || now - queuedAt > PfConfig.PENDING_MAX_AGE_MS) {
                prefs.removePending(requestId)
                oneDone(false)
                continue
            }
            Backend.post(app, "/api/devices/location-response", body, signed = true) { r ->
                val permanent = r.code in 400..499 && r.code != 408 && r.code != 429
                if (r.ok || permanent) {
                    prefs.removePending(requestId)
                    if (r.ok) prefs.lastResult = summary(body, true, null)
                    oneDone(false)
                } else {
                    oneDone(true)
                }
            }
        }
    }

    private fun upload(app: Context, prefs: Prefs, body: JSONObject, cb: (() -> Unit)?) {
        Backend.post(app, "/api/devices/location-response", body, signed = true) { r ->
            if (!r.ok) {
                android.util.Log.w("PocketFinder", "Result upload failed: HTTP ${r.code} ${r.errorCode()}")
            }
            when {
                r.ok -> {
                    prefs.removePending(body.optString("request_id"))
                    prefs.lastResult = summary(body, true, null)
                    prefs.lastError = null
                }
                r.code == 0 || r.code >= 500 || r.code == 429 || r.code == 408 -> {
                    prefs.addPending(body)
                    prefs.lastResult = summary(body, false, null)
                    Registrar.scheduleRetry(app)
                }
                else -> {
                    // Rejected (expired request, revoked device, …): keep the reason for the UI.
                    prefs.lastResult = summary(body, false, r.errorCode())
                    prefs.lastError = "${r.code}: ${r.errorCode()} — ${r.errorMessage()}"
                }
            }
            cb?.invoke()
        }
    }

    private fun fixJson(fix: LocationAcquirer.Fix): JSONObject {
        val json = JSONObject()
            .put("latitude", fix.latitude)
            .put("longitude", fix.longitude)
            .put("accuracy", fix.accuracyM)
            .put("provider", fix.provider)
            .put("is_cached", fix.isCached)
            .put("timestamp", Instant.ofEpochMilli(fix.timeMs).toString())
        if (fix.altitude != null) json.put("altitude", fix.altitude)
        if (fix.speedMps != null) json.put("speed", fix.speedMps)
        if (fix.bearingDeg != null) json.put("bearing", fix.bearingDeg)
        return json
    }

    private fun summary(body: JSONObject, delivered: Boolean, errorCode: String?): String {
        val out = JSONObject()
            .put("request_id", body.optString("request_id"))
            .put("at", System.currentTimeMillis())
            .put("delivered", delivered)
        val location = body.optJSONObject("location")
        if (location != null) {
            out.put("latitude", location.optDouble("latitude"))
            out.put("longitude", location.optDouble("longitude"))
            out.put("accuracy", location.optDouble("accuracy"))
            out.put("cached", location.optBoolean("is_cached"))
            out.put("captured_at", location.optString("timestamp"))
        }
        val error = body.optJSONObject("error")
        if (error != null) out.put("error_code", error.optString("code"))
        if (errorCode != null) out.put("error_code", errorCode)
        return out.toString()
    }

    private fun batteryPercentage(ctx: Context): Int = try {
        val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        if (level < 0 || scale <= 0) -1 else (level * 100) / scale
    } catch (_: Throwable) {
        -1
    }
}
