package kindee.core

import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlin.math.roundToInt

/** One reading of the scale, from any app that writes to Health Connect. */
data class Weighing(val kg: Double, val at: Long, val app: String)

data class HeartSample(val at: Long, val bpm: Int)

/** Epoch milliseconds, the end not included. */
data class Span(val start: Long, val end: Long)

data class RestingHr(val bpm: Int, val minutes: Int)

/** The first weighing of each day: later ones carry the day's food and water. */
fun firstWeighings(all: List<Weighing>, app: String, zone: ZoneId = ZoneId.systemDefault()): Map<LocalDate, Weighing> =
    all.filter { it.app == app }.groupBy { appDay(it.at, zone) }.mapValues { (_, w) -> w.minBy { it.at } }

/**
 * Resting heart rate of one day, from readings taken awake: Health Connect gets heart rate from
 * Samsung Health but not its resting value. An estimate, comparable only with itself.
 *
 * From waking up to 22:00 (a night not yet written as sleep would pull it down), without sleep,
 * exercise and the hour after it, readings are averaged over 5-minute blocks. The 10th percentile
 * of those is taken: low enough to mean sitting still, without hanging on a single low reading.
 * Null without a night to tell awake from asleep, or with under two hours of blocks.
 */
fun restingHr(
    day: LocalDate, samples: List<HeartSample>, sleep: List<Span>, exercise: List<Span>,
    zone: ZoneId = ZoneId.systemDefault(),
): RestingHr? {
    fun at(date: LocalDate, hour: Int) = date.atTime(LocalTime.of(hour, 0)).atZone(zone).toInstant().toEpochMilli()
    val night = sleep.filter { it.end in at(day, 3)..at(day, 15) && it.end - it.start >= 3 * HOUR }
    val from = maxOf(night.maxOfOrNull { it.end } ?: return null, at(day, 4))
    val to = at(day, 22)
    val blocks = samples
        .filter { s ->
            s.at in from until to && s.bpm in 30..220 &&
                sleep.none { s.at >= it.start && s.at < it.end } &&
                exercise.none { s.at >= it.start && s.at < it.end + HOUR }
        }
        .groupBy { it.at / BLOCK }.values.map { b -> b.map { it.bpm }.average() }.sorted()
    if (blocks.size < MIN_BLOCKS) return null
    return RestingHr(blocks[blocks.size / 10].roundToInt(), blocks.size * 5)
}

private const val HOUR = 60 * 60 * 1000L
private const val BLOCK = 5 * 60 * 1000L
private const val MIN_BLOCKS = 24

/** The healthDays document (WATCH.md); null when there is nothing for that day. */
fun healthDay(day: LocalDate, weight: Weighing?, rhr: RestingHr?): Map<String, Any>? {
    if (weight == null && rhr == null) return null
    return buildMap {
        put("date", day.toString())
        weight?.let { put("weight", mapOf("kg" to it.kg, "at" to it.at, "app" to it.app)) }
        rhr?.let { put("rhr", mapOf("bpm" to it.bpm.toLong(), "minutes" to it.minutes.toLong())) }
    }
}
