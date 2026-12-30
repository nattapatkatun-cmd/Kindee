package kindee.phone

import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Source
import java.time.LocalDate
import java.time.ZoneId
import kindee.core.Facts
import kindee.core.LoggedMeal
import kindee.core.NotifyPlan
import kindee.core.WatchPlan
import kindee.core.appDay
import kindee.core.dow
import kindee.core.minuteOfDay
import kindee.core.parsePlan
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.tasks.await
import org.json.JSONObject

/** The user's own documents, always from the server: an old copy would remind of things already done. */
interface Cloud {
    /** The text of settings/{key}. */
    suspend fun setting(key: String): String?
    suspend fun all(collection: String, sinceDate: String? = null): List<Map<String, Any?>>
}

class FirestoreCloud(private val uid: String) : Cloud {
    private fun path(name: String) = FirebaseFirestore.getInstance().collection("users/$uid/$name")
    override suspend fun setting(key: String) = path("settings").document(key).get(Source.SERVER).await().getString("v")
    override suspend fun all(collection: String, sinceDate: String?): List<Map<String, Any?>> {
        val c = path(collection)
        return (if (sinceDate == null) c else c.whereGreaterThanOrEqualTo("date", sinceDate)).get(Source.SERVER).await().documents.mapNotNull { it.data }
    }
}

private fun Any?.num(): Double? = (this as? Number)?.toDouble() ?: (this as? String)?.toDoubleOrNull()

/** What was eaten and drunk today: all the widget needs, and the start of what the reminders do. */
suspend fun loadEaten(cloud: Cloud, plan: NotifyPlan?, now: Long, zone: ZoneId): Pair<Facts, WatchPlan?> = coroutineScope {
    val today = appDay(now, zone)
    val date = today.toString()
    fun rows(name: String) = async { cloud.all(name, date).filter { it["date"] == date } }
    val meals = rows("meals")
    val water = rows("waterEvents")
    val watchPlan = async { parsePlan(cloud.setting("watchPlan")) }
    val oldWater = async { cloud.setting("waterLog") }
    Facts(
        plan = plan,
        waterMl = water.await().sumOf { it["ml"].num() ?: 0.0 }.toInt() +
            (oldWater.await()?.let { runCatching { JSONObject(it).optInt(date) }.getOrNull() } ?: 0),
        waterGoalMl = watchPlan.await()?.waterGoalMl,
        waterIds = water.await().mapNotNull { it["id"] as? String }.toSet(),
        meals = meals.await().map { m ->
            // The id is the moment of logging; a meal moved here from another day has no known time.
            val at = m["id"].num()?.toLong()?.takeIf { appDay(it, zone) == today }
            LoggedMeal(minuteOfDay(at ?: now, zone), m["calories"].num() ?: 0.0, m["protein"].num() ?: 0.0)
        },
    ) to watchPlan.await()
}

/** Everything the reminders look at. `steps` is today's count and a usual day's. */
suspend fun loadFacts(cloud: Cloud, plan: NotifyPlan?, now: Long, steps: Pair<Int, Int>?, zone: ZoneId): Facts = coroutineScope {
    val today = appDay(now, zone)
    val date = today.toString()
    fun rows(name: String) = async { cloud.all(name, date).filter { it["date"] == date } }
    val eaten = async { loadEaten(cloud, plan, now, zone) }
    val weights = rows("weightLog")
    val nights = rows("sleepLog")
    val lifted = rows("strengthLog")
    val onWatch = async { cloud.all("watchSessions") }
    val health = async { cloud.all("healthDays", today.minusDays(28).toString()) }

    val days = health.await().mapNotNull { d -> runCatching { LocalDate.parse(d["date"] as String) }.getOrNull()?.let { it to d } }.toMap()
    fun part(day: LocalDate, name: String) = days[day]?.get(name) as? Map<*, *>
    val night = nights.await().firstOrNull()
    val score = night?.get("sleepScore").num()?.toInt()
    val (facts, watchPlan) = eaten.await()
    facts.copy(
        weighed = weights.await().isNotEmpty() || part(today, "weight") != null,
        workout = watchPlan?.days?.firstOrNull { it.dow == today.dow() }?.takeIf { it.exercises.isNotEmpty() }?.theme,
        trained = lifted.await().isNotEmpty() || onWatch.await().any { s -> s["startedAt"].num()?.let { appDay(it.toLong(), zone) == today } == true },
        // The same bands as the web app's recovery badge.
        recovery = score?.let { if (it >= 70) "Optimal" else if (it >= 40) "Moderate" else "Poor" },
        sleepScore = score,
        nightHours = night?.get("hours").num() ?: part(today, "sleep")?.get("hours").num(),
        rhr = days.keys.mapNotNull { d -> part(d, "rhr")?.get("bpm").num()?.let { d to it.toInt() } }.toMap(),
        steps = steps?.first, usualSteps = steps?.second,
        lastData = days.filterValues { d -> listOf("weight", "rhr", "sleep").any { d[it] != null } }.keys.maxOrNull(),
    )
}
