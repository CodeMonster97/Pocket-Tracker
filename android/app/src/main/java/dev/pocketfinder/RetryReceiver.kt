package dev.pocketfinder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Fired by a single inexact alarm, only after a failed registration or upload.
 * Does one attempt, then either stops (success) or reschedules with backoff.
 */
class RetryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_RETRY) return
        val pending = goAsync()
        val app = context.applicationContext
        var remaining = 2

        fun done() {
            remaining -= 1
            if (remaining == 0) pending.finish()
        }

        Registrar.ensureRegistered(app) { done() }
        Reporter.flushPending(app) { done() }
    }

    companion object {
        const val ACTION_RETRY = "dev.pocketfinder.RETRY"
    }
}
