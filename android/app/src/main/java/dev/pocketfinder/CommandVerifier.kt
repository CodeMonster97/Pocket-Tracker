package dev.pocketfinder

import android.content.Context
import java.time.Instant

/**
 * Verifies a pushed command before any location work happens.
 *
 * The payload carries no secrets: it is a short-lived, backend-signed instruction.
 * Verification fails closed when no public key is pinned in the build.
 */
object CommandVerifier {

    sealed class Decision {
        data class Valid(val requestId: String, val expiresAtMs: Long) : Decision()
        data class Invalid(
            val code: String,
            val message: String,
            val requestId: String?,
            val reportable: Boolean
        ) : Decision()
    }

    fun verify(ctx: Context, data: Map<String, String>): Decision {
        val requestId = data["request_id"]
        val version = data["v"]
        val command = data["command"]
        val deviceId = data["device_id"]
        val issuedRaw = data["issued_at"]
        val expiresRaw = data["expires_at"]
        val nonce = data["nonce"]
        val signature = data["sig"]

        if (version != "1" || command != "FIND_DEVICE") {
            return Decision.Invalid("COMMAND_REJECTED", "Unsupported command", requestId, false)
        }
        if (requestId == null || !requestId.startsWith("req_") || deviceId == null ||
            issuedRaw == null || expiresRaw == null || nonce == null || signature == null
        ) {
            return Decision.Invalid("COMMAND_REJECTED", "Malformed command", requestId, false)
        }

        val prefs = Prefs(ctx)
        if (prefs.deviceId == null || prefs.deviceId != deviceId) {
            return Decision.Invalid("COMMAND_REJECTED", "Device mismatch", requestId, false)
        }

        val issued = parse(issuedRaw)
            ?: return Decision.Invalid("COMMAND_REJECTED", "Bad issued_at", requestId, false)
        val expires = parse(expiresRaw)
            ?: return Decision.Invalid("COMMAND_REJECTED", "Bad expires_at", requestId, false)
        val now = System.currentTimeMillis()

        if (expires <= issued || expires - issued > PfConfig.COMMAND_MAX_LIFETIME_MS) {
            return Decision.Invalid("COMMAND_REJECTED", "Invalid command lifetime", requestId, false)
        }
        if (now < issued - PfConfig.CLOCK_SKEW_MS) {
            return Decision.Invalid("CLOCK_SKEW", "Command issued in the future", requestId, true)
        }
        if (now > expires) {
            return Decision.Invalid("COMMAND_EXPIRED", "Command expired before delivery", requestId, true)
        }

        val canonical = "PFCMD1\n$command\n$requestId\n$deviceId\n$issuedRaw\n$expiresRaw\n$nonce"
        if (!DeviceKeys.verifyPinned(canonical, signature)) {
            return Decision.Invalid("COMMAND_REJECTED", "Signature verification failed", requestId, false)
        }

        if (!prefs.markSeen(requestId, nonce, expires, now)) {
            return Decision.Invalid("COMMAND_REPLAY", "Command already handled", requestId, true)
        }

        return Decision.Valid(requestId, expires)
    }

    private fun parse(iso: String): Long? = try {
        Instant.parse(iso).toEpochMilli()
    } catch (_: Exception) {
        null
    }
}
