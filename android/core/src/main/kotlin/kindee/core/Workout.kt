package kindee.core

import kotlin.math.roundToInt
import kotlinx.serialization.Serializable

@Serializable
data class LoggedSet(val weight: Double, val reps: Int, val at: Long)

@Serializable
data class ExerciseLog(val plan: PlanExercise, val sets: List<LoggedSet> = emptyList()) {
    val done: Boolean get() = sets.size >= plan.sets
    val volumeKg: Double get() = sets.sumOf { it.weight * it.reps }
}

/**
 * A workout in progress. Immutable and serialisable: every change is saved to disk, so a
 * workout survives the system closing the app between sets.
 */
@Serializable
data class Workout(
    val startedAt: Long,
    val theme: String,
    val exercises: List<ExerciseLog>,
    val restEndsAt: Long = 0,
) {
    val setCount: Int get() = exercises.sumOf { it.sets.size }

    /** The exercise last worked on, or null before the first set. */
    val lastIndex: Int? get() = exercises.indices.filter { exercises[it].sets.isNotEmpty() }
        .maxByOrNull { exercises[it].sets.last().at }

    fun restLeftMs(now: Long): Long = (restEndsAt - now).coerceAtLeast(0)

    fun logSet(index: Int, weight: Double, reps: Int, now: Long): Workout {
        val ex = exercises[index]
        return copy(
            exercises = exercises.replace(index, ex.copy(sets = ex.sets + LoggedSet(weight, reps, now))),
            restEndsAt = now + ex.plan.restSec * 1000L,
        )
    }

    fun add(ex: LibraryExercise): Workout = copy(exercises = exercises + ExerciseLog(ex.toPlan()))

    /**
     * Another exercise for the sets still to do. Sets already done stay with the exercise they were
     * done on, and the new one follows it. Returns where the new one is.
     */
    fun swap(index: Int, ex: LibraryExercise): Pair<Workout, Int> {
        val old = exercises[index]
        val new = ExerciseLog(ex.toPlan(sets = (old.plan.sets - old.sets.size).coerceAtLeast(1)))
        if (old.sets.isEmpty()) return copy(exercises = exercises.replace(index, new)) to index
        val finished = old.copy(plan = old.plan.copy(sets = old.sets.size))
        return copy(exercises = exercises.take(index) + finished + new + exercises.drop(index + 1)) to index + 1
    }

    /** Takes back the last set of one exercise, and the rest it started. */
    fun undoSet(index: Int): Workout {
        val ex = exercises[index]
        return copy(exercises = exercises.replace(index, ex.copy(sets = ex.sets.dropLast(1))), restEndsAt = 0)
    }

    fun adjustRest(deltaSec: Int, now: Long): Workout =
        if (restLeftMs(now) == 0L) this else copy(restEndsAt = (restEndsAt + deltaSec * 1000L).coerceAtLeast(now))

    fun skipRest(): Workout = copy(restEndsAt = 0)

    /**
     * When to ask whether the workout is over: a few minutes after the rest, not after the set,
     * or a two-minute rest would bring the question up in the middle of the next set. 0 = never.
     */
    fun remindAt(now: Long): Long = if (setCount == 0) 0 else maxOf(restEndsAt, now) + REMIND_MS

    /** Starting values for the next set: the set just done, else the last weight and the planned reps. */
    fun prefill(index: Int): Pair<Double, Int> {
        val ex = exercises[index]
        val last = ex.sets.lastOrNull()
        return (last?.weight ?: ex.plan.lastWeight ?: 0.0) to (last?.reps ?: ex.plan.reps)
    }

    /**
     * The watchSessions document, or null when nothing was lifted. The end is capped at a few
     * minutes after the last set, so forgetting to press "finish" does not add hours.
     */
    fun toSession(now: Long): Map<String, Any?>? {
        val done = exercises.filter { it.sets.isNotEmpty() }
        if (done.isEmpty()) return null
        val lastSet = done.maxOf { e -> e.sets.maxOf { it.at } }
        return mapOf(
            "id" to startedAt,
            "startedAt" to startedAt,
            "endedAt" to minOf(now, lastSet + END_GRACE_MS).coerceAtLeast(startedAt),
            "exercises" to done.map { e ->
                mapOf(
                    "exerciseId" to e.plan.exerciseId,
                    "name" to e.plan.name,
                    "sets" to e.sets.map { mapOf("weight" to it.weight, "reps" to it.reps.toLong(), "rir" to null) },
                )
            },
        )
    }

    fun encode(): String = json.encodeToString(serializer(), this)

    companion object {
        const val REMIND_MS = 3 * 60 * 1000L
        const val END_GRACE_MS = 5 * 60 * 1000L

        fun start(day: PlanDay, now: Long) = Workout(now, day.theme, day.exercises.map { ExerciseLog(it) })

        fun decode(text: String?): Workout? =
            text?.let { runCatching { json.decodeFromString(serializer(), it) }.getOrNull() }
    }
}

private fun <T> List<T>.replace(index: Int, value: T): List<T> = mapIndexed { i, v -> if (i == index) value else v }

/** Steps on a 0.5 kg grid. 0 means bodyweight. */
fun stepWeight(kg: Double, delta: Double): Double = (((kg + delta) * 2).roundToInt() / 2.0).coerceIn(0.0, 600.0)

fun stepReps(reps: Int, delta: Int): Int = (reps + delta).coerceIn(1, 200)

fun formatWeight(kg: Double): String = when {
    kg <= 0.0 -> "BW"
    kg % 1.0 == 0.0 -> kg.toInt().toString()
    else -> kg.toString()
}

fun formatThousands(n: Int): String = "%,d".format(java.util.Locale.US, n)

/** Rounded up, so the display reaches 0:00 exactly when the watch vibrates. */
fun formatRest(ms: Long): String {
    val s = (ms + 999) / 1000
    return "%d:%02d".format(s / 60, s % 60)
}
