package com.example.a2.care

import android.content.Context
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

// The UV forecast behind the skin-care plan on the PHONE (2026-12-16), the same one the desktop fetches (data/Weather.kt there). The town is the one the desktop passed on ([SkinState.town]); only its coordinates,
// rounded to about a kilometre, go to Open-Meteo, for the daily UV index and highest temperature. With no town nothing is sent and the plan uses the seasonal estimate. Weather data by Open-Meteo.com (CC BY 4.0).

/** A forecast older than this isn't trusted any more: the plan goes back to the seasonal estimate. */
private const val TRUST_MILLIS = 48 * 3_600_000L

/** How long a fetched forecast counts as fresh enough not to fetch again. */
private const val FRESH_MILLIS = 3 * 3_600_000L

/** The UV and the highest temperature by day (epoch days) for [town], as of [fetchedAtMillis]. */
@Serializable
data class UvDays(
    val town: String = "",
    val fetchedAtMillis: Long = 0,
    val uv: Map<Long, Double> = emptyMap(),
    val tempMax: Map<Long, Double> = emptyMap(),
) {
    /** The sun on each day: the forecast while it is recent enough, the seasonal estimate otherwise. */
    fun lookup(nowMillis: Long): UvLookup {
        if (uv.isEmpty() || nowMillis - fetchedAtMillis > TRUST_MILLIS) return SeasonalUv
        return UvLookup { date -> uv[date.toEpochDay()]?.let { forecastUv(it, tempMax[date.toEpochDay()]) } ?: seasonalUv(date) }
    }
}

@Serializable
private data class ForecastResponse(val daily: DailyValues? = null)

@Serializable
private data class DailyValues(
    val time: List<String> = emptyList(),
    @SerialName("uv_index_max") val uv: List<Double?> = emptyList(),
    @SerialName("temperature_2m_max") val tempMax: List<Double?> = emptyList(),
)

private val lenient = Json { ignoreUnknownKeys = true }

/** The address asked for a town written "latitude,longitude,name", or null if it isn't one. */
internal fun forecastUrl(town: String): String? {
    val parts = town.split(',', limit = 3)
    val latitude = parts.getOrNull(0)?.toDoubleOrNull()?.takeIf { it in -90.0..90.0 } ?: return null
    val longitude = parts.getOrNull(1)?.toDoubleOrNull()?.takeIf { it in -180.0..180.0 } ?: return null
    fun two(value: Double) = String.format(Locale.ROOT, "%.2f", value)
    return "https://api.open-meteo.com/v1/forecast?latitude=${two(latitude)}&longitude=${two(longitude)}" +
        "&daily=uv_index_max,temperature_2m_max&timezone=auto&past_days=14&forecast_days=16"
}

/** The answer as days, or null if it isn't one; days without a value are left out. */
internal fun parseForecast(body: String, town: String, nowMillis: Long): UvDays? = runCatching {
    val daily = lenient.decodeFromString<ForecastResponse>(body).daily ?: return null
    val days = daily.time.map { LocalDate.parse(it).toEpochDay() }
    val uv = days.zip(daily.uv).mapNotNull { (day, value) -> value?.let { day to it } }.toMap()
    if (uv.isEmpty()) return null
    UvDays(town, nowMillis, uv, days.zip(daily.tempMax).mapNotNull { (day, value) -> value?.let { day to it } }.toMap())
}.getOrNull()

private fun httpGet(url: String): String? = runCatching {
    val connection = URL(url).openConnection() as HttpURLConnection
    try {
        connection.connectTimeout = 8_000
        connection.readTimeout = 10_000
        connection.setRequestProperty("Accept", "application/json")
        connection.setRequestProperty("User-Agent", "ME-app") // the default one names the phone's model
        if (connection.responseCode == 200) connection.inputStream.bufferedReader().use { it.readText() } else null
    } finally {
        connection.disconnect()
    }
}.getOrNull()

/** The last forecast, kept on the phone. [get] asks the address and gives the answer, or null (the tests give their own). */
class UvForecastRepository(private val storage: PrefText, private val get: (String) -> String? = ::httpGet) {
    private val _days = MutableStateFlow(load())
    val days: StateFlow<UvDays> = _days.asStateFlow()

    private fun load(): UvDays = storage.read()?.let { runCatching { lenient.decodeFromString<UvDays>(it) }.getOrNull() } ?: UvDays()

    private fun save(value: UvDays) {
        _days.value = value
        storage.write(lenient.encodeToString(value))
    }

    /** The sun for the plan, as it is known now. */
    fun lookup(nowMillis: Long = System.currentTimeMillis()): UvLookup = _days.value.lookup(nowMillis)

    /** Fetches [town]'s forecast unless a fresh one is held. No town: what was held is forgotten and nothing is sent. A failed fetch keeps the last one. */
    suspend fun refresh(town: String, nowMillis: Long = System.currentTimeMillis()) {
        val held = _days.value
        if (town != held.town && held != UvDays()) save(UvDays()) // another town's sun is no use
        if (town == held.town && nowMillis - held.fetchedAtMillis < FRESH_MILLIS) return
        val url = forecastUrl(town) ?: return
        val body = withContext(Dispatchers.IO) { get(url) } ?: return
        parseForecast(body, town, nowMillis)?.let(::save)
    }

    companion object {
        @Volatile
        private var instance: UvForecastRepository? = null

        fun getInstance(context: Context): UvForecastRepository =
            instance ?: synchronized(this) {
                instance ?: UvForecastRepository(object : PrefText {
                    private val prefs = context.applicationContext.getSharedPreferences("uv_forecast", Context.MODE_PRIVATE)
                    override fun read(): String? = prefs.getString("value", null)
                    override fun write(text: String) { prefs.edit().putString("value", text).apply() }
                }).also { instance = it }
            }
    }
}
