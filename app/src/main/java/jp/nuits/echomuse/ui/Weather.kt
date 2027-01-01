package jp.nuits.echomuse.ui

import android.content.Context
import android.net.wifi.WifiManager
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Home weather via Open-Meteo. The place (city name or lat/lon) and the
 * optional home SSID list are stored only in local SharedPreferences —
 * never in code, commits, or release notes. When home SSIDs are set, the
 * forecast is shown only while connected to one of them (a home hint;
 * scan visibility is not used, so no extra permission burden beyond the
 * already-declared location permission, and an unknown SSID simply
 * leaves the placeholder). With no SSIDs set, the configured place is
 * always used.
 */
internal object Weather {
    data class Now(
        val icon: String,
        val tempC: Double,
        val code: Int,
        val isDay: Boolean,
        val place: String,
        val todayMaxC: Double?,
        val todayMinC: Double?,
        // Wind + sun times for the animated sky background; null when
        // the forecast predates these fields or omits them.
        val windKmh: Double? = null,
        val windDirDeg: Double? = null,
        val sunriseMs: Long? = null,
        val sunsetMs: Long? = null,
        val apparentC: Double? = null,
        val humidityPercent: Int? = null,
        val precipProbToday: Int? = null,
        val tomorrowCode: Int? = null,
        val tomorrowMaxC: Double? = null,
        val tomorrowMinC: Double? = null,
        val precipProbTomorrow: Int? = null,
        val hourly: List<Hour> = emptyList(),
    )

    data class Hour(val hour: Int, val tempC: Double, val code: Int, val precipProb: Int?)

    private const val CACHE_MS = 30 * 60 * 1000L

    fun prefs(context: Context) = context.getSharedPreferences("ui", Context.MODE_PRIVATE)

    fun isConfigured(context: Context): Boolean {
        val p = prefs(context)
        return !p.getString("weather_city", "").isNullOrBlank() ||
            (!p.getString("weather_lat", "").isNullOrBlank() &&
                !p.getString("weather_lon", "").isNullOrBlank())
    }

    /** True when no home SSIDs are set, or the connected SSID matches one. */
    fun atHome(context: Context): Boolean {
        val ssids = prefs(context).getString("weather_home_ssids", "")
            ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        if (ssids.isEmpty()) return true
        val wifi = context.applicationContext
            .getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return false
        @Suppress("DEPRECATION")
        val connected = wifi.connectionInfo?.ssid?.trim('"') ?: return false
        return connected in ssids
    }

    fun iconFor(code: Int, isDay: Boolean): String = when (code) {
        0 -> if (isDay) "☀" else "☾"
        1, 2 -> if (isDay) "🌤" else "☁"
        3 -> "☁"
        45, 48 -> "🌫"
        51, 53, 55, 56, 57 -> "🌦"
        61, 63, 65, 66, 67, 80, 81, 82 -> "🌧"
        71, 73, 75, 77, 85, 86 -> "❄"
        95, 96, 99 -> "⛈"
        else -> "☁"
    }

    /** Blocking; call on IO. Returns cached value when fresh or on error. */
    fun fetch(context: Context, language: String): Now? {
        val p = prefs(context)
        val cachedAt = p.getLong("weather_cache_at", 0L)
        val cached = p.getString("weather_cache2", null)?.let { parse(it) }
        if (cached != null && System.currentTimeMillis() - cachedAt < CACHE_MS) return cached
        return try {
            val latLon = resolvePlace(context, language) ?: return cached
            val url = "https://api.open-meteo.com/v1/forecast" +
                "?latitude=${latLon.first}&longitude=${latLon.second}" +
                "&current=temperature_2m,apparent_temperature,relative_humidity_2m,weather_code,is_day,wind_speed_10m,wind_direction_10m" +
                "&hourly=temperature_2m,weather_code,precipitation_probability" +
                "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max,sunrise,sunset" +
                "&timezone=auto&forecast_days=2"
            val json = get(url)
            val now = parseForecast(json, latLon.third) ?: return cached
            p.edit()
                .putString("weather_cache2", serialize(now))
                .putLong("weather_cache_at", System.currentTimeMillis())
                .apply()
            now
        } catch (e: Exception) {
            cached
        }
    }

