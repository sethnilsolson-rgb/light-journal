package com.setholson.journal.data

import com.setholson.journal.model.CitySearchResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.roundToInt

@Serializable
private data class GeoResponseDto(
    val results: List<GeoItemDto> = emptyList(),
)

@Serializable
private data class GeoItemDto(
    val name: String,
    val latitude: Double,
    val longitude: Double,
    val admin1: String? = null,
    val country: String? = null,
)

@Serializable
private data class ForecastResponseDto(
    val current: CurrentWeatherDto? = null,
)

@Serializable
private data class CurrentWeatherDto(
    @SerialName("temperature_2m") val temperature2m: Double,
    @SerialName("weather_code") val weatherCode: Int,
)

/**
 * Lightweight, zero-extra-dependency geocoding & current-weather snapshot fetcher
 * using Light Phone's Open-Meteo proxy (with public Open-Meteo fallback).
 */
object WeatherContextService {
    private val json = Json { ignoreUnknownKeys = true }
    private const val LIGHT_WEATHER_BASE = "https://production.lightphonecloud.com/tools/weather"
    private const val OPEN_METEO_GEO = "https://geocoding-api.open-meteo.com/v1/search"
    private const val OPEN_METEO_FORECAST = "https://api.open-meteo.com/v1/forecast"

    suspend fun searchCities(query: String): List<CitySearchResult> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.length < 2) return@withContext emptyList()
        val encoded = URLEncoder.encode(trimmed, "UTF-8")

        val body = httpGet("$LIGHT_WEATHER_BASE/geolocation?name=$encoded&count=10")
            ?: httpGet("$OPEN_METEO_GEO?name=$encoded&count=10&language=en&format=json")
            ?: return@withContext emptyList()

        val parsed = runCatching { json.decodeFromString<GeoResponseDto>(body) }.getOrNull()
            ?: return@withContext emptyList()

        parsed.results.map { item ->
            val region = listOfNotNull(item.admin1, item.country)
                .filter { it.isNotBlank() }
                .joinToString(", ")
            val label = if (region.isBlank()) item.name else "${item.name}, $region"
            CitySearchResult(
                displayName = label,
                latitude = item.latitude,
                longitude = item.longitude,
            )
        }
    }

    suspend fun fetchCurrentWeatherSummary(
        latitude: Double,
        longitude: Double,
        useCelsius: Boolean,
    ): String? = withContext(Dispatchers.IO) {
        val query = String.format(
            Locale.US,
            "?latitude=%.4f&longitude=%.4f&current=temperature_2m,weather_code&timezone=auto",
            latitude,
            longitude,
        )
        val body = httpGet("$LIGHT_WEATHER_BASE/forecast$query")
            ?: httpGet("$OPEN_METEO_FORECAST$query")
            ?: return@withContext null

        val parsed = runCatching { json.decodeFromString<ForecastResponseDto>(body) }.getOrNull()
            ?: return@withContext null
        val cur = parsed.current ?: return@withContext null

        val tempDisplay = if (useCelsius) {
            "${cur.temperature2m.roundToInt()}°C"
        } else {
            val f = (cur.temperature2m * 9.0 / 5.0) + 32.0
            "${f.roundToInt()}°F"
        }
        val cond = describeWmoCode(cur.weatherCode)
        "$tempDisplay $cond"
    }

    fun describeWmoCode(code: Int): String = when (code) {
        0 -> "Clear"
        1 -> "Mostly Clear"
        2 -> "Partly Cloudy"
        3 -> "Overcast"
        45, 48 -> "Foggy"
        51, 53, 55 -> "Drizzle"
        56, 57 -> "Freezing Drizzle"
        61 -> "Light Rain"
        63 -> "Rain"
        65 -> "Heavy Rain"
        66, 67 -> "Freezing Rain"
        71 -> "Light Snow"
        73 -> "Snow"
        75 -> "Heavy Snow"
        77 -> "Snow Grains"
        80, 81, 82 -> "Rain Showers"
        85, 86 -> "Snow Showers"
        95 -> "Thunderstorm"
        96, 99 -> "Storm & Hail"
        else -> "Fair"
    }

    private fun httpGet(urlString: String): String? {
        return runCatching {
            val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 6000
                setRequestProperty("User-Agent", "LightJournal/1.0")
                setRequestProperty("Accept", "application/json")
            }
            try {
                if (conn.responseCode in 200..299) {
                    conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                } else {
                    null
                }
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }
}
