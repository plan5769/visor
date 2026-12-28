package com.macedonga.visor.phone

import androidx.annotation.StringRes
import com.macedonga.visor.R
import com.macedonga.visor.kit.protocol.LayoutIconName
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.LocalDateTime
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/** The weather from Open-Meteo (open-meteo.com): free, with no key and no account. Blocking: call it off the main thread. */
internal object OpenMeteo {
    class Place(val name: String, val latitude: Double, val longitude: Double)
    class Hour(val time: LocalDateTime, val celsius: Double, val sky: Sky, val day: Boolean)
    class Day(val date: LocalDate, val high: Double, val low: Double, val sky: Sky, val rain: Int?)
    class Forecast(
        val place: String, val celsius: Double, val feels: Double, val sky: Sky, val day: Boolean, val windKmh: Double,
        val humidity: Int, val hours: List<Hour>, val days: List<Day>,
    )

    /** Geocode [name] via Nominatim -> Photon (Open-Meteo geocoding fails/mis-matches Hangul names). */
    fun place(name: String, language: String): Place? {
        val q = name.trim()
        if (q.isEmpty()) return null
        val enc = URLEncoder.encode(q, "UTF-8")
        val hasHangul = q.any { it in '가'..'힣' }
        var anyAnswered = false
        var lastErr: Exception? = null

        try {
            val arr = JSONArray(getRaw("https://nominatim.openstreetmap.org/search?format=jsonv2&limit=1&accept-language=${language},ko,en&q=$enc", USER_AGENT))
            anyAnswered = true
            val first = arr.optJSONObject(0)
            val lat = first?.optString("lat")?.toDoubleOrNull()
            val lon = first?.optString("lon")?.toDoubleOrNull()
            if (first != null && lat != null && lon != null) {
                val label = first.optString("name").ifBlank {
                    first.optString("display_name").substringBefore(",").trim()
                }.ifBlank { q }
                return Place(label, lat, lon)
            }
        } catch (e: Exception) {
            lastErr = e
        }

        try {
            val obj = JSONObject(getRaw("https://photon.komoot.io/api/?limit=1&q=$enc", USER_AGENT))
            anyAnswered = true
            val feat = obj.optJSONArray("features")?.optJSONObject(0)
            val coords = feat?.optJSONObject("geometry")?.optJSONArray("coordinates")
            if (feat != null && coords != null && coords.length() >= 2) {
                val lon = coords.getDouble(0)
                val lat = coords.getDouble(1)
                val props = feat.optJSONObject("properties")
                val label = props?.optString("name").orEmpty()
                    .ifBlank { props?.optString("city").orEmpty() }
                    .ifBlank { q }
                return Place(label, lat, lon)
            }
        } catch (e: Exception) {
            lastErr = e
        }

        if (!hasHangul) {
            try {
                val json = get("https://geocoding-api.open-meteo.com/v1/search?count=1&format=json&language=$language&name=$enc")
                anyAnswered = true
                val found = json.optJSONArray("results")?.optJSONObject(0)
                if (found != null) {
                    val label = listOf(found.optString("name"), found.optString("country")).filter { it.isNotBlank() }.distinct().joinToString(", ")
                    return Place(label.ifEmpty { q }, found.getDouble("latitude"), found.getDouble("longitude"))
                }
            } catch (e: Exception) {
                lastErr = e
            }
        }

        if (!anyAnswered && lastErr != null) throw lastErr
        return null
    }

    /** Now, the next [HOURS] hours and [days] days from today at [place], falling back to MET Norway on error. */
    fun forecast(place: Place, days: Int): Forecast {
        val primaryErr: Exception = try {
            return openMeteoForecast(place, days)
        } catch (e: Exception) {
            e
        }
        return try {
            metNorwayForecast(place, days)
        } catch (_: Exception) {
            throw primaryErr
        }
    }

