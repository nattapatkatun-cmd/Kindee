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

/** What the web app publishes in settings/watchPlan. */
@Serializable
data class WatchPlan(val v: Int = 1, val waterGoalMl: Int = 2000, val days: List<PlanDay> = emptyList()) {
    fun day(dow: Int): PlanDay? = days.firstOrNull { it.dow == dow }
}

internal val json = Json { ignoreUnknownKeys = true }

/** Null when the text is missing or not a plan this version can read. */
fun parsePlan(text: String?): WatchPlan? =
    text?.let { runCatching { json.decodeFromString<WatchPlan>(it) }.getOrNull() }?.takeIf { it.v == 1 }