    private fun resolvePlace(context: Context, language: String): Triple<Double, Double, String>? {
        val p = prefs(context)
        val lat = p.getString("weather_lat", "")?.toDoubleOrNull()
        val lon = p.getString("weather_lon", "")?.toDoubleOrNull()
        val city = p.getString("weather_city", "")?.trim().orEmpty()
        if (lat != null && lon != null) return Triple(lat, lon, city)
        if (city.isEmpty()) return null
        val q = URLEncoder.encode(city, "UTF-8")
        val json = JSONObject(get(
            "https://geocoding-api.open-meteo.com/v1/search?name=$q&count=1&language=$language&format=json"))
        val first = json.optJSONArray("results")?.optJSONObject(0) ?: return null
        return Triple(first.getDouble("latitude"), first.getDouble("longitude"),
            first.optString("name", city))
    }

    private fun get(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 8000
        conn.readTimeout = 8000
        conn.setRequestProperty("User-Agent", "echo-muse-spot")
        return conn.inputStream.bufferedReader().use { it.readText() }
    }

    private fun parseForecast(json: String, place: String): Now? {
        val root = JSONObject(json)
        val current = root.optJSONObject("current") ?: return null
        val code = current.optInt("weather_code", -1)
        val isDay = current.optInt("is_day", 1) == 1
        val daily = root.optJSONObject("daily")
        return Now(
            icon = iconFor(code, isDay),
            tempC = current.optDouble("temperature_2m", Double.NaN),
            code = code,
            isDay = isDay,
            place = place,
            todayMaxC = daily?.optJSONArray("temperature_2m_max")?.optDouble(0),
            todayMinC = daily?.optJSONArray("temperature_2m_min")?.optDouble(0),
            windKmh = current.optDouble("wind_speed_10m", Double.NaN).takeIf { !it.isNaN() },
            windDirDeg = current.optDouble("wind_direction_10m", Double.NaN).takeIf { !it.isNaN() },
            sunriseMs = sunTimeMs(daily?.optJSONArray("sunrise")?.optString(0),
                root.optLong("utc_offset_seconds", 0L)),
            sunsetMs = sunTimeMs(daily?.optJSONArray("sunset")?.optString(0),
                root.optLong("utc_offset_seconds", 0L)),
            apparentC = current.optDouble("apparent_temperature", Double.NaN)
                .takeIf { !it.isNaN() },
            humidityPercent = current.optInt("relative_humidity_2m", -1)
                .takeIf { it in 0..100 },
            precipProbToday = daily?.optJSONArray("precipitation_probability_max")
                ?.optInt(0, -1)?.takeIf { it in 0..100 },
            tomorrowCode = daily?.optJSONArray("weather_code")
                ?.optInt(1, -1)?.takeIf { it >= 0 },
            tomorrowMaxC = daily?.optJSONArray("temperature_2m_max")?.optDouble(1)
                ?.takeIf { !it.isNaN() },
            tomorrowMinC = daily?.optJSONArray("temperature_2m_min")?.optDouble(1)
                ?.takeIf { !it.isNaN() },
            precipProbTomorrow = daily?.optJSONArray("precipitation_probability_max")
                ?.optInt(1, -1)?.takeIf { it in 0..100 },
            hourly = parseHourly(root, current.optString("time", "")),
        )
    }

