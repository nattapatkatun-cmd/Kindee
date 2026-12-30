package kindee.phone

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.time.ZoneId
import java.util.UUID
import kindee.core.OwnDrink
import kindee.core.WaterEvent
import kindee.core.appDay
import org.json.JSONObject

/**
 * Water logged from a reminder's buttons or the widget. Kept here until the server has it, each under a
 * key of its own so that logging one never disturbs the sending of another, and then for the widget
 * until a day later.
 */
class Drinks(context: Context, private val zone: ZoneId = ZoneId.systemDefault()) {
    private val prefs = context.getSharedPreferences("drinks", Context.MODE_PRIVATE)

    /** One reminder logs one drink, however often its buttons are pressed: `notice` is that reminder. */
    fun add(ml: Int, notice: String, now: Long = System.currentTimeMillis()): Boolean {
        if (prefs.getString("notice", null) == notice) return false
        save(ml, now) { putString("notice", notice) }
        return true
    }

    /** From the widget, where every tap is a drink, but not both halves of an accidental double tap. */
    fun tap(ml: Int, now: Long = System.currentTimeMillis()): Boolean {
        if (now - prefs.getLong("tap", 0) in 0 until DOUBLE_TAP) return false
        save(ml, now) { putLong("tap", now) }
        return true
    }

    private fun save(ml: Int, now: Long, more: SharedPreferences.Editor.() -> Unit) {
        // The moment of the tap decides the day, not the reminder's, which may be from yesterday.
        val e = WaterEvent.drink(ml, now, UUID.randomUUID().toString().take(6), appDay(now, zone).toString(), "phone")
        prefs.edit(commit = true) { more(); putString(DRINK + e.id, JSONObject(e.toDoc()).toString()) }
    }

    fun waiting(): List<WaterEvent> = all().filter { it.sentAt == null }.map { it.event }

    /** Waiting or sent, for the widget. */
    fun all(): List<OwnDrink> = prefs.all.filterKeys { it.startsWith(DRINK) }.values.mapNotNull { text ->
        JSONObject(text as String).let { o ->
            WaterEvent.fromDoc(o.keys().asSequence().associateWith(o::get))?.let { OwnDrink(it, o.optLong(SENT).takeIf { t -> t > 0 }) }
        }
    }.sortedBy { it.event.at }

    /** `upload` returns once the server has it. Sending one twice is harmless: it is the same document. */
    suspend fun send(now: () -> Long = System::currentTimeMillis, upload: suspend (WaterEvent) -> Unit) {
        waiting().forEach { e ->
            upload(e)
            prefs.edit { putString(DRINK + e.id, JSONObject(e.toDoc()).put(SENT, now()).toString()) }
        }
        val old = all().filter { it.sentAt != null && it.event.at < now() - 24 * 60 * 60 * 1000L }
        if (old.isNotEmpty()) prefs.edit { old.forEach { remove(DRINK + it.event.id) } }
    }

    /** For a new account. */
    fun forget() = prefs.edit { clear() }

    private companion object {
        const val DRINK = "drink:"
        const val SENT = "sentAt"
        const val DOUBLE_TAP = 1000L
    }
}

class WaterReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        context.getSystemService(NotificationManager::class.java).cancel(intent.getIntExtra("id", 0))
        val ml = intent.getIntExtra("ml", 0).takeIf { it in AMOUNTS } ?: return
        if (Drinks(context).add(ml, intent.getStringExtra("notice") ?: return)) {
            DrinkWorker.now(context)
            WidgetWorker.redraw(context)
        }
    }

    companion object {
        val AMOUNTS = listOf(250, 500)

        fun buttons(context: Context, id: Int): List<Pair<Int, PendingIntent>> {
            val notice = UUID.randomUUID().toString()
            return AMOUNTS.map { ml ->
                val tap = Intent(context, WaterReceiver::class.java).putExtra("ml", ml).putExtra("id", id).putExtra("notice", notice)
                ml to PendingIntent.getBroadcast(context, ml, tap, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            }
        }
    }
}

/** Runs as soon as there is a connection, also after a restart. */
class DrinkWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val sent = (applicationContext as PhoneApp).sendDrinks()
        KindeeWidget.redraw(applicationContext)
        return if (sent) Result.success() else Result.retry()
    }

    companion object {
        fun now(context: Context) {
            val work = OneTimeWorkRequestBuilder<DrinkWorker>().setConstraints(online)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST).build()
            // Replace: a run already under way may have missed this drink.
            WorkManager.getInstance(context).enqueueUniqueWork("drinks", ExistingWorkPolicy.REPLACE, work)
        }
    }
}
