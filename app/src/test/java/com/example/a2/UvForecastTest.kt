package com.example.a2

import com.example.a2.care.PrefText
import com.example.a2.care.UvBasis
import com.example.a2.care.UvDays
import com.example.a2.care.UvForecastRepository
import com.example.a2.care.forecastUrl
import com.example.a2.care.parseForecast
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The phone's UV forecast for the town the desktop passed on (2026-12-16). */
class UvForecastTest {
    private val wednesday = LocalDate.of(2026, 12, 16)
    private val town = "51.51,-0.13,London"
    private val answer = """{"daily":{"time":["2026-12-16","2026-12-17","2026-12-18"],"uv_index_max":[1.2,3.6,null],"temperature_2m_max":[9.0,8.0,7.0]},"other":1}"""

    private class Kept(var text: String? = null) : PrefText {
        override fun read(): String? = text
        override fun write(text: String) { this.text = text }
    }

    @Test fun onlyTheRoundedCoordinatesAreAsked() {
        val url = forecastUrl("51.50735,-0.12776,London")!!
        assertTrue(url, url.startsWith("https://api.open-meteo.com/v1/forecast?latitude=51.51&longitude=-0.13&"))
        assertTrue("not the name", "London" !in url)
        assertNull(forecastUrl(""))
        assertNull(forecastUrl("London"))
        assertNull(forecastUrl("95.0,10.0,nowhere"))
    }

    @Test fun theAnswerBecomesDaysAndANonsenseOneNothing() {
        val days = parseForecast(answer, town, 1_000)!!
        assertEquals(mapOf(wednesday.toEpochDay() to 1.2, wednesday.plusDays(1).toEpochDay() to 3.6), days.uv)
        assertNull(parseForecast("not json", town, 1_000))
        assertNull(parseForecast("""{"daily":{"time":[],"uv_index_max":[]}}""", town, 1_000))
    }

    @Test fun aRecentForecastIsUsedAndAnOldOneIsNot() {
        val days = UvDays(town, 0, mapOf(wednesday.toEpochDay() to 3.6))
        assertEquals(UvBasis.FORECAST, days.lookup(3_600_000).on(wednesday).basis)
        assertEquals("a day it doesn't cover is the season's", UvBasis.SEASON, days.lookup(3_600_000).on(wednesday.plusDays(1)).basis)
        assertEquals("two days old: not trusted", UvBasis.SEASON, days.lookup(49 * 3_600_000L).on(wednesday).basis)
    }

    @Test fun itFetchesOnceKeepsItAndForgetsItWithTheTown() {
        var asked = 0
        val kept = Kept()
        val repository = UvForecastRepository(kept) { asked++; answer }
        runBlocking {
            repository.refresh("", 1_000)
            assertEquals("no town, nothing sent", 0, asked)
            repository.refresh(town, 1_000)
            repository.refresh(town, 2_000)
            assertEquals("fresh: not asked again", 1, asked)
            assertEquals(1.2, repository.days.value.uv.getValue(wednesday.toEpochDay()), 0.001)
            assertEquals("kept for next time", repository.days.value, UvForecastRepository(kept) { null }.days.value)
            repository.refresh(town, 4 * 3_600_000L)
            assertEquals(2, asked)
            repository.refresh("", 5 * 3_600_000L)
            assertEquals(UvDays(), repository.days.value)
        }
    }

    @Test fun aFailedFetchKeepsTheLastForecast() {
        var reply: String? = answer
        val repository = UvForecastRepository(Kept()) { reply }
        runBlocking {
            repository.refresh(town, 1_000)
            reply = null
            repository.refresh(town, 10 * 3_600_000L)
        }
        assertEquals(1.2, repository.days.value.uv.getValue(wednesday.toEpochDay()), 0.001)
    }
}
