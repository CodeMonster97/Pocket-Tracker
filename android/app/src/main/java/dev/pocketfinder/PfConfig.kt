package dev.pocketfinder

/**
 * Build-time configuration and fixed tunables. Nothing secret lives here:
 * the only key material is the backend's *public* command-signing key.
 */
object PfConfig {
    val backendUrl: String = BuildConfig.PF_BACKEND_URL.trimEnd('/')
    val commandPublicKeyB64: String = BuildConfig.PF_COMMAND_PUBKEY_B64.trim()

    val acquireTimeoutMs: Long =
        BuildConfig.PF_ACQUIRE_TIMEOUT_MS.toLongOrNull()?.coerceIn(5_000L, 45_000L) ?: 30_000L
    val targetAccuracyM: Float =
        BuildConfig.PF_TARGET_ACCURACY_M.toFloatOrNull()?.coerceIn(3f, 200f) ?: 10f
    val maxFixAgeMs: Long =
        BuildConfig.PF_MAX_FIX_AGE_MS.toLongOrNull()?.coerceIn(30_000L, 3_600_000L) ?: 600_000L

    /** A fix younger than this is reported as fresh; older is reported as cached.
     *  Same threshold the renderer uses to label a result fresh vs cached. */
    const val FRESH_AGE_MS = 30_000L

    /** Absolute upper bound for a single acquisition session. */
    const val HARD_CAP_MS = 45_000L

    /** Commands are short-lived by design. */
    const val COMMAND_MAX_LIFETIME_MS = 300_000L
    const val CLOCK_SKEW_MS = 60_000L

    const val PREFS = "pf"
    const val CHANNEL_ID = "pf_locate"
    const val NOTIFICATION_ID = 1101
    const val MAX_RESPONSE_BYTES = 32 * 1024
    const val MAX_PENDING_UPLOADS = 3
    const val PENDING_MAX_AGE_MS = 15 * 60_000L
    const val MAX_RETRY_ATTEMPTS = 8

    const val VERSION = BuildConfig.VERSION_NAME
}
