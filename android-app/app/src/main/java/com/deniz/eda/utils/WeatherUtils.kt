package com.deniz.eda.utils

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Hava durumu Open-Meteo üzerinden alınır; wttr.in erişilemediğinde de çalışır.
 * Bugün/yarın/öbür gün tahmini ve hava koşuluna göre kıyafet önerisi verir.
 */
object WeatherUtils {
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(18, TimeUnit.SECONDS)
        .build()

    private data class Forecast(
        val json: JSONObject,
        val hourly: JSONObject,
        val daily: JSONObject
    )

    private fun fetchForecast(lat: Double, lon: Double): Forecast {
        val url = "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
            "&current=temperature_2m,apparent_temperature,relative_humidity_2m,precipitation,weather_code,wind_speed_10m" +
            "&hourly=temperature_2m,apparent_temperature,precipitation_probability,weather_code,wind_speed_10m" +
            "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max" +
            "&forecast_days=3&timezone=auto"
        val request = Request.Builder().url(url).header("User-Agent", "EDA-Android/1.8").build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IllegalStateException("HTTP ${response.code}")
            val json = JSONObject(response.body?.string() ?: throw IllegalStateException("Empty weather response"))
            return Forecast(json, json.getJSONObject("hourly"), json.getJSONObject("daily"))
        }
    }

    suspend fun havaDurumuMetni(enlem: Double, boylam: Double, hitap: String, gun: Int = 0): String =
        withContext(Dispatchers.IO) {
            try {
                val forecast = fetchForecast(enlem, boylam)
                val daily = forecast.daily
                val hourly = forecast.hourly
                val dates = daily.getJSONArray("time")
                val target = LocalDate.now().plusDays(gun.coerceIn(0, 2).toLong()).toString()
                var dayIndex = -1
                for (i in 0 until dates.length()) if (dates.optString(i) == target) { dayIndex = i; break }
                if (dayIndex < 0) throw IllegalStateException("Forecast date missing")

                val max = daily.getJSONArray("temperature_2m_max").optDouble(dayIndex, Double.NaN)
                val min = daily.getJSONArray("temperature_2m_min").optDouble(dayIndex, Double.NaN)
                val code = daily.getJSONArray("weather_code").optInt(dayIndex, -1)
                val rain = daily.getJSONArray("precipitation_probability_max").optInt(dayIndex, -1)
                val times = hourly.getJSONArray("time")
                val temps = hourly.getJSONArray("temperature_2m")
                val feels = hourly.getJSONArray("apparent_temperature")
                val codes = hourly.getJSONArray("weather_code")
                val winds = hourly.getJSONArray("wind_speed_10m")
                val currentHour = LocalDateTime.now().hour
                val candidates = (0 until times.length()).filter { times.optString(it).startsWith(target) }
                val hourIndex = if (gun == 0) {
                    candidates.minByOrNull { i -> abs((times.optString(i).substringAfter('T').take(2).toIntOrNull() ?: currentHour) - currentHour) }
                } else {
                    candidates.firstOrNull { times.optString(it).endsWith("12:00") } ?: candidates.firstOrNull()
                } ?: -1
                val temp = if (gun == 0 && hourIndex >= 0) temps.optDouble(hourIndex, Double.NaN) else max
                val feelsTemp = if (gun == 0 && hourIndex >= 0) feels.optDouble(hourIndex, temp) else temp
                val hourCode = if (hourIndex >= 0) codes.optInt(hourIndex, code) else code
                val wind = if (hourIndex >= 0) winds.optDouble(hourIndex, Double.NaN) else Double.NaN
                if (max.isNaN() || min.isNaN() || temp.isNaN()) throw IllegalStateException("Temperature missing")

                val date = LocalDate.parse(target).format(DateTimeFormatter.ofPattern("d MMMM", Locale("tr", "TR")))
                val dayName = when (gun) { 1 -> "Yarın"; 2 -> "Öbür gün"; else -> "Bugün" }
                val conditions = weatherText(hourCode)
                val clothing = clothingAdvice(feelsTemp, rain)
                val rainText = if (rain >= 0) " Yağış ihtimali yüzde $rain." else ""
                val windText = if (!wind.isNaN()) " Rüzgâr saatte yaklaşık ${wind.toInt()} kilometre." else ""
                val feelsText = if (!feelsTemp.isNaN()) " Hissedilen sıcaklık yaklaşık ${feelsTemp.toInt()} derece." else ""
                return@withContext "$dayName, $date hava durumu: $conditions. Sıcaklık ${temp.toInt()} derece; günün en düşüğü ${min.toInt()}, en yükseği ${max.toInt()} derece.$feelsText$rainText$windText Kıyafet önerim: $clothing"
            } catch (e: Exception) {
                "Hava durumu şu an alınamadı $hitap. İnternet bağlantısını kontrol edip tekrar deneyebilirsin."
            }
        }

    suspend fun kiyafetOnerisi(enlem: Double, boylam: Double, hitap: String): String =
        withContext(Dispatchers.IO) {
            try {
                val forecast = fetchForecast(enlem, boylam)
                val current = forecast.json.getJSONObject("current")
                val temp = current.optDouble("temperature_2m", Double.NaN)
                val feels = current.optDouble("apparent_temperature", temp)
                val code = current.optInt("weather_code", -1)
                val wind = current.optDouble("wind_speed_10m", Double.NaN)
                val rain = current.optDouble("precipitation", 0.0)
                if (temp.isNaN()) throw IllegalStateException("Current temperature missing")
                val advice = clothingAdvice(feels, if (rain > 0 || code in listOf(51,53,55,61,63,65,80,81,82,95,96,99)) 80 else -1)
                val windAdvice = if (!wind.isNaN() && wind >= 25) " Rüzgâr güçlü; rüzgâr geçirmeyen bir dış katman da iyi olur." else ""
                "Şu an hava ${weatherText(code)}, ${temp.toInt()} derece; hissedilen ${feels.toInt()} derece. $advice$windAdvice $hitap"
            } catch (e: Exception) {
                "Kıyafet önerisi için güncel hava verisini alamadım $hitap. İnternet bağlantısını kontrol edip tekrar deneyebilirsin."
            }
        }

    suspend fun havaDurumuOzet(enlem: Double, boylam: Double, hitap: String): String =
        withContext(Dispatchers.IO) {
            try {
                val forecast = fetchForecast(enlem, boylam)
                val daily = forecast.daily
                fun day(i: Int, name: String): String {
                    val code = daily.getJSONArray("weather_code").optInt(i, -1)
                    val min = daily.getJSONArray("temperature_2m_min").optInt(i, 0)
                    val max = daily.getJSONArray("temperature_2m_max").optInt(i, 0)
                    return "$name ${weatherText(code)}, $min ile $max derece"
                }
                val current = forecast.json.getJSONObject("current")
                val feels = current.optDouble("apparent_temperature", current.optDouble("temperature_2m", Double.NaN))
                val code = current.optInt("weather_code", -1)
                val rainChance = daily.getJSONArray("precipitation_probability_max").optInt(0, -1)
                val clothing = if (!feels.isNaN()) clothingAdvice(feels, rainChance) else "Hava sıcaklığına göre kıyafet önerisi şu an oluşturulamadı."
                "${day(0, "Bugün")}. ${day(1, "Yarın")}. Bugün için kıyafet önerim: $clothing $hitap"
            } catch (e: Exception) {
                "Hava durumu şu an alınamadı $hitap. İnternet bağlantısını kontrol edip tekrar deneyebilirsin."
            }
        }

    private fun clothingAdvice(feels: Double, rainChance: Int): String {
        val warmth = when {
            feels <= 2 -> "Çok soğuk: kalın kışlık mont, sıcak katmanlar ve atkı giy; bere ve eldiven de iyi olur."
            feels <= 8 -> "Soğuk: sıcak tutan kalın mont giy; gerekirse atkı kullan."
            feels <= 14 -> "Serin: mont veya kalın ceket giy; ince kıyafetle çıkma."
            feels <= 19 -> "Hafif serin: ince mont ya da ceket al."
            feels <= 25 -> "Ilık: uzun veya kısa kollu rahat kıyafetler uygun; ince bir katman alabilirsin."
            else -> "Sıcak: hafif, nefes alan kıyafetler giy."
        }
        val rain = if (rainChance >= 50) " Yağmur ihtimali yüksek; şemsiye veya su geçirmez mont al." else ""
        return warmth + rain
    }

    private fun weatherText(code: Int): String = when (code) {
        0 -> "gökyüzü açık"
        1 -> "çoğunlukla açık"
        2 -> "parçalı bulutlu"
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