    private fun openMeteoForecast(place: Place, days: Int): Forecast {
        val json = get(
            "https://api.open-meteo.com/v1/forecast?latitude=%.2f&longitude=%.2f&timezone=auto&forecast_days=%d&forecast_hours=%d".format(
                Locale.ROOT, place.latitude, place.longitude, days, HOURS + 1,
            ) +
                "&current=temperature_2m,apparent_temperature,relative_humidity_2m,weather_code,is_day,wind_speed_10m" +
                "&hourly=temperature_2m,weather_code,is_day" +
                "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max",
        )
        val now = json.getJSONObject("current")
        val at = LocalDateTime.parse(now.getString("time"))
        val hourly = json.getJSONObject("hourly")
        val hours = hourly.getJSONArray("time").let { times ->
            (0 until times.length()).map { i ->
                Hour(
                    LocalDateTime.parse(times.getString(i)), hourly.getJSONArray("temperature_2m").getDouble(i),
                    Sky.of(hourly.getJSONArray("weather_code").getInt(i)), hourly.getJSONArray("is_day").getInt(i) == 1,
                )
            }
        }.filter { it.time.isAfter(at) }.take(HOURS)
        val daily = json.getJSONObject("daily")
        val dayList = daily.getJSONArray("time").let { dates ->
            (0 until dates.length()).map { i ->
                Day(
                    LocalDate.parse(dates.getString(i)), daily.getJSONArray("temperature_2m_max").getDouble(i),
                    daily.getJSONArray("temperature_2m_min").getDouble(i), Sky.of(daily.getJSONArray("weather_code").getInt(i)),
                    daily.optJSONArray("precipitation_probability_max")?.intOrNull(i),
                )
            }
        }
        return Forecast(
            place.name, now.getDouble("temperature_2m"), now.getDouble("apparent_temperature"), Sky.of(now.getInt("weather_code")),
            now.getInt("is_day") == 1, now.getDouble("wind_speed_10m"), now.getInt("relative_humidity_2m"), hours, dayList,
        )
    }

    private fun metNorwayForecast(place: Place, days: Int): Forecast {
        val url = "https://api.met.no/weatherapi/locationforecast/2.0/compact?lat=%.2f&lon=%.2f".format(
            Locale.ROOT, place.latitude, place.longitude,
        )
        val json = get(url, USER_AGENT)
        val series = json.getJSONObject("properties").getJSONArray("timeseries")
        if (series.length() == 0) error("MET Norway returned empty timeseries")
        val zone = ZoneId.systemDefault()
        val parsed = ArrayList<Triple<LocalDateTime, JSONObject, JSONObject>>(minOf(series.length(), 72))
        for (i in 0 until minOf(series.length(), 72)) {
            val item = series.getJSONObject(i)
            val ldt = Instant.parse(item.getString("time")).atZone(zone).toLocalDateTime()
            val data = item.getJSONObject("data")
            val det = data.getJSONObject("instant").getJSONObject("details")
            parsed += Triple(ldt, det, data)
        }
        fun symbolOf(data: JSONObject): String =
            data.optJSONObject("next_1_hours")?.optJSONObject("summary")?.optString("symbol_code").orEmpty()
                .ifBlank { data.optJSONObject("next_6_hours")?.optJSONObject("summary")?.optString("symbol_code").orEmpty() }
        fun skyOf(sym: String): Sky {
            val s = sym.lowercase(Locale.US)
            return when {
                "thunder" in s -> Sky.THUNDERSTORM
                "snow" in s || "sleet" in s -> Sky.SNOW
                "drizzle" in s || "lightrain" in s -> Sky.DRIZZLE
                "rain" in s -> Sky.RAIN
                "fog" in s -> Sky.FOG
                "clearsky" in s -> Sky.CLEAR
                "fair" in s || "partlycloudy" in s -> Sky.PARTLY_CLOUDY
                else -> Sky.CLOUDY
            }
        }
        val (nowAt, nowDet, nowData) = parsed.first()
        val nowTemp = nowDet.optDouble("air_temperature").takeIf { !it.isNaN() } ?: error("MET Norway missing temperature")
        val nowSym = symbolOf(nowData)
        val nowWindKmh = (nowDet.optDouble("wind_speed").takeIf { !it.isNaN() } ?: 0.0) * 3.6
        val nowHumidity = nowDet.optDouble("relative_humidity").takeIf { !it.isNaN() }?.toInt() ?: 0
        val hours = parsed.drop(1).take(HOURS).map { (ldt, det, data) ->
            val sym = symbolOf(data)
            val t = det.optDouble("air_temperature").takeIf { !it.isNaN() } ?: nowTemp
            Hour(ldt, t, skyOf(sym), !sym.lowercase(Locale.US).endsWith("_night"))
        }
        val dayList = parsed.groupBy { it.first.toLocalDate() }
            .entries.sortedBy { it.key }.take(days.coerceAtLeast(1))
            .map { (date, entries) ->
                val temps = entries.mapNotNull { it.second.optDouble("air_temperature").takeIf { v -> !v.isNaN() } }
                val high = temps.maxOrNull() ?: nowTemp
                val low = temps.minOrNull() ?: nowTemp
                val midSym = symbolOf(entries[entries.size / 2].third)
                val rain = entries.mapNotNull { e ->
                    e.third.optJSONObject("next_6_hours")?.optJSONObject("details")
                        ?.optDouble("probability_of_precipitation")?.takeIf { !it.isNaN() }?.toInt()
                }.maxOrNull()
                Day(date, high, low, skyOf(midSym), rain)
            }
        return Forecast(
            place.name, nowTemp, nowTemp, skyOf(nowSym),
            !nowSym.lowercase(Locale.US).endsWith("_night"), nowWindKmh, nowHumidity, hours, dayList,
        )
    }

