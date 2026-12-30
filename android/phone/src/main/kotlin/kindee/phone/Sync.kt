package kindee.phone

import android.content.Context
import androidx.core.content.edit
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kindee.core.Reading
import kindee.core.SleepSession
import kindee.core.Vitals
import kindee.core.Weighing
import kindee.core.appDay
import kindee.core.firstWeighings
import kindee.core.healthDay
import kindee.core.nightOf
import kindee.core.restingHr
import kindee.core.vitalsOf
import org.json.JSONObject

/** What the last sync saw, for the screen. */
data class Report(
    val at: Long = 0,
    val scales: List<String> = emptyList(),
    val scale: String? = null,
    val kg: Double? = null, val kgDate: String? = null,
    val bpm: Int? = null, val bpmDate: String? = null,
    val sleep: Double? = null, val sleepDate: String? = null,
    val error: String? = null,
    val oxygen: Double? = null, val oxygenDate: String? = null,
    val vo2Max: Double? = null, val vo2MaxDate: String? = null,
    val skin: Double? = null, val skinDate: String? = null,
)

/**
 * Copies Health Connect into healthDays/{date}. Which value to use (a typed weight wins, odd jumps
 * are asked about) is the web app's decision; this side only measures and uploads.
 * `upload` returns once the server has the document, and throws when it cannot.
 */
