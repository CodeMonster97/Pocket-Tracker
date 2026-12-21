package dev.pocketfinder

import android.content.Context
import android.content.Intent
import android.os.Build
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * The only entry point that wakes the app remotely.
 *
 * This class does no location work itself. It validates the command, checks the
 * permissions that Android actually requires, then hands a bounded session to a
 * location-typed foreground service. If Android refuses the service start, one
 * short in-process attempt is made before reporting the failure.
 */
class FcmService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        Registrar.onTokenRefreshed(this, token)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val data = message.data
        if (data.isEmpty() || data["command"] == null) return
        android.util.Log.i("PocketFinder", "Push command received")

        when (val decision = CommandVerifier.verify(this, data)) {
            is CommandVerifier.Decision.Invalid -> {
                android.util.Log.w("PocketFinder", "Push command rejected: ${decision.code}")
                // Only backend-signed rejections are worth reporting; forged pushes are dropped.
                if (decision.reportable && decision.requestId != null) {
                    Reporter.reportError(this, decision.requestId, decision.code, decision.message)
                }
            }
            is CommandVerifier.Decision.Valid -> dispatch(decision)
        }
    }

    private fun dispatch(command: CommandVerifier.Decision.Valid) {
        if (!Perms.fine(this) && !Perms.coarse(this)) {
            Reporter.reportError(this, command.requestId, "PERMISSION_DENIED", "Location permission not granted")
            return
        }
        if (!Perms.locationEnabled(this)) {
            Reporter.reportError(this, command.requestId, "LOCATION_DISABLED", "Location services are off")
            return
        }
        // Android 10+ requires background location to fix while invisible; Android 14
        // also requires it to start a location FGS from the background.
        if (!Perms.background(this) && !Perms.appVisible(this)) {
            Reporter.reportError(
                this, command.requestId, "BACKGROUND_PERMISSION_DENIED",
                "Allow location \"all the time\" to be found while the app is closed"
            )
            return
        }

        val intent = Intent(this, LocationSessionService::class.java)
            .setAction(LocationSessionService.ACTION_RUN)
            .putExtra(LocationSessionService.EXTRA_REQUEST_ID, command.requestId)
            .putExtra(LocationSessionService.EXTRA_EXPIRES_AT, command.expiresAtMs)

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (t: Throwable) {
            // Android 12+ FGS start restriction or OEM policy. Best effort: one short
            // in-process acquisition while the FCM wake-up still holds the process.
            runInlineFallback(command)
        }
    }

    private fun runInlineFallback(command: CommandVerifier.Decision.Valid) {
        val remaining = command.expiresAtMs - System.currentTimeMillis() - 2_000L
        if (remaining < 3_000L) {
            Reporter.reportError(this, command.requestId, "FGS_BLOCKED", "Foreground service not allowed")
            return
        }
        val timeout = minOf(PfConfig.acquireTimeoutMs, remaining, 12_000L)
        LocationAcquirer(this, timeout).start { outcome ->
            if (outcome is LocationAcquirer.Outcome.Failure && outcome.code == "LOCATION_UNAVAILABLE") {
                Reporter.reportError(this, command.requestId, "FGS_BLOCKED", "Background execution was blocked")
            } else {
                Reporter.send(this, command.requestId, outcome)
            }
        }
    }
}
