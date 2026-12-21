package dev.pocketfinder

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import org.json.JSONObject

/** Permission / service state helpers. Read-only; nothing here prompts the user. */
object Perms {

    fun granted(ctx: Context, permission: String): Boolean =
        ctx.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    fun fine(ctx: Context): Boolean = granted(ctx, Manifest.permission.ACCESS_FINE_LOCATION)

    fun coarse(ctx: Context): Boolean = granted(ctx, Manifest.permission.ACCESS_COARSE_LOCATION)

    /** True when the app may use location while it has no visible activity. */
    fun background(ctx: Context): Boolean = when {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q -> fine(ctx)
        else -> granted(ctx, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
    }

    fun notifications(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 33 || granted(ctx, Manifest.permission.POST_NOTIFICATIONS)

    fun locationEnabled(ctx: Context): Boolean {
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                lm.isLocationEnabled
            } else {
                lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                    lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
            }
        } catch (_: Exception) {
            false
        }
    }

    /** Coarse heuristic used only to decide whether a background FGS start is legal. */
    fun appVisible(ctx: Context): Boolean {
        return try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val procs = am.runningAppProcesses ?: return false
            procs.any { it.processName == ctx.packageName && it.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND }
        } catch (_: Exception) {
            false
        }
    }

    fun snapshot(ctx: Context): JSONObject = JSONObject()
        .put("fine", fine(ctx))
        .put("coarse", coarse(ctx))
        .put("background", background(ctx))
        .put("notifications", notifications(ctx))
        .put("location_enabled", locationEnabled(ctx))
        .put("sdk_int", Build.VERSION.SDK_INT)
}