class Sync(
    context: Context,
    private val source: HealthSource,
    private val upload: suspend (date: String, doc: Map<String, Any>) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    private val prefs = context.getSharedPreferences("sync", Context.MODE_PRIVATE)

    var scale: String?
        get() = prefs.getString("scale", null)
        set(value) = prefs.edit { putString("scale", value) }

    fun report(): Report = JSONObject(prefs.getString("report", null) ?: "{}").run {
        fun text(k: String) = optString(k).ifEmpty { null }
        fun number(k: String) = optDouble(k).takeIf { !it.isNaN() }
        Report(
            optLong("at"), optJSONArray("scales")?.let { a -> List(a.length()) { a.getString(it) } }.orEmpty(), scale,
            optDouble("kg").takeIf { !it.isNaN() }, text("kgDate"), optInt("bpm").takeIf { it > 0 }, text("bpmDate"),
            optDouble("sleep").takeIf { !it.isNaN() }, text("sleepDate"), text("error"),
            number("oxygen"), text("oxygenDate"), number("vo2Max"), text("vo2MaxDate"), number("skin"), text("skinDate"),
        )
    }

    /** For a new account: what was sent before went to another one. */
    fun forget() = prefs.edit { clear() }

    suspend fun run() {
        val granted = source.granted()
        val today = appDay(now(), zone)
        // Health Connect gives 30 days back from the day access was granted. After that a few days
        // are enough (the scale or the watch may deliver late), until the access or the scale changes.
        fun reading() = "2|" + granted.filter { it in HEART || it in VITALS || it == WEIGHT }.sorted().joinToString() + "|" + scale
        val before = reading()
        val all = prefs.getString("done", null) != before
        val first = today.minusDays(if (all) 29 else 3)
        val end = Instant.ofEpochMilli(now())

        val weighings = if (WEIGHT in granted) source.weighings(dayStart(first), end) else emptyList()
        val old = report()
        val scales = (old.scales + weighings.map { it.app }).distinct()
        if (scale == null) pickScale(scales)?.let { picked -> prefs.edit { putString("scale", picked) } }
        val weights = scale?.let { firstWeighings(weighings, it, zone) }.orEmpty()

        // An extra that cannot be read must not hold back the weight and the sleep.
        var missed = false
        suspend fun extra(permission: String, read: suspend (Instant, Instant) -> List<Reading>): List<Reading> {
            if (permission !in granted) return emptyList()
            return try { read(dayStart(first).minus(Duration.ofHours(10)), end) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { missed = true; emptyList() }
        }
        val oxygen = extra(OXYGEN, source::oxygen)
        val vo2Max = extra(VO2_MAX, source::vo2Max)
        val skin = extra(SKIN, source::skin)
        var latest = old

        var bpm = old.bpm to old.bpmDate
        var slept = old.sleep to old.sleepDate
        val heart = granted.containsAll(HEART)
        generateSequence(first) { it.plusDays(1) }.takeWhile { it <= today }.forEach { day ->
            val sleep = if (heart) sleepBefore(day, end) else emptyList()
            val night = nightOf(day, sleep, zone)
            night?.let { slept = it.hours to day.toString() }
            // Finished days only: a morning's value runs higher than a whole day's, and would look
            // like a raised resting heart rate next to the days before it.
            val rhr = if (day < today && heart) resting(day, end, sleep) else null
            rhr?.let { bpm = it.bpm to day.toString() }
            val vitals = vitalsOf(day, oxygen, vo2Max, skin, sleep.map { it.span }, zone)
            vitals.oxygen?.let { latest = latest.copy(oxygen = it.avg, oxygenDate = day.toString()) }
            vitals.vo2Max?.let { latest = latest.copy(vo2Max = it, vo2MaxDate = day.toString()) }
            vitals.skinDelta?.let { latest = latest.copy(skin = it, skinDate = day.toString()) }
            healthDay(day, weights[day], rhr, night, vitals)?.let { send(day.toString(), it) }
        }
        val kg: Pair<LocalDate, Weighing>? = weights.maxByOrNull { it.key }?.toPair()
        save(latest.copy(
            at = now(), scales = scales, error = null, bpm = bpm.first, bpmDate = bpm.second, sleep = slept.first, sleepDate = slept.second,
            kg = kg?.second?.kg ?: old.kg, kgDate = kg?.first?.toString() ?: old.kgDate,
        ))
        // A scale found while reading only a few days still has its older days to come.
        prefs.edit { if (!missed) putString("done", if (all) reading() else before) }
    }

    fun failed(message: String) = save(report().copy(error = message))

    /** From the noon before, so the night and the naps of the day are in it. */
    private suspend fun sleepBefore(day: LocalDate, end: Instant): List<SleepSession> {
        val from = day.minusDays(1).atTime(LocalTime.NOON).atZone(zone).toInstant()
        return source.sleep(from, minOf(day.atTime(22, 0).atZone(zone).toInstant(), end))
    }

    private suspend fun resting(day: LocalDate, end: Instant, sleep: List<SleepSession>): kindee.core.RestingHr? {
        val from = dayStart(day)
        val to = minOf(day.atTime(22, 0).atZone(zone).toInstant(), end)
        if (from >= to) return null
        if (sleep.isEmpty()) return null
        return restingHr(day, source.heart(from, to), sleep.map { it.span }, source.exercise(from, to), zone)
    }

    /** Only what changed since it was last sent. */
    private suspend fun send(date: String, doc: Map<String, Any>) {
        val text = JSONObject(doc).toString()
        if (prefs.getString("sent:$date", null) == text) return
        upload(date, doc)
        prefs.edit { putString("sent:$date", text) }
    }

    private fun save(r: Report) = prefs.edit {
        putString("report", JSONObject(mapOf(
            "at" to r.at, "scales" to org.json.JSONArray(r.scales), "kg" to r.kg, "kgDate" to r.kgDate,
            "bpm" to r.bpm, "bpmDate" to r.bpmDate, "sleep" to r.sleep, "sleepDate" to r.sleepDate, "error" to r.error,
            "oxygen" to r.oxygen, "oxygenDate" to r.oxygenDate, "vo2Max" to r.vo2Max, "vo2MaxDate" to r.vo2MaxDate, "skin" to r.skin, "skinDate" to r.skinDate,
        ).filterValues { it != null }).toString())
    }

    private fun dayStart(day: LocalDate): Instant = day.atTime(4, 0).atZone(zone).toInstant()

    companion object {
        /** arboleaf is the scale in use; any other is chosen on the screen, never guessed. */
        fun pickScale(apps: List<String>): String? = apps.singleOrNull { "arboleaf" in it.lowercase() }
    }
}
