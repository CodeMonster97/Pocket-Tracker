package dev.pocketfinder.owner

import android.net.Uri
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

// ------------------------------------------------------------------ models

data class Device(
    val id: String,
    val manufacturer: String?,
    val model: String?,
    val androidVersion: String?,
    val sdkInt: Int?,
    val appVersion: String?,
    val pushReady: Boolean,
    val permissions: JSONObject?,
    val registeredAt: String?,
    val lastSeenAt: String?,
    val lastCommandAt: String?
) {
    val displayName: String
        get() = model?.takeIf { it.isNotBlank() }?.let {
            if (!manufacturer.isNullOrBlank() && !it.startsWith(manufacturer, true)) "$manufacturer $it" else it
        } ?: manufacturer?.takeIf { it.isNotBlank() } ?: "Android device"

    val shortName: String
        get() = model?.takeIf { it.isNotBlank() } ?: manufacturer?.takeIf { it.isNotBlank() } ?: "Android device"

    val detailsLine: String
        get() = listOfNotNull(
            manufacturer?.takeIf { it.isNotBlank() },
            model?.takeIf { it.isNotBlank() },
            androidVersion?.takeIf { it.isNotBlank() }?.let { "Android $it" },
            appVersion?.takeIf { it.isNotBlank() }?.let { "Compass $it" }
        ).distinctBy { it.lowercase() }.joinToString(" · ")

    val finePermission: Boolean get() = permissions?.optBoolean("fine", true) ?: true
    val backgroundPermission: Boolean get() = permissions?.optBoolean("background", true) ?: true
    val locationEnabled: Boolean get() = permissions?.optBoolean("location_enabled", true) ?: true
}

data class RequestInfo(
    val id: String,
    val status: String,
    val createdAt: String?,
    val expiresAt: String?,
    val completedAt: String?,
    val errorCode: String?,
    val errorMessage: String?
)

data class LocationInfo(
    val latitude: Double,
    val longitude: Double,
    val accuracy: Double,
    val altitude: Double?,
    val speed: Double?,
    val bearing: Double?,
    val provider: String,
    val isCached: Boolean,
    val batteryPercentage: Int?,
    val capturedAt: String,
    val ageSeconds: Long,
    val requestId: String?
) {
    val isFresh: Boolean get() = !isCached && ageSeconds <= 30
    val accuracyText: String
        get() = when {
            accuracy <= 20 -> "±${Math.round(accuracy)} m · precise"
            accuracy <= 100 -> "±${Math.round(accuracy)} m · usable"
            accuracy <= 1000 -> "±${Math.round(accuracy)} m · low accuracy"
            else -> "±${Math.round(accuracy / 1000.0)} km · approximate"
        }
    val coordsText: String get() = "%.6f, %.6f".format(LocaleHolder.US, latitude, longitude)
}

object LocaleHolder {
    val US = java.util.Locale.US
}

data class DeviceView(
    val device: Device,
    val request: RequestInfo?,
    val location: LocationInfo?
)

data class AuthResponse(val token: String, val email: String)
data class MeResponse(val email: String, val devices: List<Device>)

class ApiError(
    val status: Int,
    val code: String,
    override val message: String,
    val retryAfter: Int = 0
) : Exception(message)

// ------------------------------------------------------------------ client

/**
 * Minimal HTTPS client for the owner endpoints. Same protocol as the web
 * dashboard: JWT bearer token, JSON bodies, strict HTTPS. All I/O and JSON
 * parsing happen on one background thread; callbacks run on the main thread.
 */
