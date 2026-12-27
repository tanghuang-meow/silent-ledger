package com.tanghuang.silentledger.weather

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Calendar
import kotlin.math.roundToInt

/**
 * Privacy-first, zero-GPS local weather repository backed by Open-Meteo (no API key, no tracking).
 * Caches weather for 60 minutes locally and falls back cleanly to local clock day/night when offline.
 */
class WeatherRepository(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    fun loadSelectedCity(): CityOption {
        val raw = prefs.getString(KEY_CITY, null) ?: return BuiltinCities.defaultCity
        return runCatching { json.decodeFromString<CityOption>(raw) }.getOrDefault(BuiltinCities.defaultCity)
    }

    fun saveSelectedCity(city: CityOption) {
        prefs.edit().putString(KEY_CITY, json.encodeToString(city)).apply()
    }

    fun loadThemeMode(): VisualThemeMode {
        val name = prefs.getString(KEY_THEME_MODE, null) ?: return VisualThemeMode.AUTO_DAY_NIGHT
        return runCatching { VisualThemeMode.valueOf(name) }.getOrDefault(VisualThemeMode.AUTO_DAY_NIGHT)
    }

    fun saveThemeMode(mode: VisualThemeMode) {
        prefs.edit().putString(KEY_THEME_MODE, mode.name).apply()
    }

    fun loadCachedSnapshot(): WeatherSnapshot {
        val raw = prefs.getString(KEY_WEATHER_CACHE, null)
        if (raw != null) {
            val cached = runCatching { json.decodeFromString<WeatherSnapshot>(raw) }.getOrNull()
            if (cached != null) {
                return cached.copy(isDaylight = isLocalDaytimeNow())
            }
        }
        val city = loadSelectedCity()
        val isDay = isLocalDaytimeNow()
        return WeatherSnapshot(
            cityName = city.name,
            condition = if (isDay) WeatherCondition.CLOUDY else WeatherCondition.CLEAR_NIGHT,
            temperatureC = if (isDay) 18 else 11,
            isDaylight = isDay,
            fetchedAtEpochMs = 0L,
            isLiveFromNetwork = false,
        )
    }

    suspend fun refreshWeather(city: CityOption = loadSelectedCity(), force: Boolean = false): WeatherSnapshot {
        val cached = loadCachedSnapshot()
        val now = System.currentTimeMillis()
        if (!force && cached.isLiveFromNetwork && cached.cityName == city.name && now - cached.fetchedAtEpochMs < CACHE_TTL_MS) {
            return cached
        }

        return withContext(Dispatchers.IO) {
            val url = "https://api.open-meteo.com/v1/forecast" +
                "?latitude=${city.latitude}&longitude=${city.longitude}" +
                "&current=temperature_2m,weather_code,is_day" +
                "&timezone=auto"
            val result = runCatching {
                val payload = httpGet(url)
                val parsed = json.decodeFromString<OpenMeteoForecastResponse>(payload)
                val current = parsed.current
                val isDay = current.isDay == 1
                val condition = mapWmoCodeToCondition(current.weatherCode, isDay)
                WeatherSnapshot(
                    cityName = city.name,
                    condition = condition,
                    temperatureC = current.temperature2m.roundToInt(),
                    isDaylight = isDay,
                    fetchedAtEpochMs = System.currentTimeMillis(),
                    isLiveFromNetwork = true,
                )
            }.getOrNull()

            if (result != null) {
                prefs.edit().putString(KEY_WEATHER_CACHE, json.encodeToString(result)).apply()
                result
            } else {
                cached.copy(cityName = city.name, isDaylight = isLocalDaytimeNow())
            }
        }
    }

    suspend fun searchCity(query: String): List<CityOption> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return BuiltinCities.presets
        val localHits = BuiltinCities.presets.filter { it.name.contains(trimmed, ignoreCase = true) }
        val remoteHits = withContext(Dispatchers.IO) {
            runCatching {
                val encoded = URLEncoder.encode(trimmed, "UTF-8")
                val url = "https://geocoding-api.open-meteo.com/v1/search?name=$encoded&count=6&language=zh&format=json"
                val payload = httpGet(url)
                val response = json.decodeFromString<OpenMeteoGeoResponse>(payload)
                response.results.orEmpty().map {
                    val label = if (!it.admin1.isNullOrBlank() && it.admin1 != it.name) {
                        "${it.name} · ${it.admin1}"
                    } else {
                        it.name
                    }
                    CityOption(label, it.latitude, it.longitude)
                }
            }.getOrDefault(emptyList())
        }
        return (localHits + remoteHits).distinctBy { it.name }.take(8)
    }

    private fun httpGet(urlString: String): String {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 5000
            readTimeout = 5000
            setRequestProperty("Accept", "application/json")
        }
        try {
            check(conn.responseCode in 200..299) { "HTTP ${conn.responseCode}" }
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val PREFS_NAME = "silent_ledger_weather_prefs"
        private const val KEY_CITY = "selected_city_json"
        private const val KEY_WEATHER_CACHE = "weather_snapshot_json"
        private const val KEY_THEME_MODE = "visual_theme_mode"
        private const val CACHE_TTL_MS = 60L * 60L * 1000L

        fun isLocalDaytimeNow(): Boolean {
            val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            return hour in 6..18
        }

        fun mapWmoCodeToCondition(wmoCode: Int, isDay: Boolean): WeatherCondition = when (wmoCode) {
            0, 1 -> if (isDay) WeatherCondition.SUNNY else WeatherCondition.CLEAR_NIGHT
            2, 3, 45, 48 -> WeatherCondition.CLOUDY
            71, 73, 75, 77, 85, 86 -> WeatherCondition.SNOW
            51, 53, 55, 56, 57, 61, 63, 65, 66, 67, 80, 81, 82, 95, 96, 99 -> WeatherCondition.RAIN
            else -> if (isDay) WeatherCondition.CLOUDY else WeatherCondition.CLEAR_NIGHT
        }
    }
}

@Serializable
private data class OpenMeteoForecastResponse(
    val current: OpenMeteoCurrent,
)

@Serializable
private data class OpenMeteoCurrent(
    @SerialName("temperature_2m") val temperature2m: Double,
    @SerialName("weather_code") val weatherCode: Int,
    @SerialName("is_day") val isDay: Int,
)

@Serializable
private data class OpenMeteoGeoResponse(
    val results: List<OpenMeteoGeoItem>? = null,
)

@Serializable
private data class OpenMeteoGeoItem(
    val name: String,
    val admin1: String? = null,
    val latitude: Double,
    val longitude: Double,
)
