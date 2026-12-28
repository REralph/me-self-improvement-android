package com.example.a2

import com.example.a2.ui.calendar.topRowToReveal
import com.example.a2.ui.theme.LIGHT_SPLIT
import com.example.a2.ui.theme.TODAY_LIGHT
import com.example.a2.ui.theme.dayLightOn
import com.example.a2.ui.theme.dayNeonOn
import com.example.a2.ui.theme.lightDayOf
import java.io.File
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The white light of the month and the date that goes with it (2026-12-16): "the current date highlighted neon effect should slightly be reduced ... the date being selected to be highlighted with a white neon glow",
 * and "remove that whole box [the date under the month] ... when I select a different date, that box [the top row] should change the date". The drawing is tried on the desktop (SelectedDayParityTest and
 * PhoneMonthScrollTest there draw these very files); here are the numbers and the wiring of the page.
 */
class DayLightTest {
    private val screen = File("src/main/java/com/example/a2/ui/calendar/CalendarScreen.kt").readText()
    private val sections = File("src/main/java/com/example/a2/ui/calendar/SectionsContent.kt").readText()

    @Test fun thePickedDayIsLitInFullWithANeonGlowAndTodayKeepsALittleLess() {
        val today = LocalDate.of(2026, 12, 9)
        val picked = today.plusDays(3)
        assertEquals(0.35f, LIGHT_SPLIT, 0f)
        assertEquals("today's own light is 5% lower (2026-12-21)", 0.95f, TODAY_LIGHT, 0f)
        assertEquals("all of it on today while today is picked", TODAY_LIGHT, dayLightOn(today, today, today), 0f)
        assertEquals(0f, dayLightOn(picked, today, today), 0f)
        assertEquals("today keeps a little less", TODAY_LIGHT * 0.65f, dayLightOn(today, today, picked), 0.0001f)
        assertEquals("the day picked is lit in full", 1f, dayLightOn(picked, today, picked), 0f)
        assertEquals("and no other day has any", 0f, dayLightOn(today.plusDays(1), today, picked), 0f)
        assertEquals("today on its own has no neon glow", 0f, dayNeonOn(today, today, today), 0f)
        assertEquals(0f, dayNeonOn(today, today, picked), 0f)
        assertEquals("the glow is the picked day's", 1f, dayNeonOn(picked, today, picked), 0f)
        assertEquals(0f, dayNeonOn(today.plusDays(1), today, picked), 0f)
    }

    @Test fun theDayTheCardsFollowByThemselvesIsNoPickSoTheLightStaysOnToday() {
        val today = LocalDate.of(2026, 12, 21)
        val yesterday = today.minusDays(1)
        // 00:30: today is the 21st, the care day is still the 20th, and the 20th is the day selected by itself.
        assertEquals(today, lightDayOf(yesterday, today, careToday = yesterday))
        assertEquals("the usual day: today", today, lightDayOf(today, today, careToday = today))
        assertEquals("at 03:00 the care day moves on a frame before the selection does", today, lightDayOf(yesterday, today, careToday = today, wasCareToday = yesterday))
        val picked = today.plusDays(9)
        assertEquals("a day picked by hand is a pick", picked, lightDayOf(picked, today, careToday = yesterday))
        assertEquals("even yesterday, once the night is over", yesterday, lightDayOf(yesterday, today, careToday = today))
        val day = lightDayOf(yesterday, today, careToday = yesterday)
        assertEquals("from midnight to 03:00 today is the lit box", TODAY_LIGHT, dayLightOn(today, today, day), 0f)
        assertEquals("and the day just left has none of a picked day's light", 0f, dayLightOn(yesterday, today, day), 0f)
        assertEquals("or neon glow", 0f, dayNeonOn(yesterday, today, day), 0f)
    }

    @Test fun aWeekIsBroughtIntoViewOnlyWhenItIsNot() {
        assertEquals("in view already", null, topRowToReveal(12, 10))
        assertEquals("the last of the six rows is in view", null, topRowToReveal(15, 10))
        assertEquals("above: to the top", 9 as Int?, topRowToReveal(9, 10))
        assertEquals("below: to the bottom", 11 as Int?, topRowToReveal(16, 10))
    }

    @Test fun theDateOnTheTopRowIsTheDayPickedAndThereIsNoDateUnderTheMonth() {
        assertTrue("the top row is told the day picked", "selected = selectedDate," in screen)
        assertTrue("no date header and no arrows under the month", "DayHeader(" !in screen && "stepDay" !in screen)
        assertTrue("the month stays put while the sections scroll under a white line", "SplitCalendarPage(" in screen && "line = { NeonDivider() }" in screen)
        assertTrue("and each day is told how much neon glow it has (by the day the light counts as picked, not the day the cards follow by themselves)", "light.neonOf(date, today, lightDay)" in screen && "lightDayOf(selectedDate, today, careToday)" in screen)
        assertTrue("the day just left keeps a fainter light that trails off to the left, and is never brighter than today's", "trailing = trail > ownLight" in screen && "if (date == lastNight) LAST_NIGHT_STRENGTH else 0f" in screen)
    }

    @Test fun theSectionsSayNoDateOfTheirOwn() {
        val record = sections.substringAfter("internal fun RecordSection(").substringBefore("// ---- Supplements")
        val supplements = sections.substringAfter("internal fun SupplementsSection(").substringBefore("private fun ")
        val skin = sections.substringAfter("internal fun SkinHalf(").substringBefore("// ---- Record")
        assertTrue("the Record", "dayLabel" !in record && "TODAY" !in record)
        assertTrue("the Supplements", "dayLabel" !in supplements && "TODAY" !in supplements)
        assertTrue("the Skin care has no arrows of its own", "onPrevious" !in skin && "0.23.8" !in skin && "0.23.9" !in skin)
        assertTrue("and writes its day only in the menu that changes the evening", skin.split(".dayLabel").size == 2 && "Evening of \${shown.dayLabel}" in skin)
        assertTrue("a rest evening that has come has a faint tick that asks what was used", "shown.askUsed" in skin && "what did you use?" in skin)
    }
}
