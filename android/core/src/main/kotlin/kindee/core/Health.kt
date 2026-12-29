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

private const val MINUTE = 60 * 1000L
private const val HOUR = 60 * MINUTE
private const val BLOCK = 5 * 60 * 1000L
private const val MIN_BLOCKS = 24

enum class Stage { AWAKE, LIGHT, DEEP, REM }

/** One recorded sleep. `stages` is empty when the watch wrote none. */
data class SleepSession(val span: Span, val stages: List<Pair<Stage, Span>> = emptyList())

/** A night in the web app's sleep-log units: hours, and minutes for the stages. */
data class Night(val hours: Double, val timeInBed: Double, val deep: Int?, val rem: Int?, val bedtime: String, val wakeTime: String)

/**
 * The night that ended on the morning of `day`, however short, joined when it was recorded in parts.
 * Naps are left out: it has to begin between 18:00 and 10:00 and end between 01:00 and 15:00. Null under an hour.
 */
fun nightOf(day: LocalDate, sessions: List<SleepSession>, zone: ZoneId = ZoneId.systemDefault()): Night? {
    fun at(date: LocalDate, hour: Int) = date.atTime(LocalTime.of(hour, 0)).atZone(zone).toInstant().toEpochMilli()
    val parts = mutableListOf<MutableList<SleepSession>>()
    sessions.filter { it.span.start in at(day.minusDays(1), 18)..at(day, 10) && it.span.end <= at(day, 15) }
        .sortedBy { it.span.start }
        .forEach { s ->
            val last = parts.lastOrNull()
            // Overlapping: the same sleep written twice.
            if (last != null && s.span.start < last.last().span.end) {
                if (s.span.end - s.span.start > last.last().span.let { it.end - it.start }) last[last.lastIndex] = s
            } else if (last != null && s.span.start - last.last().span.end <= 90 * MINUTE) last += s
            else parts += mutableListOf(s)
        }
    fun asleep(s: SleepSession) =
        if (s.stages.isEmpty()) s.span.end - s.span.start
        else s.stages.filter { it.first != Stage.AWAKE }.sumOf { it.second.end - it.second.start }
    val night = parts.filter { it.last().span.end >= at(day, 1) }.maxByOrNull { p -> p.sumOf(::asleep) } ?: return null
    val minutes = (night.sumOf(::asleep) / MINUTE).toInt()
    if (minutes < 60) return null
    val start = night.first().span.start
    val end = night.last().span.end
    // Stages for part of the night would look like a night short of deep sleep.
    val staged = night.all { s -> s.stages.any { it.first == Stage.DEEP || it.first == Stage.REM } }
    fun of(stage: Stage) = if (!staged) null else
        (night.sumOf { s -> s.stages.filter { it.first == stage }.sumOf { it.second.end - it.second.start } } / MINUTE).toInt()
    fun hours(m: Int) = (m / 60.0 * 100).roundToInt() / 100.0
    fun clock(ms: Long) = java.time.Instant.ofEpochMilli(ms).atZone(zone).run { "%02d:%02d".format(java.util.Locale.ROOT, hour, minute) }
    return Night(hours(minutes), hours(((end - start) / MINUTE).toInt()), of(Stage.DEEP), of(Stage.REM), clock(start), clock(end))
}

/** The healthDays document (WATCH.md); null when there is nothing for that day. */
fun healthDay(day: LocalDate, weight: Weighing?, rhr: RestingHr?, night: Night? = null): Map<String, Any>? {
    if (weight == null && rhr == null && night == null) return null
    return buildMap {
        put("date", day.toString())
        weight?.let { put("weight", mapOf("kg" to it.kg, "at" to it.at, "app" to it.app)) }
        rhr?.let { put("rhr", mapOf("bpm" to it.bpm.toLong(), "minutes" to it.minutes.toLong())) }
        night?.let {
            put("sleep", buildMap {
                put("hours", it.hours); put("timeInBed", it.timeInBed)
                it.deep?.let { m -> put("deepSleep", m.toLong()) }
                it.rem?.let { m -> put("remSleep", m.toLong()) }
                put("bedtime", it.bedtime); put("wakeTime", it.wakeTime)
            })
        }
    }
}
