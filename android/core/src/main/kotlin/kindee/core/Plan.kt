package kindee.core

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** The app's day starts at 04:00 local, like localDateStr() in index.html. */
fun appDay(epochMs: Long, zone: ZoneId = ZoneId.systemDefault()): LocalDate =
    Instant.ofEpochMilli(epochMs - 4 * 60 * 60 * 1000L).atZone(zone).toLocalDate()

/** 0 = Sunday, as in the web app. */
fun LocalDate.dow(): Int = dayOfWeek.value % 7

@Serializable
data class PlanExercise(
    val exerciseId: String? = null,
    val name: String,
    val sets: Int = 3,
    val reps: Int = 10,
    val restSec: Int = 75,
    val lastWeight: Double? = null,
    val lastReps: Int? = null,
)

@Serializable
data class PlanDay(val dow: Int, val theme: String = "", val exercises: List<PlanExercise> = emptyList())

/** An exercise of the app's picker, which can replace or join the planned ones. */
@Serializable
data class LibraryExercise(
    val exerciseId: String,
    val name: String,
    val group: String = "custom",
    val muscle: String = "",
    val reps: Int = 10,
    val restSec: Int = 75,
    val lastWeight: Double? = null,
    val lastReps: Int? = null,
) {
    fun toPlan(sets: Int = 3) = PlanExercise(exerciseId, name, sets, reps, restSec, lastWeight, lastReps)
}

/** What the web app publishes in settings/watchPlan. */
@Serializable
data class WatchPlan(
    val v: Int = 1,
    val waterGoalMl: Int = 2000,
    val days: List<PlanDay> = emptyList(),
    val library: List<LibraryExercise> = emptyList(),
) {
    fun entry(ex: PlanExercise): LibraryExercise? = library.firstOrNull { it.exerciseId == ex.exerciseId }

    /**
     * One group of the picker without what the workout already has: the same muscle as the exercise
     * being replaced first, then what has been lifted before.
     */
    fun choices(group: String, inUse: List<PlanExercise>, replacing: PlanExercise? = null): List<LibraryExercise> {
        val used = inUse.mapNotNull { it.exerciseId }.toSet()
        val muscle = replacing?.let(::entry)?.muscle
        return library.filter { it.group == group && it.exerciseId !in used }
            .sortedWith(compareBy({ muscle != null && it.muscle != muscle }, { it.lastReps == null }))
    }

    fun day(dow: Int): PlanDay? = days.firstOrNull { it.dow == dow }
}

internal val json = Json { ignoreUnknownKeys = true }

/** Null when the text is missing or not a plan this version can read. */
fun parsePlan(text: String?): WatchPlan? =
    text?.let { runCatching { json.decodeFromString<WatchPlan>(it) }.getOrNull() }?.takeIf { it.v == 1 }
