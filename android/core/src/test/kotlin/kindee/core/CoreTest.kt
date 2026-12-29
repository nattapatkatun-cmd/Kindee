package kindee.core

import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

/** The JSON files are shared with the web app's tests, so neither side can change shape alone. */
class CoreTest {
    private val bkk = ZoneId.of("Asia/Bangkok")
    private fun fixture(name: String) = File(System.getProperty("fixtures"), "$name.json").readText()
    private fun at(h: Int, m: Int) = LocalDateTime.of(2026, 12, 29, h, m).atZone(bkk).toInstant().toEpochMilli()

    // Compares numbers by value: Kotlin writes 60.0 where the file says 60.
    private fun norm(e: JsonElement): Any? = when (e) {
        is JsonObject -> e.mapValues { norm(it.value) }
        is JsonArray -> e.map { norm(it) }
        is JsonNull -> null
        is JsonPrimitive -> if (e.isString) e.content else e.doubleOrNull ?: e.content
    }
    private fun norm(v: Any?): Any? = when (v) {
        is Map<*, *> -> v.mapValues { norm(it.value) }
        is List<*> -> v.map { norm(it) }
        is Number -> v.toDouble()
        else -> v
    }
    private fun parsed(name: String) = norm(json.parseToJsonElement(fixture(name)))

    @Test fun `the day changes at 4 am`() {
        assertEquals(LocalDate.of(2026, 12, 28), appDay(at(3, 59), bkk))
        assertEquals(LocalDate.of(2026, 12, 29), appDay(at(4, 0), bkk))
        assertEquals(0, LocalDate.of(2026, 12, 27).dow())
        assertEquals(6, LocalDate.of(2026, 12, 26).dow())
    }

    @Test fun `reads the plan the web app publishes`() {
        val plan = parsePlan(fixture("plan"))!!
        assertEquals(2700, plan.waterGoalMl)
        assertEquals(PlanExercise("bench-press", "Bench Press", 3, 8, 120, 60.0, 8), plan.day(0)!!.exercises[0])
        assertNull(plan.day(0)!!.exercises[1].lastWeight)
        assertEquals(emptyList(), plan.day(1)!!.exercises)
        assertNull(plan.day(5))
        assertEquals(LibraryExercise("bench-press", "Bench Press", "push", "Chest", 8, 120, 60.0, 8), plan.library[0])
        assertEquals(emptyList(), parsePlan("""{"v":1,"days":[]}""")!!.library, "a plan from before the library")
        assertNull(parsePlan("not json"))
        assertNull(parsePlan("""{"v":2,"days":[]}"""))
    }

    private fun lib(id: String, group: String, muscle: String, last: Int? = null) =
        LibraryExercise(id, id, group, muscle, 8, 120, last?.let { 40.0 }, last)

    @Test fun `offers the same muscle first and nothing already in the workout`() {
        val plan = WatchPlan(library = listOf(
            lib("ohp", "push", "Shoulders", 5), lib("bench", "push", "Chest"), lib("pec-deck", "push", "Chest"),
            lib("db-bench", "push", "Chest", 8), lib("dips", "push", "Triceps"), lib("squat", "legs", "Quads"),
        ))
        val bench = PlanExercise("bench", "bench"); val dips = PlanExercise("dips", "dips")
        assertEquals(listOf("db-bench", "pec-deck", "ohp"), plan.choices("push", listOf(bench, dips), bench).map { it.exerciseId })
        assertEquals(listOf("ohp", "db-bench", "bench", "pec-deck", "dips"), plan.choices("push", emptyList()).map { it.exerciseId })
    }

