package kindee.core

import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class HealthTest {
    private val bkk = ZoneId.of("Asia/Bangkok")
    private val day = LocalDate.of(2026, 12, 27)
    private fun at(d: Int, h: Int, m: Int = 0) = LocalDateTime.of(2026, 12, d, h, m).atZone(bkk).toInstant().toEpochMilli()
    private fun beats(from: Long, to: Long, bpm: Int) = (from until to step 60_000).map { HeartSample(it, bpm) }
    private val night = Span(at(26, 23), at(27, 6))
    private fun rhr(samples: List<HeartSample>, sleep: List<Span> = listOf(night), exercise: List<Span> = emptyList()) =
        restingHr(day, samples, sleep, exercise, bkk)

    @Test fun `the first weighing of the day from the chosen scale`() {
        val all = listOf(
            Weighing(73.0, at(27, 20), "scale"), Weighing(72.4, at(27, 7), "scale"), Weighing(60.0, at(27, 6), "other"),
            Weighing(72.9, at(28, 2), "scale"), Weighing(72.2, at(28, 7), "scale"),
        )
        assertEquals(mapOf(day to 72.4, day.plusDays(1) to 72.2), firstWeighings(all, "scale", bkk).mapValues { it.value.kg })
        assertEquals(emptyMap(), firstWeighings(all, "none", bkk))
    }

    @Test fun `resting heart rate leaves out sleep, exercise and the hour after`() {
        val awake = beats(at(27, 8), at(27, 12), 75) + beats(at(27, 13), at(27, 14), 58)
        assertEquals(RestingHr(58, 300), rhr(awake))
        assertEquals(RestingHr(58, 300), rhr(awake + beats(at(27, 0), at(27, 6), 45)), "asleep")
        assertEquals(RestingHr(58, 300), rhr(awake + beats(at(27, 15), at(27, 16), 45), listOf(night, Span(at(27, 15), at(27, 16)))), "a nap")
        assertEquals(RestingHr(75, 240), rhr(awake, exercise = listOf(Span(at(27, 12), at(27, 13)))), "after exercise")
        assertEquals(RestingHr(58, 300), rhr(awake + beats(at(27, 22), at(27, 23), 45)), "late, perhaps asleep already")
        assertEquals(RestingHr(58, 300), rhr(awake + HeartSample(at(27, 9), 31)), "one stray reading")
    }

    @Test fun `no resting heart rate without enough to go on`() {
        assertNull(rhr(beats(at(27, 8), at(27, 9, 55), 60)), "under two hours")
        assertNull(rhr(beats(at(27, 8), at(27, 20), 60), sleep = emptyList()), "no night")
        assertNull(rhr(beats(at(27, 8), at(27, 20), 60), sleep = listOf(Span(at(27, 13), at(27, 14)))), "only a nap")
    }

    private fun session(from: Long, to: Long, vararg stages: Pair<Stage, Span>) = SleepSession(Span(from, to), stages.toList())
    private fun nightOf(vararg s: SleepSession) = nightOf(day, s.toList(), bkk)

    @Test fun `a short night, with stages`() {
        val s = session(at(27, 2, 30), at(27, 6),
            Stage.LIGHT to Span(at(27, 2, 30), at(27, 4, 30)), Stage.AWAKE to Span(at(27, 4, 30), at(27, 4, 45)),
            Stage.DEEP to Span(at(27, 4, 45), at(27, 5, 30)), Stage.REM to Span(at(27, 5, 30), at(27, 6)))
        assertEquals(Night(3.25, 3.5, 45, 30, "02:30", "06:00"), nightOf(s))
        assertEquals(Night(3.25, 3.5, 45, 30, "02:30", "06:00"), nightOf(s, session(at(27, 13), at(27, 14, 30))), "and a nap")
        assertEquals(Night(3.25, 3.5, 45, 30, "02:30", "06:00"), nightOf(s, session(at(27, 3), at(27, 5))), "written twice")
    }

    @Test fun `a night in parts, before midnight, and what is not a night`() {
        assertEquals(Night(3.0, 4.0, null, null, "23:00", "03:00"), nightOf(session(at(26, 23), at(27, 1)), session(at(27, 2), at(27, 3))))
        assertEquals("02:20", nightOf(session(at(26, 23), at(27, 2, 20)))?.wakeTime, "woke for good before three")
        assertNull(nightOf(session(at(26, 19), at(26, 21))), "an evening nap")
        assertNull(nightOf(session(at(27, 13), at(27, 14, 30))), "a nap")
        assertNull(nightOf(session(at(27, 5), at(27, 5, 40))), "under an hour")
        assertNull(nightOf(session(at(28, 0), at(28, 6))), "tomorrow's")
    }

    @Test fun `oxygen of the night, or of the day when there is none`() {
        fun of(vararg r: Reading, sleep: List<Span> = listOf(night)) = vitalsOf(day, r.toList(), emptyList(), emptyList(), sleep, bkk).oxygen
        val asleep = arrayOf(Reading(at(27, 1), 95.0), Reading(at(27, 2), 92.0), Reading(at(27, 3), 96.0))
        assertEquals(Oxygen(94.3, 92.0, true), of(*asleep, Reading(at(27, 12), 99.0)), "awake is left out")
        assertEquals(Oxygen(94.3, 92.0, true), of(*asleep, Reading(at(27, 4), 0.0), Reading(at(27, 5), 69.9), Reading(at(27, 5), 101.0)), "impossible values")
        assertEquals(Oxygen(98.5, 98.0, false), of(Reading(at(27, 9), 98.0), Reading(at(27, 12), 99.0), Reading(at(27, 23), 90.0)))
        assertEquals(Oxygen(98.0, 98.0, false), of(Reading(at(27, 9), 98.0), Reading(at(27, 13, 30), 91.0), sleep = listOf(night, Span(at(27, 13), at(27, 14)))), "a nap is neither")
        assertNull(of(Reading(at(26, 12), 98.0), Reading(at(28, 5), 98.0)), "other days")
        assertNull(of())
    }

    @Test fun `the latest VO2 max of the day and the skin temperature of the night`() {
        fun of(vo2: List<Reading> = emptyList(), skin: List<Reading> = emptyList(), sleep: List<Span> = listOf(night)) =
            vitalsOf(day, emptyList(), vo2, skin, sleep, bkk)
        assertEquals(44.2, of(vo2 = listOf(Reading(at(27, 18), 44.23), Reading(at(27, 7), 43.0), Reading(at(27, 19), 96.0), Reading(at(27, 20), 14.0), Reading(at(28, 5), 50.0))).vo2Max)
        assertEquals(41.0, of(vo2 = listOf(Reading(at(28, 1), 41.0))).vo2Max, "before 04:00 is still that day")
        val skin = listOf(Reading(at(27, 1), 0.2), Reading(at(27, 2), 0.5), Reading(at(27, 3), 33.0), Reading(at(27, 12), 2.0))
        assertEquals(0.4, of(skin = skin).skinDelta)
        assertEquals(0.0, of(skin = listOf(Reading(at(27, 1), -0.01))).skinDelta, "no change is a value")
        assertNull(of(skin = skin, sleep = emptyList()).skinDelta)
        assertEquals(Vitals(), of())
        assertEquals(setOf("date", "vo2Max"), healthDay(day, null, null, null, Vitals(vo2Max = 41.0))!!.keys)
    }

    @Test fun `writes the shape the web app reads`() {
        val file = json.parseToJsonElement(File(System.getProperty("fixtures"), "health.json").readText()).jsonObject
        val doc = healthDay(day, Weighing(72.4, 1798327800000, "com.example.scale"), RestingHr(58, 480), Night(3.25, 3.5, 45, 30, "02:30", "06:00"),
            Vitals(Oxygen(95.4, 91.0, true), 44.2, 0.3))!!
        assertEquals(file.keys, doc.keys)
        for (k in file.keys - "date") {
            val want = file[k]!!.jsonObject.mapValues { it.value.jsonPrimitive.content }
            assertEquals(want, (doc[k] as Map<*, *>).entries.associate { it.key.toString() to it.value.toString() })
        }
        assertNull(healthDay(day, null, null))
        assertEquals(setOf("date", "rhr"), healthDay(day, null, RestingHr(58, 480))!!.keys)
    }
}
