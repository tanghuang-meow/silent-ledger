package com.tanghuang.silentledger.weather

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Calendar
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * Local weather repository supporting:
 * 1. Device coarse location (ACCESS_COARSE_LOCATION — city-level coords rounded to 2 decimals ~1.1km)
 * 2. Manual city fallback when location permission is absent or user prefers manual city
 * 3. Master switch to disable all network weather requests.
 * Caches weather for 60 minutes locally; ledger data never leaves the device.
 */
class WeatherRepository(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    fun loadNetworkWeatherEnabled(): Boolean =
        prefs.getBoolean(KEY_NETWORK_WEATHER_ENABLED, true)

    fun saveNetworkWeatherEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_NETWORK_WEATHER_ENABLED, enabled).apply()
    }

    fun loadLocationMode(): WeatherLocationMode {
        val name = prefs.getString(KEY_LOCATION_MODE, null) ?: return WeatherLocationMode.DEVICE_LOCATION
        return runCatching { WeatherLocationMode.valueOf(name) }.getOrDefault(WeatherLocationMode.DEVICE_LOCATION)
    }

    fun saveLocationMode(mode: WeatherLocationMode) {
        prefs.edit().putString(KEY_LOCATION_MODE, mode.name).apply()
    }

    fun loadSelectedCity(): CityOption {
        val raw = prefs.getString(KEY_CITY, null) ?: return BuiltinCities.defaultCity
        return runCatching { json.decodeFromString<CityOption>(raw) }.getOrDefault(BuiltinCities.defaultCity)
    }

    fun saveSelectedCity(city: CityOption) {
        prefs.edit().putString(KEY_CITY, json.encodeToString(city)).apply()
    }

    fun loadThemeMode(): VisualThemeMode {
        val name = prefs.getString(KEY_THEME_MODE, null) ?: return VisualThemeMode.FOLLOW_SYSTEM_DARK
        return runCatching { VisualThemeMode.valueOf(name) }.getOrDefault(VisualThemeMode.FOLLOW_SYSTEM_DARK)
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
            fromDeviceLocation = false,
        )
    }

    suspend fun refreshWeather(
        locationMode: WeatherLocationMode = loadLocationMode(),
        manualCity: CityOption = loadSelectedCity(),
        networkEnabled: Boolean = loadNetworkWeatherEnabled(),
        force: Boolean = false,
    ): WeatherSnapshot {
        val cached = loadCachedSnapshot()
        val isDayNow = isLocalDaytimeNow()
        if (!networkEnabled) {
            return WeatherSnapshot(
                cityName = if (locationMode == WeatherLocationMode.MANUAL_CITY) manualCity.name else "本地天气",
                condition = if (isDayNow) WeatherCondition.CLOUDY else WeatherCondition.CLEAR_NIGHT,
                temperatureC = cached.temperatureC,
                isDaylight = isDayNow,
                fetchedAtEpochMs = 0L,
                isLiveFromNetwork = false,
                fromDeviceLocation = false,
            )
        }

        val now = System.currentTimeMillis()
        val useDeviceLoc = locationMode == WeatherLocationMode.DEVICE_LOCATION && hasLocationPermission()

        if (!force && cached.isLiveFromNetwork &&
            cached.fromDeviceLocation == useDeviceLoc &&
            (useDeviceLoc || cached.cityName == manualCity.name) &&
            now - cached.fetchedAtEpochMs < CACHE_TTL_MS
        ) {
            return cached
        }

        return withContext(Dispatchers.IO) {
            val resolved: Pair<CityOption, Boolean> = if (useDeviceLoc) {
                val loc = acquireCoarseLocation()
                if (loc != null) {
                    // Round coordinates to 2 decimal places (~1.1 km city-level precision) before leaving device
                    val roundedLat = (loc.latitude * 100.0).roundToInt() / 100.0
                    val roundedLon = (loc.longitude * 100.0).roundToInt() / 100.0
                    val name = reverseGeocodeCityName(roundedLat, roundedLon)
                    CityOption(name, roundedLat, roundedLon) to true
                } else {
                    manualCity to false
                }
            } else {
                manualCity to false
            }

            val (targetCity, fromLoc) = resolved
            val roundedLat = (targetCity.latitude * 100.0).roundToInt() / 100.0
            val roundedLon = (targetCity.longitude * 100.0).roundToInt() / 100.0
            val url = "https://api.open-meteo.com/v1/forecast" +
                "?latitude=$roundedLat&longitude=$roundedLon" +
                "&current=temperature_2m,weather_code,is_day" +
                "&timezone=auto"
            val result = runCatching {
                val payload = httpGet(url)
                val parsed = json.decodeFromString<OpenMeteoForecastResponse>(payload)
                val current = parsed.current
                val isDay = current.isDay == 1
                val condition = mapWmoCodeToCondition(current.weatherCode, isDay)
                WeatherSnapshot(
                    cityName = targetCity.name,
                    condition = condition,
                    temperatureC = current.temperature2m.roundToInt(),
                    isDaylight = isDay,
                    fetchedAtEpochMs = System.currentTimeMillis(),
                    isLiveFromNetwork = true,
                    fromDeviceLocation = fromLoc,
                )
            }.getOrNull()

            if (result != null) {
                prefs.edit().putString(KEY_WEATHER_CACHE, json.encodeToString(result)).apply()
                result
            } else {
                // Honest offline/stale fallback: never label old city weather as live for a new city
                val cityMatches = cached.cityName == targetCity.name
                cached.copy(
                    cityName = if (cityMatches) cached.cityName else targetCity.name,
                    condition = if (cityMatches) cached.condition else if (isDayNow) WeatherCondition.CLOUDY else WeatherCondition.CLEAR_NIGHT,
                    isDaylight = isDayNow,
                    isLiveFromNetwork = false,
                    fromDeviceLocation = fromLoc,
                )
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun acquireCoarseLocation(): Location? {
        if (!hasLocationPermission()) return null
        val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null

        val providers = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (runCatching { lm.isProviderEnabled(LocationManager.FUSED_PROVIDER) }.getOrDefault(false)) {
                    add(LocationManager.FUSED_PROVIDER)
                }
            }
            if (runCatching { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false)) {
                add(LocationManager.NETWORK_PROVIDER)
            }
            if (runCatching { lm.isProviderEnabled(LocationManager.PASSIVE_PROVIDER) }.getOrDefault(false)) {
                add(LocationManager.PASSIVE_PROVIDER)
            }
        }
        if (providers.isEmpty()) return null

        val bestLast = providers
            .mapNotNull { provider -> runCatching { lm.getLastKnownLocation(provider) }.getOrNull() }
            .maxByOrNull { it.time }

        if (bestLast != null && System.currentTimeMillis() - bestLast.time < 30L * 60L * 1000L) {
            return bestLast
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val activeProvider = providers.firstOrNull { it != LocationManager.PASSIVE_PROVIDER }
            if (activeProvider != null) {
                val fresh = withTimeoutOrNull(4_000L) {
                    suspendCancellableCoroutine<Location?> { cont ->
                        val signal = CancellationSignal()
                        cont.invokeOnCancellation { signal.cancel() }
                        runCatching {
                            lm.getCurrentLocation(
                                activeProvider,
                                signal,
                                appContext.mainExecutor,
                            ) { loc ->
                                if (cont.isActive) cont.resume(loc)
                            }
                        }.onFailure {
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                }
                if (fresh != null) return fresh
            }
        }
        return bestLast
    }

    @Suppress("DEPRECATION")
    private suspend fun reverseGeocodeCityName(lat: Double, lon: Double): String {
        if (!runCatching { Geocoder.isPresent() }.getOrDefault(false)) return "当前位置"
        val address: Address? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            withTimeoutOrNull(3_000L) {
                suspendCancellableCoroutine { cont ->
                    runCatching {
                        val geocoder = Geocoder(appContext, Locale.CHINA)
                        geocoder.getFromLocation(lat, lon, 1) { list ->
                            if (cont.isActive) cont.resume(list.firstOrNull())
                        }
                    }.onFailure {
                        if (cont.isActive) cont.resume(null)
                    }
                }
            }
        } else {
            withTimeoutOrNull(3_000L) {
                withContext(Dispatchers.IO) {
                    runCatching {
                        val geocoder = Geocoder(appContext, Locale.CHINA)
                        geocoder.getFromLocation(lat, lon, 1)?.firstOrNull()
                    }.getOrNull()
                }
            }
        }
        return formatAddressCity(address)
    }

    private fun formatAddressCity(addr: Address?): String {
        if (addr == null) return "当前位置"
        val city = addr.locality?.removeSuffix("市")
        val district = addr.subLocality
        val admin = addr.adminArea?.removeSuffix("省")?.removeSuffix("市")
        return when {
            !city.isNullOrBlank() && !district.isNullOrBlank() && district != city -> "$city·$district"
            !city.isNullOrBlank() -> city
            !admin.isNullOrBlank() -> admin
            else -> "当前位置"
        }
    }

    suspend fun searchCity(query: String): List<CityOption> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return BuiltinCities.presets
        val localHits = BuiltinCities.presets.filter { it.name.contains(trimmed, ignoreCase = true) }
        if (!loadNetworkWeatherEnabled()) return localHits.take(8)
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
        private const val KEY_THEME_MODE = "visual_theme_mode_v2"
        private const val KEY_LOCATION_MODE = "weather_location_mode"
        private const val KEY_NETWORK_WEATHER_ENABLED = "network_weather_enabled"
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