    @Test fun `swapping keeps the sets already done`() {
        val w = Workout.start(parsePlan(fixture("plan"))!!.day(0)!!, 0)
        val new = lib("db-bench", "push", "Chest", 8)
        val (clean, at) = w.swap(0, new)
        assertEquals(0 to listOf("db-bench", null), at to clean.exercises.map { it.plan.exerciseId })
        assertEquals(3 to (40.0 to 8), clean.exercises[0].plan.sets to clean.prefill(0))

        val (half, next) = w.logSet(0, 60.0, 8, 0).swap(0, new)
        assertEquals(1, next)
        assertEquals(listOf("bench-press", "db-bench", null), half.exercises.map { it.plan.exerciseId })
        assertEquals(listOf(1, 2, 2), half.exercises.map { it.plan.sets })
        assertEquals(1, half.setCount)
        assertEquals(1, w.logSet(0, 1.0, 1, 0).logSet(0, 1.0, 1, 0).logSet(0, 1.0, 1, 0).swap(0, new).first.exercises[1].plan.sets)
        assertEquals("db-bench", w.add(new).exercises.last().plan.exerciseId)
    }

    @Test fun `a finished workout has the shape the web app imports`() {
        val t = 1798340400000L
        val w = Workout.start(parsePlan(fixture("plan"))!!.day(0)!!, t)
            .logSet(0, 60.0, 8, t + 60_000)
            .logSet(0, 62.5, 6, t + 240_000)
            .logSet(1, 0.0, 12, t + 300_000)
        // "Finish" pressed three hours late.
        assertEquals(parsed("session"), norm(w.toSession(t + 3 * 3_600_000)))
        assertEquals(t + 310_000, w.toSession(t + 310_000)!!["endedAt"])
        assertNull(Workout.start(PlanDay(0), t).toSession(t))
    }

    @Test fun `sets prefill from the last one, start a rest, and can be undone`() {
        val w0 = Workout.start(parsePlan(fixture("plan"))!!.day(0)!!, 0)
        assertEquals(60.0 to 8, w0.prefill(0))
        assertEquals(0.0 to 12, w0.prefill(1))
        val w1 = w0.logSet(0, 65.0, 5, 1000)
        assertEquals(65.0 to 5, w1.prefill(0))
        assertEquals(120_000, w1.restLeftMs(1000))
        assertEquals(135_000, w1.adjustRest(15, 1000).restLeftMs(1000))
        assertEquals(0, w1.adjustRest(-300, 1000).restLeftMs(1000))
        assertEquals(0, w1.adjustRest(15, 999_999_999).restLeftMs(999_999_999), "a finished rest is not restarted")
        assertEquals(w0, w1.undoSet(0))
        assertNull(w0.lastIndex)
        assertEquals(0, w1.logSet(1, 0.0, 8, 500).lastIndex)
        assertEquals(1, w1.logSet(1, 0.0, 8, 2000).lastIndex)
        assertEquals(0, w0.remindAt(1000), "nothing lifted, nothing to save")
        assertEquals(1000 + 120_000 + 180_000, w1.remindAt(1000))
        assertEquals(5000 + 180_000, w1.skipRest().remindAt(5000))
        val w3 = w1.logSet(0, 60.0, 8, 2000).logSet(0, 0.0, 8, 3000)
        assertEquals(listOf(false, true), listOf(w1, w3).map { it.exercises[0].done })
        assertEquals(805.0, w3.exercises[0].volumeKg)
        assertEquals(w1, Workout.decode(w1.encode()))
        assertNull(Workout.decode("{"))
    }

    @Test fun `weights step on a half-kilo grid`() {
        assertEquals(2.5, stepWeight(0.0, 2.5))
        assertEquals(0.0, stepWeight(1.0, -2.5))
        assertEquals(1, stepReps(1, -1))
        assertEquals(listOf("BW", "60", "62.5"), listOf(0.0, 60.0, 62.5).map(::formatWeight))
        assertEquals("2,700", formatThousands(2700))
        assertEquals(listOf("0:00", "0:01", "2:00"), listOf(0L, 1L, 120_000L).map(::formatRest))
    }

    @Test fun `a drink has the shape the web app counts`() {
        val e = WaterEvent.drink(250, 1798340400000L, "a1b2c3", date = "2026-12-27")
        assertEquals(parsed("water"), norm(e.toDoc()))
        assertEquals(e, WaterEvent.fromDoc(e.toDoc()))
        assertNull(WaterEvent.fromDoc(e.toDoc() + ("ml" to -5)))
        assertEquals(2750, waterTotal(listOf(e, e.copy(ml = 500)), 2000))
    }
}
