package com.custom.chronosnav

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationManager
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors

object WeatherFetcher {

    private val executor = Executors.newSingleThreadExecutor()

    private const val DEFAULT_LAT = -6.9667
    private const val DEFAULT_LON = 110.4167

    @SuppressLint("MissingPermission")
    fun fetchAndSendOnce(context: Context, onComplete: (Boolean) -> Unit) {
        executor.execute {
            try {
                val loc = getBestLastLocation(context)
                val lat = loc?.latitude ?: DEFAULT_LAT
                val lon = loc?.longitude ?: DEFAULT_LON

                val urlStr = String.format(
                    Locale.US,
                    "https://api.open-meteo.com/v1/forecast?latitude=%.4f&longitude=%.4f&current_weather=true",
                    lat,
                    lon
                )

                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 6000
                    readTimeout = 6000
                }

                val code = conn.responseCode
                if (code != HttpURLConnection.HTTP_OK) {
                    conn.disconnect()
                    BleChronosManager.log("WEATHER [ERR] HTTP $code")
                    onComplete(false)
                    return@execute
                }

                val body = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()

                val root = JSONObject(body)
                val current = root.optJSONObject("current_weather")
                if (current == null) {
                    BleChronosManager.log("WEATHER [ERR] Data current_weather kosong")
                    onComplete(false)
                    return@execute
                }

                val tempC = current.optDouble("temperature", Double.NaN)
                val windKmh = current.optDouble("windspeed", 0.0)
                val wmoCode = current.optInt("weathercode", -1)

                if (tempC.isNaN()) {
                    BleChronosManager.log("WEATHER [ERR] Suhu tidak valid")
                    onComplete(false)
                    return@execute
                }

                val label = wmoToLabel(wmoCode)
                val packet = ChronosProtocol.buildWeatherPacket(
                    tempC = tempC,
                    weatherCode = wmoCode.coerceAtLeast(0),
                    windSpeedKmh = windKmh,
                    conditionLabel = label
                )
                BleChronosManager.sendPacket(packet)
                BleChronosManager.log(
                    String.format(Locale.US, "WEATHER [ONCE -> S3] -> %.1fC, %s (angin %.1f km/j)", tempC, label, windKmh)
                )
                onComplete(true)
            } catch (e: Exception) {
                BleChronosManager.log("WEATHER [ERR] ${e.message ?: "gagal ambil cuaca"}")
                onComplete(false)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun getBestLastLocation(context: Context): Location? {
        return try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
            val gps = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
            val net = lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            when {
                gps != null && net != null -> if (gps.time >= net.time) gps else net
                gps != null -> gps
                net != null -> net
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun wmoToLabel(code: Int): String = when (code) {
        0 -> "Cerah"
        1, 2 -> "Cerah Berawan"
        3 -> "Berawan"
        45, 48 -> "Berkabut"
        51, 53, 55 -> "Gerimis"
        56, 57 -> "Gerimis Beku"
        61, 63, 65 -> "Hujan"
        66, 67 -> "Hujan Beku"
        71, 73, 75, 77 -> "Salju"
        80, 81, 82 -> "Hujan Lokal"
        85, 86 -> "Salju Lokal"
        95 -> "Badai Petir"
        96, 99 -> "Petir & Es"
        else -> "Cuaca"
    }
}