    private fun JSONArray.intOrNull(i: Int): Int? = if (isNull(i)) null else optInt(i)
    private fun get(url: String, userAgent: String? = null): JSONObject = JSONObject(getRaw(url, userAgent))

    private fun getRaw(url: String, userAgent: String? = null): String {
        val http = URL(url).openConnection() as HttpURLConnection
        try {
            http.connectTimeout = CONNECT_TIMEOUT_MS
            http.readTimeout = TIMEOUT_MS
            if (!userAgent.isNullOrBlank()) http.setRequestProperty("User-Agent", userAgent)
            val code = http.responseCode
            val body = (if (code in 200..299) http.inputStream else http.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            // Open-Meteo says what went wrong as {"error": true, "reason": "..."}.
            if (code !in 200..299) error(runCatching { JSONObject(body).optString("reason") }.getOrNull()?.ifBlank { null } ?: "HTTP $code")
            return body
        } finally {
            http.disconnect()
        }
    }

    const val HOURS = 5
    private const val CONNECT_TIMEOUT_MS = 2_500
    private const val TIMEOUT_MS = 3_500
    private const val USER_AGENT = "Visor/1.0 (+https://github.com/plan5769/visor)"
}

/** The sky as the Display draws it, from a WMO weather code. [words] is for the model, [label] for the wearer. */
internal enum class Sky(val words: String, @StringRes val label: Int, private val dayIcon: LayoutIconName, private val nightIcon: LayoutIconName) {
    CLEAR("clear", R.string.sky_clear, LayoutIconName.WEATHER_SUNNY, LayoutIconName.WEATHER_NIGHT_CLEAR),
    PARTLY_CLOUDY("partly cloudy", R.string.sky_partly_cloudy, LayoutIconName.WEATHER_PARTLY_CLOUDY, LayoutIconName.WEATHER_NIGHT_PARTLY_CLOUDY),
    CLOUDY("cloudy", R.string.sky_cloudy, LayoutIconName.WEATHER_CLOUDY, LayoutIconName.WEATHER_NIGHT_CLOUDY),
    FOG("fog", R.string.sky_fog, LayoutIconName.WEATHER_FOGGY, LayoutIconName.WEATHER_NIGHT_FOGGY),
    DRIZZLE("drizzle", R.string.sky_drizzle, LayoutIconName.WEATHER_RAINY, LayoutIconName.WEATHER_NIGHT_RAINY),
    RAIN("rain", R.string.sky_rain, LayoutIconName.WEATHER_RAINY, LayoutIconName.WEATHER_NIGHT_RAINY),
    SNOW("snow", R.string.sky_snow, LayoutIconName.WEATHER_SNOW, LayoutIconName.WEATHER_NIGHT_SNOW),
    THUNDERSTORM("thunderstorms", R.string.sky_thunderstorm, LayoutIconName.WEATHER_THUNDERSTORM, LayoutIconName.WEATHER_NIGHT_THUNDERSTORM);

    fun icon(day: Boolean): LayoutIconName = if (day) dayIcon else nightIcon

    companion object {
        // The WMO codes Open-Meteo uses: open-meteo.com/en/docs, "WMO Weather interpretation codes".
        fun of(code: Int): Sky = when (code) {
            0, 1 -> CLEAR
            2 -> PARTLY_CLOUDY
            45, 48 -> FOG
            in 51..57 -> DRIZZLE
            in 61..67, in 80..82 -> RAIN
            in 71..77, 85, 86 -> SNOW
            in 95..99 -> THUNDERSTORM
            else -> CLOUDY
        }
    }
}
