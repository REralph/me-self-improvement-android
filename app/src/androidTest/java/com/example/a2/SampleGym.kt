package com.example.a2

import android.content.Context
import com.example.a2.data.AppDatabase
import com.example.a2.data.ProgrammeDay
import com.example.a2.data.ProgrammeExercise
import com.example.a2.data.WorkoutEntry
import com.example.a2.data.WorkoutProgramme
import com.example.a2.data.WorkoutSession
import java.time.LocalDate

/** Made-up workouts for the pictures: a three-day programme and the last weeks of it. */
object SampleGym {
    private class Move(val name: String, val sets: Int, val reps: Int, val kilos: Double)

    private val days = listOf(
        "Push" to listOf(Move("Bench Press", 4, 8, 70.0), Move("Overhead Press", 3, 10, 40.0), Move("Incline Dumbbell Press", 3, 10, 26.0)),
        "Pull" to listOf(Move("Barbell Row", 4, 8, 60.0), Move("Lat Pulldown", 3, 12, 55.0), Move("Dumbbell Curl", 3, 12, 14.0)),
        "Legs" to listOf(Move("Squat", 4, 6, 90.0), Move("Romanian Deadlift", 3, 8, 80.0), Move("Leg Press", 3, 12, 140.0)),
    )

    suspend fun fill(context: Context, today: LocalDate = LocalDate.now()) {
        val dao = AppDatabase.getInstance(context).gymDao()
        val programme = dao.insertProgramme(WorkoutProgramme(name = "Push / Pull / Legs"))
        val ids = dao.insertDays(days.mapIndexed { at, (label, _) -> ProgrammeDay(programmeId = programme, orderIndex = at, label = label) })
        dao.insertExercises(days.flatMapIndexed { at, (_, moves) -> moves.mapIndexed { n, m -> ProgrammeExercise(programmeDayId = ids[at], orderIndex = n, name = m.name, targetSets = m.sets, targetReps = m.reps, restSeconds = 90) } })
        dao.setActiveProgramme(programme)
        // The days the sample's Gym habit was ticked, oldest first, a little heavier each week.
        (0..60).filter { it % 7 in setOf(1, 3, 5) }.reversed().forEachIndexed { n, back ->
            val (label, moves) = days[n % 3]
            val session = dao.insertSession(WorkoutSession(dateEpochDay = today.minusDays(back.toLong()).toEpochDay(), label = label, durationSeconds = (55 + n % 4 * 5) * 60))
            dao.insertEntries(moves.map { m ->
                val kilos = m.kilos - 10 + (n / 3) * 1.25
                val shown = if (kilos % 1.0 == 0.0) kilos.toInt().toString() else kilos.toString()
                WorkoutEntry(sessionId = session, name = m.name, weight = "$shown kg", sets = "${m.sets}×${m.reps}", setLog = List(m.sets) { "${shown}x${m.reps}" }.joinToString(","))
            })
        }
    }
}
