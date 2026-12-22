package dev.pocketfinder

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Small SharedPreferences-backed state. No database, no DataStore, no Room:
 * the agent needs a handful of strings and a replay cache.
 */
class Prefs(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences(PfConfig.PREFS, Context.MODE_PRIVATE)
    private val lock = Any()

    fun installationId(): String = synchronized(lock) {
        sp.getString(K_INSTALL, null) ?: UUID.randomUUID().toString().also {
            sp.edit().putString(K_INSTALL, it).apply()
        }
    }

    var deviceId: String?
        get() = sp.getString(K_DEVICE, null)
        set(v) = sp.edit().putString(K_DEVICE, v).apply()

    var claimCode: String?
        get() = sp.getString(K_CLAIM, null)
        set(v) = sp.edit().putString(K_CLAIM, v).apply()

    var claimed: Boolean
        get() = sp.getBoolean(K_CLAIMED, false)
        set(v) = sp.edit().putBoolean(K_CLAIMED, v).apply()

    var registered: Boolean
        get() = sp.getBoolean(K_REGISTERED, false)
        set(v) = sp.edit().putBoolean(K_REGISTERED, v).apply()

    /** Last token handed to us by Firebase. */
    var liveToken: String?
        get() = sp.getString(K_LIVE_TOKEN, null)
        set(v) = sp.edit().putString(K_LIVE_TOKEN, v).apply()

    /** Last token the backend acknowledged. */
    var registeredToken: String?
        get() = sp.getString(K_REG_TOKEN, null)
        set(v) = sp.edit().putString(K_REG_TOKEN, v).apply()

    var fcmOk: Boolean
        get() = sp.getBoolean(K_FCM_OK, false)
        set(v) = sp.edit().putBoolean(K_FCM_OK, v).apply()

    var retryCount: Int
        get() = sp.getInt(K_RETRY, 0)
        set(v) = sp.edit().putInt(K_RETRY, v).apply()

    var lastError: String?
        get() = sp.getString(K_LAST_ERROR, null)
        set(v) = sp.edit().putString(K_LAST_ERROR, v).apply()

    /** Compact JSON describing the most recent lookup (never raw history). */
    var lastResult: String?
        get() = sp.getString(K_LAST_RESULT, null)
        set(v) = sp.edit().putString(K_LAST_RESULT, v).apply()

    var lastRegistrationMs: Long
        get() = sp.getLong(K_LAST_REG, 0L)
        set(v) = sp.edit().putLong(K_LAST_REG, v).apply()

    /** Whether the one-time first-run location permission prompt has been shown. */
    var locationPrompted: Boolean
        get() = sp.getBoolean(K_LOC_PROMPTED, false)
        set(v) = sp.edit().putBoolean(K_LOC_PROMPTED, v).apply()

    /**
     * Replay protection for signed commands: remembers request ids and nonces
     * until their expiry (+1 min). Returns false when already seen.
     */
    fun markSeen(requestId: String, nonce: String, expiresAtMs: Long, now: Long): Boolean =
        synchronized(lock) {
            val keep = JSONArray()
            var seen = false
            val arr = try {
                JSONArray(sp.getString(K_SEEN, "[]"))
            } catch (_: Exception) {
                JSONArray()
            }
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optLong("exp", 0L) < now - PfConfig.CLOCK_SKEW_MS) continue
                if (o.optString("id") == requestId || o.optString("nonce") == nonce) seen = true
                if (keep.length() < 100) keep.put(o)
            }
            if (seen) return@synchronized false
            keep.put(JSONObject().put("id", requestId).put("nonce", nonce).put("exp", expiresAtMs))
            sp.edit().putString(K_SEEN, keep.toString()).apply()
            true
        }

    fun pendingUploads(): List<JSONObject> = synchronized(lock) {
        val out = ArrayList<JSONObject>()
        val arr = try {
            JSONArray(sp.getString(K_PENDING, "[]"))
        } catch (_: Exception) {
            JSONArray()
        }
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { out.add(it) }
        out
    }

    fun addPending(body: JSONObject, now: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            val list = pendingUploads()
            val rid = body.optString("request_id")
            val keep = JSONArray()
            list.filter { it.optJSONObject("b")?.optString("request_id") != rid }
                .takeLast(PfConfig.MAX_PENDING_UPLOADS - 1)
                .forEach { keep.put(it) }
            keep.put(JSONObject().put("q", now).put("b", body))
            sp.edit().putString(K_PENDING, keep.toString()).apply()
        }
    }

    fun removePending(requestId: String) {
        synchronized(lock) {
            val keep = JSONArray()
            pendingUploads().forEach {
                val b = it.optJSONObject("b")
                if (b?.optString("request_id") != requestId) keep.put(it)
            }
            sp.edit().putString(K_PENDING, keep.toString()).apply()
        }
    }

    fun clearPending() {
        sp.edit().remove(K_PENDING).apply()
    }

    private companion object {
        const val K_INSTALL = "installation_id"
        const val K_DEVICE = "device_id"
        const val K_CLAIM = "claim_code"
        const val K_CLAIMED = "claimed"
        const val K_REGISTERED = "registered"
        const val K_LIVE_TOKEN = "live_token"
        const val K_REG_TOKEN = "registered_token"
        const val K_FCM_OK = "fcm_ok"
        const val K_RETRY = "retry_count"
        const val K_LAST_ERROR = "last_error"
        const val K_LAST_RESULT = "last_result"
        const val K_LAST_REG = "last_registration_ms"
        const val K_LOC_PROMPTED = "location_prompted"
        const val K_SEEN = "seen_requests"
        const val K_PENDING = "pending_uploads"
    }
}
