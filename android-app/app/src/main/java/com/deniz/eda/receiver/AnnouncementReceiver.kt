package com.deniz.eda.receiver

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.deniz.eda.core.Settings
import com.deniz.eda.service.EdaForegroundService
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.concurrent.thread

class AnnouncementReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        Settings.init(context)
        when (action) {
            AnnouncementScheduler.ACTION_TIME -> {
                if (!Settings.halfHourlyClockEnabled) return
                val now = java.text.SimpleDateFormat("h:mm a", Locale("en", "US")).format(java.util.Date())
                speak(context, "Saat $now.")
                AnnouncementScheduler.scheduleNextTime(context)
            }
            AnnouncementScheduler.ACTION_TODAY_WEATHER -> {
                if (!Settings.todayWeatherEnabled) return
                val pending = goAsync()
                thread(name = "EDA-today-weather") {
                    try {
                        speak(context, todayWeather(context))
                    } catch (e: Exception) {
                        Log.e("EDA-Announcements", "Today's forecast failed: ${e.message}", e)
                        speak(context, "Bugünün hava durumu şu anda alınamıyor. İnternet bağlantısını kontrol edebilirsin.")
                    } finally {
                        AnnouncementScheduler.scheduleNextTodayWeather(context)
                        pending.finish()
                    }
                }
            }
            AnnouncementScheduler.ACTION_WEATHER -> {
                if (!Settings.tomorrowWeatherEnabled) return
                val pending = goAsync()
                thread(name = "EDA-weather-forecast") {
                    try {
                        speak(context, tomorrowWeather(context))
                    } catch (e: Exception) {
                        Log.e("EDA-Announcements", "Forecast failed: ${e.message}", e)
                        speak(context, "Yarının hava tahmini şu anda alınamıyor. İnternet bağlantısını kontrol edebilirsin.")
                    } finally {
                        AnnouncementScheduler.scheduleNextWeather(context)
                        pending.finish()
                    }
                }
            }
        }
    }

    private fun speak(context: Context, message: String) {
        try {
            val serviceIntent = Intent(context, EdaForegroundService::class.java)
                .setAction("ACTION_SPEAK")
                .putExtra("text", message)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(context, serviceIntent)
            } else {
                context.startService(serviceIntent)
            }
        } catch (e: Exception) {
            Log.e("EDA-Announcements", "Could not speak announcement: ${e.message}", e)
        }
    }

    private fun tomorrowWeather(context: Context): String {
        val location = getLocation(context)
        // Tabriz fallback is used only when Android has no permitted last-known location.
        val lat = location?.latitude ?: 38.08
        val lon = location?.longitude ?: 46.29
        val url = URL(
            "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
                "&hourly=temperature_2m,apparent_temperature,precipitation_probability,weather_code,wind_speed_10m" +
                "&forecast_days=3&timezone=auto"
        )
        val connection = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 12000
            readTimeout = 12000
            requestMethod = "GET"
            setRequestProperty("User-Agent", "EDA-Android/1.7")
        }
        try {
            if (connection.responseCode !in 200..299) throw IllegalStateException("HTTP ${connection.responseCode}")
            val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            val hourly = json.getJSONObject("hourly")
            val times = hourly.getJSONArray("time")
            val temps = hourly.getJSONArray("temperature_2m")
            val feels = hourly.getJSONArray("apparent_temperature")
            val rain = hourly.getJSONArray("precipitation_probability")
            val codes = hourly.getJSONArray("weather_code")
            val winds = hourly.getJSONArray("wind_speed_10m")
            val targetDate = LocalDate.now().plusDays(1).toString()
            var chosen = -1
            var fallback = -1
            for (i in 0 until times.length()) {
                val time = times.optString(i)
                if (time.startsWith(targetDate)) {
                    if (fallback < 0) fallback = i
                    if (time.endsWith("12:00")) { chosen = i; break }
                }
            }
            if (chosen < 0) chosen = fallback
            if (chosen < 0) throw IllegalStateException("No hourly forecast for tomorrow")

            val temp = temps.optDouble(chosen, Double.NaN)
            val feelsTemp = feels.optDouble(chosen, temp)
            val rainChance = rain.optInt(chosen, -1)
            val code = codes.optInt(chosen, -1)
            val wind = winds.optDouble(chosen, Double.NaN)
            if (temp.isNaN()) throw IllegalStateException("Temperature unavailable")
            val dateText = LocalDate.now().plusDays(1).format(DateTimeFormatter.ofPattern("d MMMM", Locale("tr", "TR")))
            val conditions = weatherText(code)
            val clothing = when {
                feelsTemp <= 5 -> "Hava oldukça soğuk olacak; kalın mont, sıcak katmanlar ve gerekirse atkı takmanı öneririm."
                feelsTemp <= 12 -> "Hava serin ve soğuk olacak; kalın ya da sıcak tutan bir mont giy."
                feelsTemp <= 18 -> "Hava serin olabilir; ince mont veya ceket al. Kalın mont şart görünmüyor."
                else -> "Kalın mont gerekmiyor; hafif kıyafetler yeterli olabilir."
            }
            val rainText = if (rainChance >= 0) " Yağış ihtimali yüzde $rainChance." else ""
            val windText = if (!wind.isNaN()) " Rüzgâr saatte yaklaşık ${wind.toInt()} kilometre." else ""
            val feelsText = if (!feelsTemp.isNaN()) " Hissedilen sıcaklık yaklaşık ${feelsTemp.toInt()} derece." else ""
            return "Yarın, $dateText için hava tahmini: $conditions, sıcaklık yaklaşık ${temp.toInt()} derece.$feelsText$rainText$windText $clothing"
        } finally {
            connection.disconnect()
        }
    }

    private fun todayWeather(context: Context): String {
        val location = getLocation(context)
        val lat = location?.latitude ?: 38.08
        val lon = location?.longitude ?: 46.29
        val url = URL(
            "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
                "&hourly=temperature_2m,apparent_temperature,precipitation_probability,weather_code,wind_speed_10m" +
                "&forecast_days=2&timezone=auto"
        )
        val connection = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 12000
            readTimeout = 12000
            requestMethod = "GET"
            setRequestProperty("User-Agent", "EDA-Android/1.7")
        }
        try {
            if (connection.responseCode !in 200..299) throw IllegalStateException("HTTP ${connection.responseCode}")
            val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            val hourly = json.getJSONObject("hourly")
            val times = hourly.getJSONArray("time")
            val temps = hourly.getJSONArray("temperature_2m")
            val feels = hourly.getJSONArray("apparent_temperature")
            val rain = hourly.getJSONArray("precipitation_probability")
            val codes = hourly.getJSONArray("weather_code")
            val winds = hourly.getJSONArray("wind_speed_10m")
            val today = LocalDate.now().toString()
            val indices = (0 until times.length()).filter { times.optString(it).startsWith(today) }
            if (indices.isEmpty()) throw IllegalStateException("No forecast for today")
            val nowHour = LocalDateTime.now().hour
            val chosen = indices.minByOrNull { i ->
                kotlin.math.abs((times.optString(i).substringAfter('T').take(2).toIntOrNull() ?: nowHour) - nowHour)
            } ?: throw IllegalStateException("No current hour")
            val validTemps = indices.mapNotNull { i ->
                val value = temps.optDouble(i, Double.NaN)
                if (value.isNaN()) null else value
            }
            val temp = temps.optDouble(chosen, Double.NaN)
            val feelsTemp = feels.optDouble(chosen, temp)
            val rainChance = indices.map { rain.optInt(it, -1) }.filter { it >= 0 }.maxOrNull() ?: rain.optInt(chosen, -1)
            val code = codes.optInt(chosen, -1)
            val wind = winds.optDouble(chosen, Double.NaN)
            if (temp.isNaN() || validTemps.isEmpty()) throw IllegalStateException("Temperature unavailable")
            val dateText = LocalDate.now().format(DateTimeFormatter.ofPattern("d MMMM", Locale("tr", "TR")))
            val conditions = weatherText(code)
            val clothing = when {
                feelsTemp <= 5 -> "Hava oldukça soğuk; kalın mont ve sıcak katmanlar giy."
                feelsTemp <= 12 -> "Hava soğuk; sıcak tutan mont giy."
                feelsTemp <= 18 -> "Hava serin; ince mont veya ceket al. Kalın mont şart değil."
                else -> "Kalın mont gerekmiyor; hafif kıyafetler yeterli olabilir."
            }
            val rainText = if (rainChance >= 0) " Gün içindeki yağış ihtimali yüzde $rainChance'a kadar çıkabilir." else ""
            val windText = if (!wind.isNaN()) " Rüzgâr saatte yaklaşık ${wind.toInt()} kilometre." else ""
            val feelsText = if (!feelsTemp.isNaN()) " Hissedilen sıcaklık yaklaşık ${feelsTemp.toInt()} derece." else ""
            return "Bugün, $dateText: $conditions, sıcaklık yaklaşık ${temp.toInt()} derece. Günün tahmini en düşük ${validTemps.minOrNull()!!.toInt()}, en yüksek ${validTemps.maxOrNull()!!.toInt()} derece.$feelsText$rainText$windText $clothing"
        } finally {
            connection.disconnect()
        }
    }

    private fun getLocation(context: Context): Location? {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return null
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        return try {
            val candidates = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
            candidates.mapNotNull { provider ->
                try { manager.getLastKnownLocation(provider) } catch (_: SecurityException) { null }
            }.maxByOrNull { it.time }
        } catch (_: Exception) {
            null
        }
    }

    private fun weatherText(code: Int): String = when (code) {
        0 -> "gökyüzü açık"
        1, 2 -> "az bulutlu"
        3 -> "çok bulutlu"
        45, 48 -> "sisli"
        51, 53, 55, 56, 57 -> "çisenti"
        61, 63, 65, 66, 67 -> "yağmurlu"
        71, 73, 75, 77, 85, 86 -> "kar yağışlı"
        80, 81, 82 -> "sağanak yağışlı"
        95, 96, 99 -> "gök gürültülü fırtına ihtimali"
        else -> "hava durumu değişken"
    }
}
