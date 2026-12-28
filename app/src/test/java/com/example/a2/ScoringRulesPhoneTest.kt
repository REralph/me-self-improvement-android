package com.example.a2

import com.example.a2.care.CareRepository
import com.example.a2.care.CareStorage
import com.example.a2.data.CustomHabit
import com.example.a2.link.LinkChangeLog
import com.example.a2.link.LinkChangeStorage
import com.example.a2.data.streakConflictingHabitIds
import com.example.a2.link.LINK_OP_HABIT_BREAK
import com.example.a2.link.LinkCareCommand
import com.example.a2.link.LinkCareRequest
import com.example.a2.link.handleCareRequest
import com.example.a2.ui.calendar.recordLit
import com.example.a2.vitality.VitalityState
import com.example.a2.vitality.breakDaysOf
import com.example.a2.vitality.withBreak
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/** The phone's side of the 2026-12-25 scoring: breaks chosen here or on the PC, and what still takes a day out of the streak. */
class ScoringRulesPhoneTest {
    private class Memory(var text: String? = null) : CareStorage {
        override fun read() = text
        override fun write(text: String) {
            this.text = text
        }
    }

    private class MemoryLog : LinkChangeStorage {
        private val longs = HashMap<String, Long>()
        private val texts = HashMap<String, String>()
        override fun getLong(key: String) = longs[key] ?: 0L
        override fun putLong(key: String, value: Long) { longs[key] = value }
        override fun getText(key: String) = texts[key]
        override fun putText(key: String, value: String) { texts[key] = value }
    }

    @Test fun theLaterChoiceOfABreakIsKept() {
        val first = VitalityState().withBreak(4L, 90, atMillis = 2_000L)
        assertEquals(mapOf(4L to 90), first.breaks)
        assertEquals("an earlier choice from the PC does not undo it", mapOf(4L to 90), first.withBreak(4L, 7, atMillis = 1_000L).breaks)
        assertEquals(mapOf(4L to 7), first.withBreak(4L, 7, atMillis = 3_000L).breaks)
        assertEquals("no time said: taken", mapOf(4L to 0), first.withBreak(4L, 0, atMillis = 0L).breaks)
    }

    @Test fun aBreakFromThePcGoesToTheSettingsAndNotTheCareRecord() {
        val repository = CareRepository(Memory(), LinkChangeLog(MemoryLog())) { 10_000L }
        val before = repository.wire()
        val asked = ArrayList<Triple<Long, Int, Long>>()
        val reply = handleCareRequest(repository, LinkCareRequest(listOf(LinkCareCommand(LINK_OP_HABIT_BREAK, name = "4", count = 90)), madeAtMillis = 5_000L)) { id, days, at ->
            asked += Triple(id, days, at)
        }
        assertEquals(listOf(Triple(4L, 90, 5_000L)), asked)
        assertEquals(before, reply.care)
    }

    @Test fun onlyAMinusOrZeroHabitTakesADayOutOfTheStreak() {
        fun habit(id: Long, name: String, streak: Boolean = false) = CustomHabit(id = id, emoji = "x", name = name, nickname = name, colorArgb = 0, isStreakHabit = streak)
        val habits = listOf(habit(1, "Daily streak", streak = true), habit(2, "Gym"), habit(3, "Meditation"), habit(4, "Morning stretches"), habit(5, "Takeaway"), habit(6, "Late night"))
        assertEquals(setOf(5L, 6L), habits.streakConflictingHabitIds(1L))
        assertEquals("alcohol never has a break", 0, breakDaysOf(7L, "Drink", mapOf(7L to 30)))
    }

    @Test fun theRecordsCloudIsLitOnANewDayAndOutOnADayThatDoesNotCount() {
        val today = LocalDate.of(2026, 12, 25)
        val counted = listOf(today.minusDays(2), today)
        assertTrue("nothing recorded yet today", recordLit(streak = true, habitId = 2L, selected = today, today = today, counted = counted, logged = emptySet()))
        assertFalse("a day with a minus record", recordLit(true, 2L, today.minusDays(1), today, counted, emptySet()))
        assertTrue("a day still to come goes by what was saved", recordLit(true, 2L, today.plusDays(1), today, counted, setOf(2L)))
        assertFalse("another habit is lit by its own record only", recordLit(false, 3L, today, today, listOf(today), emptySet()))
    }
}
