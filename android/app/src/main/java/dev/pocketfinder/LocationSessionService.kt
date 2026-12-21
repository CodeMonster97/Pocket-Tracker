package dev.pocketfinder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager

/**
 * Exists only for the duration of one lookup (<=45 s).
 *
 * Android requires a foreground service to keep a background process alive long
 * enough to obtain a GNSS fix. It is started from a high-priority FCM message,
 * which is the documented Android 12+ exemption, and it stops itself as soon as
 * the result has been uploaded (State C).
 */
class LocationSessionService : Service() {

    private var acquirer: LocationAcquirer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var finished = false
    private val handler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val requestId = intent?.getStringExtra(EXTRA_REQUEST_ID)
        val expiresAt = intent?.getLongExtra(EXTRA_EXPIRES_AT, 0L) ?: 0L
        if (requestId.isNullOrEmpty() || finished || acquirer != null) {
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            startInForeground()
        } catch (t: Throwable) {
            Reporter.reportError(this, requestId, "FGS_BLOCKED", t.javaClass.simpleName) { stopEverything() }
            return START_NOT_STICKY
        }

        acquireWakeLock()

        val remaining = expiresAt - System.currentTimeMillis() - 2_000L
        val timeout = minOf(PfConfig.acquireTimeoutMs, remaining.coerceAtLeast(5_000L), PfConfig.HARD_CAP_MS)

        val acquisition = LocationAcquirer(this, timeout)
        acquirer = acquisition
        acquisition.start { outcome ->
            Reporter.send(this, requestId, outcome) { stopEverything() }
        }

        // Safety net: never outlive the hard cap even if a provider callback hangs.
        handler.postDelayed({
            if (!finished) {
                acquisition.cancel()
                Reporter.send(
                    this, requestId,
                    LocationAcquirer.Outcome.Failure("LOCATION_TIMEOUT", "Acquisition hard cap reached")
                ) { stopEverything() }
            }
        }, PfConfig.HARD_CAP_MS + 5_000L)

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        finished = true
        handler.removeCallbacksAndMessages(null)
        acquirer?.cancel()
        acquirer = null
        releaseWakeLock()
        super.onDestroy()
    }

    private fun startInForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(PfConfig.NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(PfConfig.NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, SetupActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, PfConfig.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_locate)
            .setContentTitle("PocketFinder")
            .setContentText("Locating this device…")
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .build()
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketFinder:locate").apply {
                setReferenceCounted(false)
                acquire(60_000L)
            }
        } catch (_: Throwable) {
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (_: Throwable) {
        }
        wakeLock = null
    }

    private fun stopEverything() {
        if (finished) return
        finished = true
        handler.removeCallbacksAndMessages(null)
        acquirer?.cancel()
        acquirer = null
        releaseWakeLock()
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        stopSelf()
    }

    companion object {
        const val ACTION_RUN = "dev.pocketfinder.action.RUN"
        const val EXTRA_REQUEST_ID = "request_id"
        const val EXTRA_EXPIRES_AT = "expires_at"

        fun ensureChannel(ctx: Context) {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(PfConfig.CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                PfConfig.CHANNEL_ID,
                "Location lookups",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shown only while a requested location is being acquired"
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
            nm.createNotificationChannel(channel)
        }
    }
}
