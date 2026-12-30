package kindee.phone

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.edit
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.time.ZoneId
import java.util.UUID
import kindee.core.WaterEvent
import kindee.core.appDay
import org.json.JSONObject

/**
 * Water logged from a reminder's buttons. Kept here until the server has it, each under a key of its
 * own so that logging one never disturbs the sending of another.
 */
class Drinks(context: Context, private val zone: ZoneId = ZoneId.systemDefault()) {
    private val prefs = context.getSharedPreferences("drinks", Context.MODE_PRIVATE)

    /** One reminder logs one drink, however often its buttons are pressed: `notice` is that reminder. */
    fun add(ml: Int, notice: String, now: Long = System.currentTimeMillis()): Boolean {
        if (prefs.getString("notice", null) == notice) return false
        // The moment of the tap decides the day, not the reminder's, which may be from yesterday.
        val e = WaterEvent.drink(ml, now, UUID.randomUUID().toString().take(6), appDay(now, zone).toString(), "phone")
        prefs.edit(commit = true) { putString("notice", notice); putString(DRINK + e.id, JSONObject(e.toDoc()).toString()) }
        return true
    }

    fun waiting(): List<WaterEvent> = prefs.all.filterKeys { it.startsWith(DRINK) }.values.mapNotNull { text ->
        JSONObject(text as String).let { o -> WaterEvent.fromDoc(o.keys().asSequence().associateWith(o::get)) }
    }.sortedBy { it.at }

    /** `upload` returns once the server has it. Sending one twice is harmless: it is the same document. */
    suspend fun send(upload: suspend (WaterEvent) -> Unit) = waiting().forEach { e ->
        upload(e)
        prefs.edit { remove(DRINK + e.id) }
    }

    /** For a new account. */
    fun forget() = prefs.edit { clear() }

    private companion object { const val DRINK = "drink:" }
}

class WaterReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        context.getSystemService(NotificationManager::class.java).cancel(intent.getIntExtra("id", 0))
        val ml = intent.getIntExtra("ml", 0).takeIf { it in AMOUNTS } ?: return
        if (Drinks(context).add(ml, intent.getStringExtra("notice") ?: return)) DrinkWorker.now(context)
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
    override suspend fun doWork() = if ((applicationContext as PhoneApp).sendDrinks()) Result.success() else Result.retry()

    companion object {
        fun now(context: Context) {
            val work = OneTimeWorkRequestBuilder<DrinkWorker>().setConstraints(online)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST).build()
            // Replace: a run already under way may have missed this drink.
            WorkManager.getInstance(context).enqueueUniqueWork("drinks", ExistingWorkPolicy.REPLACE, work)
        }
    }
}
