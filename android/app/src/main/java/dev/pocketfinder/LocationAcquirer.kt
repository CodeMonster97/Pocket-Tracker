package dev.pocketfinder

import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import com.google.android.gms.tasks.Task

/**
 * Bounded, accuracy-first fix acquisition.
 *
 * - Prefers Fused Location Provider, falls back to LocationManager (no Play Services).
 * - Stops as soon as a fresh fix meets the accuracy target; otherwise keeps the best
 *   candidate until the timeout.
 * - Never labels a cached fix as fresh: freshness is computed from the fix timestamp.
 * - Always releases listeners/tasks, whatever the outcome.
 */
class LocationAcquirer(
    private val ctx: Context,
    private val timeoutMs: Long
) {

    data class Fix(
        val latitude: Double,
        val longitude: Double,
        val accuracyM: Double,
        val altitude: Double?,
        val speedMps: Float?,
        val bearingDeg: Float?,
        val provider: String,
        val timeMs: Long,
        val isCached: Boolean
    )

    sealed class Outcome {
        data class Success(val fix: Fix) : Outcome()
        data class Failure(val code: String, val message: String) : Outcome()
    }

    private val handler = Handler(Looper.getMainLooper())
    private var onResult: ((Outcome) -> Unit)? = null
    private var finished = false

    private var bestFresh: Location? = null
    private var bestCached: Location? = null

    private var fused: FusedLocationProviderClient? = null
    private var locationCallback: LocationCallback? = null
    private var currentTask: Task<Location>? = null
    private val cancellation = CancellationTokenSource()
    private var legacyManager: LocationManager? = null
    private var legacyListener: LocationListener? = null

    private val timeoutRunnable = Runnable {
        val fix = bestFresh ?: bestCached
        if (fix != null) {
            finish(Outcome.Success(toFix(fix)))
        } else {
            finish(Outcome.Failure("LOCATION_TIMEOUT", "No usable fix within ${timeoutMs / 1000}s"))
        }
    }

    fun start(cb: (Outcome) -> Unit) {
        onResult = cb
        if (finished) return
        if (!Perms.coarse(ctx)) {
            finish(Outcome.Failure("PERMISSION_DENIED", "Location permission not granted"))
            return
        }
        if (!Perms.locationEnabled(ctx)) {
            finish(Outcome.Failure("LOCATION_DISABLED", "Location services are off"))
            return
        }

        handler.postDelayed(timeoutRunnable, timeoutMs.coerceAtMost(PfConfig.HARD_CAP_MS))

        val client = try {
            LocationServices.getFusedLocationProviderClient(ctx)
        } catch (_: Throwable) {
            null
        }
        fused = client
        if (client != null && startFused(client)) return
        if (!finished) startLegacy()
    }

    /** @return true when FLP listeners were successfully attached. */
    private fun startFused(client: FusedLocationProviderClient): Boolean = try {
        client.lastLocation.addOnSuccessListener { loc -> loc?.let { consider(it) } }

        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1_000L)
            .setMinUpdateDistanceMeters(0f)
            .setWaitForAccurateLocation(false)
            .build()

        val cb = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                for (loc in result.locations) consider(loc)
            }
        }
        locationCallback = cb
        client.requestLocationUpdates(request, cb, Looper.getMainLooper())

        // A single-shot request often returns faster than the first update tick.
        currentTask = client.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, cancellation.token)
            .addOnSuccessListener { loc -> loc?.let { consider(it) } }
        true
    } catch (se: SecurityException) {
        finish(Outcome.Failure("PERMISSION_DENIED", "Location permission denied"))
        false
    } catch (_: Throwable) {
        stopListening()
        false
    }

    private fun startLegacy() {
        if (finished) return
        try {
            val manager = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            legacyManager = manager
            val listener = object : LocationListener {
                override fun onLocationChanged(location: Location) = consider(location)
                override fun onProviderEnabled(provider: String) {}
                override fun onProviderDisabled(provider: String) {}
                @Deprecated("Deprecated in Java")
                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            }
            legacyListener = listener

            var requested = 0
            for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                try {
                    if (!manager.isProviderEnabled(provider)) continue
                    manager.getLastKnownLocation(provider)?.let { consider(it) }
                    manager.requestLocationUpdates(provider, 1_000L, 0f, listener, Looper.getMainLooper())
                    requested++
                } catch (se: SecurityException) {
                    throw se
                } catch (_: Throwable) {
                    // Provider vanished; try the next one.
                }
            }
            if (requested == 0) {
                try {
                    manager.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER)?.let { consider(it) }
                } catch (_: Throwable) {
                }
            }
        } catch (se: SecurityException) {
            finish(Outcome.Failure("PERMISSION_DENIED", "Location permission denied"))
        } catch (_: Throwable) {
            finish(Outcome.Failure("LOCATION_UNAVAILABLE", "No usable location provider"))
        }
    }

    private fun consider(location: Location) {
        if (finished) return
        if (location.accuracy <= 0f) return
        val age = System.currentTimeMillis() - location.time
        if (age > PfConfig.maxFixAgeMs) return

        if (age <= PfConfig.FRESH_AGE_MS) {
            val previous = bestFresh
            if (previous == null || location.accuracy < previous.accuracy ||
                (location.accuracy == previous.accuracy && location.time > previous.time)
            ) {
                bestFresh = location
            }
            // Accuracy-first: keep acquiring until a fresh fix the user would call
            // precise (<= target accuracy) arrives, or the bounded timeout ends.
            if (location.accuracy <= PfConfig.targetAccuracyM && age <= 5_000L) {
                finish(Outcome.Success(toFix(location)))
            }
        } else {
            val previous = bestCached
            if (previous == null || location.accuracy < previous.accuracy) bestCached = location
        }
    }

    private fun toFix(location: Location): Fix {
        val age = System.currentTimeMillis() - location.time
        return Fix(
            latitude = location.latitude,
            longitude = location.longitude,
            accuracyM = location.accuracy.toDouble(),
            altitude = if (location.hasAltitude()) location.altitude else null,
            speedMps = if (location.hasSpeed()) location.speed else null,
            bearingDeg = if (location.hasBearing()) location.bearing else null,
            provider = location.provider ?: if (fused != null) "fused" else "unknown",
            timeMs = location.time,
            isCached = age > PfConfig.FRESH_AGE_MS
        )
    }

    /** Cancels without invoking the callback (used when the session is torn down). */
    fun cancel() {
        if (finished) return
        finished = true
        handler.removeCallbacksAndMessages(null)
        stopListening()
        onResult = null
    }

    private fun finish(outcome: Outcome) {
        if (finished) return
        finished = true
        handler.removeCallbacksAndMessages(null)
        stopListening()
        val cb = onResult
        onResult = null
        cb?.invoke(outcome)
    }

    private fun stopListening() {
        try {
            locationCallback?.let { cb -> fused?.removeLocationUpdates(cb) }
        } catch (_: Throwable) {
        }
        try {
            cancellation.cancel()
        } catch (_: Throwable) {
        }
        try {
            legacyListener?.let { l -> legacyManager?.removeUpdates(l) }
        } catch (_: Throwable) {
        }
        locationCallback = null
        currentTask = null
        legacyListener = null
    }
}