class ApiClient(private val baseUrl: String) {

    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "pf-owner-net").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())

    fun login(email: String, password: String, cb: (AuthResponse?, ApiError?) -> Unit) {
        val body = JSONObject().put("email", email).put("password", password)
        call("POST", "/api/auth/login", body, null, { j ->
            val token = j.getString("token")
            val user = j.optJSONObject("user")
            AuthResponse(token, user?.optString("email") ?: email)
        }, cb)
    }

    fun register(email: String, password: String, secret: String, cb: (AuthResponse?, ApiError?) -> Unit) {
        val body = JSONObject()
            .put("email", email)
            .put("password", password)
            .put("registration_secret", secret)
        call("POST", "/api/auth/register", body, null, { j ->
            val token = j.getString("token")
            val user = j.optJSONObject("user")
            AuthResponse(token, user?.optString("email") ?: email)
        }, cb)
    }

    fun me(token: String, cb: (MeResponse?, ApiError?) -> Unit) {
        call("GET", "/api/auth/me", null, token, { j ->
            val user = j.optJSONObject("user")
            val devicesJson = j.optJSONArray("devices") ?: JSONArray()
            val devices = ArrayList<Device>(devicesJson.length())
            for (i in 0 until devicesJson.length()) {
                devicesJson.optJSONObject(i)?.let { devices.add(parseDevice(it)) }
            }
            MeResponse(user?.optString("email") ?: "", devices)
        }, cb)
    }

    fun location(token: String, deviceId: String, cb: (DeviceView?, ApiError?) -> Unit) {
        val path = "/api/devices/${Uri.encode(deviceId)}/location"
        call("GET", path, null, token, { j ->
            val deviceObj = j.optJSONObject("device")
                ?: throw ApiError(500, "BAD_RESPONSE", "Server returned no device")
            DeviceView(
                device = parseDevice(deviceObj),
                request = j.optJSONObject("request")?.let { parseRequest(it) },
                location = j.optJSONObject("location")?.let { parseLocation(it) }
            )
        }, cb)
    }

    fun find(token: String, deviceId: String, cb: (String?, ApiError?) -> Unit) {
        val path = "/api/devices/${Uri.encode(deviceId)}/find"
        call("POST", path, JSONObject(), token, { j -> nullableString(j, "expires_at") }, cb)
    }

    fun claim(token: String, code: String, cb: (Device?, ApiError?) -> Unit) {
        val body = JSONObject().put("claim_code", code)
        call("POST", "/api/devices/claim", body, token, { j ->
            val deviceObj = j.optJSONObject("device")
                ?: throw ApiError(500, "BAD_RESPONSE", "Server returned no device")
            parseDevice(deviceObj)
        }, cb)
    }

    fun removeDevice(token: String, deviceId: String, cb: (Boolean?, ApiError?) -> Unit) {
        val path = "/api/devices/${Uri.encode(deviceId)}"
        call("DELETE", path, null, token, { j -> j.optBoolean("ok", false) }, cb)
    }

    fun health(cb: (String?, ApiError?) -> Unit) {
        call("GET", "/healthz", null, null, { j ->
            if (j.optBoolean("ok", false)) {
                if (j.optString("fcm") == "configured") "Backend online · push service ready" else "Backend online · push not configured"
            } else {
                "Backend reported a problem"
            }
        }, cb)
    }

    // -------------------------------------------------------------- internals

    private fun <T> call(
        method: String,
        path: String,
        body: JSONObject?,
        token: String?,
        parser: (JSONObject) -> T,
        cb: (T?, ApiError?) -> Unit
    ) {
        io.execute {
            var value: T? = null
            var error: ApiError? = null
            try {
                val json = execute(method, path, body, token)
                value = parser(json)
            } catch (e: ApiError) {
                error = e
            } catch (t: Throwable) {
                error = ApiError(0, "NETWORK", "Cannot reach the server. Check your connection.")
            }
            main.post { cb(value, error) }
        }
    }

    private fun execute(method: String, path: String, body: JSONObject?, token: String?): JSONObject {
        val base = baseUrl.trimEnd('/')
        if (!base.startsWith("https://")) {
            throw ApiError(0, "CONFIG", "Backend URL must use HTTPS")
        }
        val conn = (URL(base + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 20_000
            readTimeout = 45_000
            instanceFollowRedirects = false
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "PocketFinderOwner/${BuildConfig.VERSION_NAME} (Android)")
            if (token != null) setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        try {
            if (body != null) {
                conn.outputStream.use { it.write(body.toString().toByteArray(StandardCharsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(4096)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > 512 * 1024) break
                    out.write(buf, 0, n)
                }
                out.toString(StandardCharsets.UTF_8.name())
            }.orEmpty()
            val json = try {
                if (text.isBlank()) JSONObject() else JSONObject(text)
            } catch (_: Exception) {
                JSONObject()
            }
            if (code !in 200..299) {
                val err = json.optJSONObject("error")
                val errCode = err?.optString("code")?.takeIf { it.isNotBlank() } ?: "HTTP_$code"
                val msg = err?.optString("message")?.takeIf { it.isNotBlank() }
                    ?: "Request failed (HTTP $code)"
                val retry = conn.getHeaderField("Retry-After")?.toIntOrNull() ?: 0
                throw ApiError(code, errCode, msg, retry)
            }
            return json
        } catch (e: ApiError) {
            throw e
        } catch (t: Throwable) {
            throw ApiError(0, "NETWORK", "Cannot reach the server. Check your connection.")
        } finally {
            conn.disconnect()
        }
    }

    private fun nullableString(obj: JSONObject, key: String): String? =
        if (obj.isNull(key)) null else obj.optString(key).takeIf { it.isNotBlank() && it != "null" }

    private fun parseDevice(j: JSONObject): Device = Device(
        id = j.optString("id"),
        manufacturer = nullableString(j, "manufacturer"),
        model = nullableString(j, "model"),
        androidVersion = nullableString(j, "android_version"),
        sdkInt = if (j.isNull("sdk_int")) null else j.optInt("sdk_int"),
        appVersion = nullableString(j, "app_version"),
        pushReady = j.optBoolean("push_ready", false),
        permissions = j.optJSONObject("permissions"),
        registeredAt = nullableString(j, "registered_at"),
        lastSeenAt = nullableString(j, "last_seen_at"),
        lastCommandAt = nullableString(j, "last_command_at")
    )

    private fun parseRequest(j: JSONObject): RequestInfo {
        val err = j.optJSONObject("error")
        return RequestInfo(
            id = j.optString("id"),
            status = j.optString("status"),
            createdAt = nullableString(j, "created_at"),
            expiresAt = nullableString(j, "expires_at"),
            completedAt = nullableString(j, "completed_at"),
            errorCode = err?.optString("code")?.takeIf { it.isNotBlank() },
            errorMessage = err?.optString("message")?.takeIf { it.isNotBlank() }
        )
    }

    private fun parseLocation(j: JSONObject): LocationInfo = LocationInfo(
        latitude = j.optDouble("latitude"),
        longitude = j.optDouble("longitude"),
        accuracy = j.optDouble("accuracy", 0.0),
        altitude = if (j.isNull("altitude")) null else j.optDouble("altitude"),
        speed = if (j.isNull("speed")) null else j.optDouble("speed"),
        bearing = if (j.isNull("bearing")) null else j.optDouble("bearing"),
        provider = j.optString("provider", "unknown"),
        isCached = j.optBoolean("is_cached", false),
        batteryPercentage = if (j.isNull("battery_percentage")) null else j.optInt("battery_percentage"),
        capturedAt = j.optString("captured_at", ""),
        ageSeconds = j.optLong("age_seconds", 0L),
        requestId = nullableString(j, "request_id")
    )
}
