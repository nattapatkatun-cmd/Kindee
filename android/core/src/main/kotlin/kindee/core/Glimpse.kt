package kindee.core

import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/** Today as last read from the server, kept for the home screen widget. `at` is when the reading began. */
@Serializable
data class Glimpse(
    val date: String, val at: Long, val kcal: Double, val protein: Double, val waterMl: Int, val waterGoalMl: Int?,
    val calGoal: Int?, val proGoal: Int?, val drinks: Set<String> = emptySet(),
) {
    fun toText(): String = json.encodeToString(this)

    companion object {
        fun of(f: Facts, now: Long, zone: ZoneId): Glimpse {
            val today = appDay(now, zone).toString()
            // Only the web app knows a day's goal, and only once it was opened that day. Never yesterday's.
            val plan = f.plan?.takeIf { it.date == today }
            return Glimpse(
                today, now, f.meals.sumOf { it.kcal }, f.meals.sumOf { it.protein }, f.waterMl, f.waterGoalMl,
                plan?.cal?.takeIf { it > 0 }, plan?.pro?.takeIf { it > 0 }, f.waterIds,
            )
        }

        fun parse(text: String?): Glimpse? = text?.let { runCatching { json.decodeFromString<Glimpse>(it) }.getOrNull() }
    }
}

/** A drink logged on this phone; `sentAt` is null until the server has it. */
data class OwnDrink(val event: WaterEvent, val sentAt: Long?)

/** What the widget shows. Null = not known, which is never shown as 0. */
data class WidgetView(
    val signedIn: Boolean, val kcal: Int? = null, val kcalLeft: Int? = null, val protein: Int? = null, val proGoal: Int? = null,
    val waterMl: Int? = null, val waterGoalMl: Int? = null, val at: Long? = null,
)

fun widgetView(signedIn: Boolean, last: Glimpse?, own: List<OwnDrink>, now: Long, zone: ZoneId): WidgetView {
    if (!signedIn) return WidgetView(false)
    val today: LocalDate = appDay(now, zone)
    val g = last?.takeIf { it.date == today.toString() }
    // Drinks the reading cannot have seen. One sent before it and missing from it was deleted elsewhere.
    val more = own.filter { d ->
        d.event.date == today.toString() && (g == null || (d.event.id !in g.drinks && (d.sentAt == null || d.sentAt >= g.at)))
    }.sumOf { it.event.ml }
    return WidgetView(
        true, g?.kcal?.roundToInt(), g?.calGoal?.let { (it - g.kcal).roundToInt() }, g?.protein?.roundToInt(), g?.proGoal,
        if (g == null) more.takeIf { it > 0 } else g.waterMl + more, g?.waterGoalMl, g?.at,
    )
}