    /** Next hours at 3-hour steps, starting after the current hour. */
    private fun parseHourly(root: JSONObject, currentTime: String): List<Hour> {
        val hourly = root.optJSONObject("hourly") ?: return emptyList()
        val times = hourly.optJSONArray("time") ?: return emptyList()
        val temps = hourly.optJSONArray("temperature_2m")
        val codes = hourly.optJSONArray("weather_code")
        val probs = hourly.optJSONArray("precipitation_probability")
        var start = 0
        while (start < times.length() && times.optString(start) <= currentTime) start++
        return (0 until 4).mapNotNull { step ->
            val i = start + step * 3
            if (i >= times.length()) null else Hour(
                hour = times.optString(i).substringAfter('T').take(2).toIntOrNull() ?: return@mapNotNull null,
                tempC = temps?.optDouble(i, Double.NaN) ?: Double.NaN,
                code = codes?.optInt(i, -1) ?: -1,
                precipProb = probs?.optInt(i, -1)?.takeIf { it in 0..100 },
            )
        }.filter { !it.tempC.isNaN() }
    }

    /** Open-Meteo local ISO time ("2027-01-01T06:51") + UTC offset → epoch ms. */
    private fun sunTimeMs(iso: String?, utcOffsetSec: Long): Long? {
        if (iso.isNullOrBlank()) return null
        return try {
            val fmt = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm", java.util.Locale.US)
            fmt.timeZone = java.util.TimeZone.getTimeZone("UTC")
            fmt.parse(iso)!!.time - utcOffsetSec * 1000L
        } catch (e: Exception) { null }
    }

    private fun serialize(n: Now): String = JSONObject().apply {
        put("icon", n.icon); put("tempC", n.tempC); put("code", n.code)
        put("isDay", n.isDay); put("place", n.place)
        n.todayMaxC?.let { put("max", it) }; n.todayMinC?.let { put("min", it) }
        n.windKmh?.let { put("wind", it) }; n.windDirDeg?.let { put("windDir", it) }
        n.sunriseMs?.let { put("sunrise", it) }; n.sunsetMs?.let { put("sunset", it) }
        n.apparentC?.let { put("apparent", it) }
        n.humidityPercent?.let { put("humidity", it) }
        n.precipProbToday?.let { put("precipToday", it) }
        n.tomorrowCode?.let { put("tomorrowCode", it) }
        n.tomorrowMaxC?.let { put("tomorrowMax", it) }
        n.tomorrowMinC?.let { put("tomorrowMin", it) }
        n.precipProbTomorrow?.let { put("precipTomorrow", it) }
        put("hourly", JSONArray().apply {
            n.hourly.forEach { h -> put(JSONObject().apply {
                put("hour", h.hour); put("temp", h.tempC); put("code", h.code)
                h.precipProb?.let { put("precip", it) }
            }) }
        })
    }.toString()

    private fun parse(s: String): Now? = try {
        val o = JSONObject(s)
        Now(o.getString("icon"), o.getDouble("tempC"), o.getInt("code"),
            o.getBoolean("isDay"), o.getString("place"),
            if (o.has("max")) o.getDouble("max") else null,
            if (o.has("min")) o.getDouble("min") else null,
            if (o.has("wind")) o.getDouble("wind") else null,
            if (o.has("windDir")) o.getDouble("windDir") else null,
            if (o.has("sunrise")) o.getLong("sunrise") else null,
            if (o.has("sunset")) o.getLong("sunset") else null,
            if (o.has("apparent")) o.getDouble("apparent") else null,
            if (o.has("humidity")) o.getInt("humidity") else null,
            if (o.has("precipToday")) o.getInt("precipToday") else null,
            if (o.has("tomorrowCode")) o.getInt("tomorrowCode") else null,
            if (o.has("tomorrowMax")) o.getDouble("tomorrowMax") else null,
            if (o.has("tomorrowMin")) o.getDouble("tomorrowMin") else null,
            if (o.has("precipTomorrow")) o.getInt("precipTomorrow") else null,
            hourly = o.optJSONArray("hourly")?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    arr.optJSONObject(i)?.let { h -> Hour(
                        h.getInt("hour"), h.getDouble("temp"), h.optInt("code", -1),
                        if (h.has("precip")) h.getInt("precip") else null,
                    ) }
                }
            } ?: emptyList())
    } catch (e: Exception) { null }

    fun clearCache(context: Context) {
        prefs(context).edit().remove("weather_cache").remove("weather_cache2")
            .remove("weather_cache_at").apply()
    }
}
