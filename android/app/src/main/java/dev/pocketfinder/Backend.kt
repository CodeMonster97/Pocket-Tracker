package dev.pocketfinder

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Minimal HTTPS client: HttpURLConnection + org.json. No OkHttp, no Retrofit,
 * no coroutines. Every device-authenticated call is ECDSA-signed over the exact
 * request bytes; the FCM token is never used as a credential.
 */
object Backend {

    data class Result(val code: Int, val json: JSONObject?) {
        val ok: Boolean get() = code in 200..299
        fun errorCode(): String = json?.optJSONObject("error")?.optString("code") ?: "NETWORK"
        fun errorMessage(): String = json?.optJSONObject("error")?.optString("message") ?: "Request failed"
    }

    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "pf-net").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())

    fun post(ctx: Context, path: String, body: JSONObject, signed: Boolean, cb: (Result) -> Unit) =
        request(ctx, "POST", path, body.toString(), signed, cb)

    fun put(ctx: Context, path: String, body: JSONObject, signed: Boolean, cb: (Result) -> Unit) =
        request(ctx, "PUT", path, body.toString(), signed, cb)

    fun get(ctx: Context, path: String, signed: Boolean, cb: (Result) -> Unit) =
        request(ctx, "GET", path, null, signed, cb)

    private fun request(
        ctx: Context,
        method: String,
        path: String,
        body: String?,
        signed: Boolean,
        cb: (Result) -> Unit
    ) {
        val app = ctx.applicationContext
        io.execute {
            val result = try {
                execute(app, method, path, body, signed)
            } catch (t: Throwable) {
                android.util.Log.w("PocketFinder", "Request $method $path failed: ${t.javaClass.simpleName}: ${t.message}")
                Result(0, error("NETWORK", t.javaClass.simpleName))
            }
            main.post { cb(result) }
        }
    }

    private fun execute(
        ctx: Context,
        method: String,
        path: String,
        body: String?,
        signed: Boolean
    ): Result {
        val base = PfConfig.backendUrl
        if (!base.startsWith("https://")) return Result(0, error("CONFIG", "Backend URL must use HTTPS"))

        val conn = (URL(base + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 10_000
            readTimeout = 20_000
            instanceFollowRedirects = false
            useCaches = false
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "PocketFinder/${PfConfig.VERSION} (Android ${Build.VERSION.SDK_INT})")
        }

        val bodyBytes = body?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        if (body != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setFixedLengthStreamingMode(bodyBytes.size)
        }

        // All request headers MUST be set before any output is written: HttpURLConnection
        // connects as soon as the body stream is opened, and setRequestProperty() on a
        // connected request throws IllegalStateException (the signed headers would never
        // reach the server, so the backend would reject every result upload).
        if (signed) {
            val deviceId = Prefs(ctx).deviceId ?: return Result(0, error("NOT_REGISTERED", "Device is not registered"))
            val ts = System.currentTimeMillis()
            val nonce = DeviceKeys.randomNonce()
            val canonical = buildString {
                append("PFREQ1\n").append(method).append('\n').append(path).append('\n')
                append(deviceId).append('\n').append(ts).append('\n').append(nonce).append('\n')
                append(DeviceKeys.sha256Hex(bodyBytes))
            }
            conn.setRequestProperty("X-PF-Device", deviceId)
            conn.setRequestProperty("X-PF-Timestamp", ts.toString())
            conn.setRequestProperty("X-PF-Nonce", nonce)
            conn.setRequestProperty("X-PF-Signature", DeviceKeys.sign(canonical))
        }

        if (body != null) {
            conn.outputStream.use { it.write(bodyBytes) }
        }

        val code = conn.responseCode
        val stream: InputStream? = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.use { readLimited(it) } ?: ""
        conn.disconnect()

        val json = try {
            if (text.isBlank()) null else JSONObject(text)
        } catch (_: Exception) {
            null
        }
        return Result(code, json)
    }

    private fun readLimited(input: InputStream): String {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(2048)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > PfConfig.MAX_RESPONSE_BYTES) break
            out.write(buf, 0, n)
        }
        return out.toString("UTF-8")
    }

    private fun error(code: String, message: String): JSONObject =
        JSONObject().put("error", JSONObject().put("code", code).put("message", message))
}
