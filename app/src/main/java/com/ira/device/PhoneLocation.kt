package com.ira.device

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import androidx.core.content.ContextCompat
import org.json.JSONObject
import kotlin.math.roundToLong

/**
 * The phone's approximate location for IRA (weather where you are, "where am I?"), only when the
 * owner turned on "Share my location" and allowed approximate location. Rounded to 2 decimals
 * (about 1 km) before it leaves this object; sent only to the owner's own brain with a request.
 */
object PhoneLocation {
    private const val FRESH_MS = 10 * 60 * 1000L
    @Volatile private var latest: Location? = null

    fun permitted(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** (lat, lon) rounded to about 1 km, or null when sharing is off, not allowed or unknown. */
    fun current(context: Context): Pair<Double, Double>? {
        if (!DeviceSettings(context).shareLocation || !permitted(context)) return null
        val best = lastKnown(context)
        if (best == null || System.currentTimeMillis() - best.time > FRESH_MS) refresh(context)
        return best?.let { round(it.latitude) to round(it.longitude) }
    }

    fun round(value: Double): Double = (value * 100).roundToLong() / 100.0

    /** The JSON the brain accepts: {"lat": 31.22, "lon": 75.77}. */
    fun json(location: Pair<Double, Double>): JSONObject = JSONObject().put("lat", round(location.first)).put("lon", round(location.second))

    @SuppressLint("MissingPermission")  // checked in current()
    private fun lastKnown(context: Context): Location? {
        val manager = context.getSystemService(LocationManager::class.java) ?: return null
        val found = manager.getProviders(true).mapNotNull { runCatching { manager.getLastKnownLocation(it) }.getOrNull() }
        return (found + listOfNotNull(latest)).maxByOrNull { it.time }
    }

    /** Asks for a fresh fix in the background; the next request uses it. */
    @SuppressLint("MissingPermission")
    private fun refresh(context: Context) {
        val manager = context.getSystemService(LocationManager::class.java) ?: return
        val provider = listOf(LocationManager.NETWORK_PROVIDER, "fused", LocationManager.GPS_PROVIDER)
            .firstOrNull { runCatching { manager.isProviderEnabled(it) }.getOrDefault(false) } ?: return
        if (Build.VERSION.SDK_INT >= 30) {
            runCatching { manager.getCurrentLocation(provider, null, context.mainExecutor) { it?.let { fix -> latest = fix } } }
        } else {
            @Suppress("DEPRECATION")
            runCatching { manager.requestSingleUpdate(provider, { fix -> latest = fix }, android.os.Looper.getMainLooper()) }
        }
    }
}
