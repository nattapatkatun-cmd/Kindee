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

    @Test fun `writes the shape the web app reads`() {
        val file = json.parseToJsonElement(File(System.getProperty("fixtures"), "health.json").readText()).jsonObject
        val doc = healthDay(day, Weighing(72.4, 1798327800000, "com.example.scale"), RestingHr(58, 480))!!
        assertEquals(file.keys, doc.keys)
        for (k in listOf("weight", "rhr")) {
            val want = file[k]!!.jsonObject.mapValues { it.value.jsonPrimitive.content }
            assertEquals(want, (doc[k] as Map<*, *>).entries.associate { it.key.toString() to it.value.toString() })
        }
        assertNull(healthDay(day, null, null))
        assertEquals(setOf("date", "rhr"), healthDay(day, null, RestingHr(58, 480))!!.keys)
    }
}
