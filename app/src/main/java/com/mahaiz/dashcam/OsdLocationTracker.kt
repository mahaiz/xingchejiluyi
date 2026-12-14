package com.mahaiz.dashcam

import android.Manifest
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * 获取 GPS 位置 / 速度 / 海拔，并产出用于 OSD 的 [OsdData]。
 *
 * 逆地理编码（高德）按 V1 约束节流：无 Key/离线则只显示坐标；有 Key 则缓存并减少频率。
 */
class OsdLocationTracker(
    private val context: Context,
    private val prefs: DashcamPrefs,
    private val onOsdUpdate: (OsdData) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    private val locked = Object()
    private var lastLocation: Location? = null
    private var lastGeocodeKey: String? = null
    private var lastGeocodeTimeMs: Long = 0L
    private var lastGeocodeText: String? = null

    private var running = false

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            synchronized(locked) {
                lastLocation = location
            }
            emitOsd(location, forceGeocode = true)
        }

        override fun onProviderEnabled(provider: String) {
        }

        override fun onProviderDisabled(provider: String) {
        }

        override fun onStatusChanged(provider: String, status: Int, extras: Bundle) {
        }
    }

    fun start() {
        if (running) return
        running = true

        val hasFine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!hasFine) return

        try {
            locationManager.requestLocationUpdates(
                LocationManager.GPS_PROVIDER,
                1000L,
                0f,
                locationListener
            )
        } catch (t: Throwable) {
            Log.w("OsdLocationTracker", "requestLocationUpdates failed: ${t.message}")
        }
    }

    fun stop() {
        if (!running) return
        running = false
        scope.cancel()
        try {
            locationManager.removeUpdates(locationListener)
        } catch (_: Throwable) {
        }
    }

    private fun emitOsd(location: Location?, forceGeocode: Boolean) {
        if (!running) return

        val loc = location ?: return
        val gpsTimeMs = loc.time.takeIf { it > 0 } ?: System.currentTimeMillis()

        val timeText = formatTime(gpsTimeMs)

        val speedKmH = loc.speed.takeIf { it > 0.5f }?.let { it * 3.6f }
        val speedText = speedKmH?.let { String.format(Locale.US, "%.0f", it) } ?: "--"

        val altitudeText = loc.altitude.takeIf { it > -1000 }?.let { String.format(Locale.US, "%.0f", it) } ?: "--"

        // Geo text: Amap reverse if possible. Otherwise coordinates only.
        val lat = loc.latitude
        val lon = loc.longitude
        val coordsKey = String.format(Locale.US, "%.5f,%.5f", lat, lon)

        val amapKey = prefs.amapApiKey
        if (amapKey.isBlank()) {
            val locationText = "($coordsKey)"
            onOsdUpdate(
                OsdData(
                    timeText = timeText,
                    speedText = "$speedText",
                    locationText = locationText,
                    altitudeText = altitudeText,
                    renderKey = timeText
                )
            )
            return
        }

        synchronized(locked) {
            val nowMs = System.currentTimeMillis()
            val needRequest = forceGeocode || lastGeocodeKey == null ||
                (nowMs - lastGeocodeTimeMs > 20_000L && latLonDistanceKm(lastLocation, loc) > 0.05)

            if (!needRequest && lastGeocodeText != null) {
                onOsdUpdate(
                    OsdData(
                        timeText = timeText,
                        speedText = "$speedText",
                        locationText = lastGeocodeText ?: "($coordsKey)",
                        altitudeText = altitudeText,
                        renderKey = timeText
                    )
                )
                return
            }

            // 不在 Location 回调线程里做 HTTP：避免阻塞导致掉帧/卡顿。
            onOsdUpdate(
                OsdData(
                    timeText = timeText,
                    speedText = "$speedText",
                    locationText = lastGeocodeText ?: "($coordsKey)",
                    altitudeText = altitudeText,
                    renderKey = timeText
                )
            )

            scope.launch {
                val address = tryReverseGeocode(amapKey, lat, lon)
                synchronized(locked) {
                    lastGeocodeKey = coordsKey
                    lastGeocodeTimeMs = nowMs
                    lastGeocodeText = address
                }
                if (!running) return@launch
                val locationText = address ?: "($coordsKey)"
                onOsdUpdate(
                    OsdData(
                        timeText = timeText,
                        speedText = "$speedText",
                        locationText = locationText,
                        altitudeText = altitudeText,
                        renderKey = timeText
                    )
                )
            }
        }
    }

    private fun tryReverseGeocode(amapKey: String, lat: Double, lon: Double): String? {
        return try {
            val url = URL(
                "https://restapi.amap.com/v3/geocode/regeo?key=${amapKey}" +
                    "&location=${lon},${lat}&radius=100&extensions=base"
            )
            val conn = url.openConnection() as HttpURLConnection
            conn.connectTimeout = 1500
            conn.readTimeout = 1500
            conn.requestMethod = "GET"

            val code = conn.responseCode
            if (code != 200) return null
            val reader = BufferedReader(InputStreamReader(conn.inputStream))
            val json = reader.use { it.readText() }

            // 超简化解析：只抓 formatted_address 或 road
            val formatted = Regex("\"formatted_address\"\\s*:\\s*\"(.*?)\"").find(json)?.groupValues?.getOrNull(1)
            formatted?.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }

    private fun formatTime(timeMs: Long): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        return sdf.format(Date(timeMs))
    }

    /**
     * 仅用于粗略节流判断；不用严格地球测距。
     */
    private fun latLonDistanceKm(a: Location?, b: Location?): Double {
        if (a == null || b == null) return Double.MAX_VALUE
        val dLat = (a.latitude - b.latitude).toDouble()
        val dLon = (a.longitude - b.longitude).toDouble()
        // 约 1 度纬度 ~= 111km
        val kmLat = dLat * 111.0
        val kmLon = dLon * 111.0 * abs(Math.cos(Math.toRadians((a.latitude + b.latitude) / 2.0)))
        return kotlin.math.sqrt(kmLat * kmLat + kmLon * kmLon)
    }
}

