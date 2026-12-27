package com.tanghuang.silentledger.weather

import kotlinx.serialization.Serializable

enum class WeatherCondition(val labelZh: String) {
    SUNNY("晴朗"),
    CLOUDY("多云"),
    RAIN("细雨"),
    SNOW("微雪"),
    CLEAR_NIGHT("晴夜"),
}

enum class WeatherLocationMode(val labelZh: String) {
    DEVICE_LOCATION("自动定位当前城市"),
    MANUAL_CITY("手动指定城市"),
}

enum class VisualThemeMode(val labelZh: String, val subtitleZh: String) {
    FOLLOW_SYSTEM_DARK("跟随手机深色模式（浅 A / 深 C）", "浅色模式晴窗毛玻璃 · 深色模式暗调微光"),
    AUTO_DAY_NIGHT("按昼夜自动切换（白 A / 夜 C）", "白天晴窗毛玻璃 · 夜晚暗调微光"),
    FORCE_DAY_GLASS("始终 · 晴窗毛玻璃 (A)", "全屏通透天气画布 + 磨砂卡片"),
    FORCE_NIGHT_NOCTURNE("始终 · 暗调微光 (C)", "OLED 深邃暗底 + 顶部微光天景"),
}

@Serializable
data class CityOption(
    val name: String,
    val latitude: Double,
    val longitude: Double,
)

@Serializable
data class WeatherSnapshot(
    val cityName: String,
    val condition: WeatherCondition,
    val temperatureC: Int,
    val isDaylight: Boolean,
    val fetchedAtEpochMs: Long,
    val isLiveFromNetwork: Boolean = false,
    val fromDeviceLocation: Boolean = false,
)

object BuiltinCities {
    val presets: List<CityOption> = listOf(
        CityOption("上海", 31.2304, 121.4737),
        CityOption("南通", 31.9802, 120.8943),
        CityOption("北京", 39.9042, 116.4074),
        CityOption("深圳", 22.5431, 114.0579),
        CityOption("广州", 23.1291, 113.2644),
        CityOption("杭州", 30.2741, 120.1551),
        CityOption("南京", 32.0603, 118.7969),
        CityOption("成都", 30.5728, 104.0668),
        CityOption("武汉", 30.5928, 114.3055),
        CityOption("苏州", 31.2989, 120.5853),
        CityOption("重庆", 29.5630, 106.5516),
        CityOption("西安", 34.3416, 108.9398),
        CityOption("天津", 39.3434, 117.3616),
        CityOption("长沙", 28.2282, 112.9388),
        CityOption("厦门", 24.4798, 118.0894),
        CityOption("青岛", 36.0671, 120.3826),
        CityOption("香港", 22.3193, 114.1694),
        CityOption("东京", 35.6762, 139.6503),
    )

    val defaultCity: CityOption = presets.first()
}
