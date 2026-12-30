package kindee.phone

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.time.LocalDate
import java.time.ZoneId
import kindee.core.Facts
import kindee.core.Notice
import kindee.core.Reminders
import kindee.core.Rule
import kindee.core.appDay
import kindee.core.page
import kindee.core.parseNotifyPlan
import org.json.JSONObject

data class ReminderSetting(val rule: Rule, val on: Boolean, val minute: Int?)

/** The user's choices, and what was already said. When to say what is core/Reminders.kt. */
class Alerts(private val context: Context, private val zone: ZoneId = ZoneId.systemDefault()) {
    private val choices = context.getSharedPreferences("reminders", Context.MODE_PRIVATE)
    private val state = context.getSharedPreferences("reminders-state", Context.MODE_PRIVATE)
    private val manager = context.getSystemService(NotificationManager::class.java)

    fun allowed() = manager.areNotificationsEnabled()
    fun settings() = Rule.entries.map { ReminderSetting(it, choices.getBoolean(it.name, it.on), it.minute?.let { m -> choices.getInt("${it.name}@", m) }) }
    fun turn(rule: Rule, on: Boolean) { choices.edit { putBoolean(rule.name, on) }; arm() }
    fun move(rule: Rule, minute: Int) { choices.edit { putInt("${rule.name}@", minute) }; arm() }
    fun isOn(rule: Rule) = settings().first { it.rule == rule }.on

    private fun reminders() = settings().filter { it.on }.let { on ->
        Reminders(on.map { it.rule }.toSet(), on.mapNotNull { s -> s.minute?.let { s.rule to it } }.toMap(), zone)
    }

    /** For a new account. The choices belong to the phone and stay. */
    fun forget() {
        state.edit { clear() }
        manager.cancelAll()
        context.getSystemService(AlarmManager::class.java).cancel(alarm())
    }

    /** `onFacts` gets what was read, so that the widget need not read it again. */
    suspend fun check(cloud: Cloud, now: Long = System.currentTimeMillis(), steps: suspend () -> Pair<Int, Int>? = { null }, onFacts: suspend (Facts) -> Unit = {}) {
        if (!allowed() || settings().none { it.on }) return
        val planText = cloud.setting("notifyPlan")
        state.edit { putString("plan", planText) }
        arm(now)   // before the rest, which may fail
        val facts = loadFacts(cloud, parseNotifyPlan(planText), now, if (isOn(Rule.STEPS)) steps() else null, zone)
        onFacts(facts)
        val today = appDay(now, zone)
        val said = JSONObject(state.getString("sent", null) ?: "{}").let { o -> o.keys().asSequence().associateWith { LocalDate.parse(o.getString(it)) } }
        val due = reminders().due(now, facts, said)
        if (due.isEmpty()) return
        due.forEach(::show)
        val sent = said.filterValues { it >= today.minusDays(30) } + due.associate { it.key to today }
        state.edit { putString("sent", JSONObject(sent.mapValues { it.value.toString() }).toString()) }
    }

    /** Inexact on purpose: minutes do not matter here, and exact alarms need one more permission. */
    fun arm(now: Long = System.currentTimeMillis()) {
        val at = reminders().next(now, parseNotifyPlan(state.getString("plan", null)))
        val alarms = context.getSystemService(AlarmManager::class.java)
        if (at == Long.MAX_VALUE) alarms.cancel(alarm()) else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, alarm())
    }

    private fun alarm() = PendingIntent.getBroadcast(
        context, 0, Intent(context, ReminderReceiver::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun show(n: Notice) = post(n.rule.ordinal + 1, REMINDERS, n.title, n.text, n.rule.page) {
        if (n.rule == Rule.WATER) WaterReceiver.buttons(context, n.rule.ordinal + 1).forEach { (ml, tap) -> addAction(0, "+$ml ml", tap) }
    }

    fun showUpdate(version: String) = post(100, "updates" to "เวอร์ชันใหม่", "กินดีมีเวอร์ชันใหม่ $version", "แตะเพื่ออัปเดต", page = null)

    /** The user asked for it, so it is not one of the day's reminders and nothing is remembered. */
    fun showTest() = post(101, REMINDERS, "ทดสอบแจ้งเตือน", "ถ้าเห็นข้อความนี้ การเตือนจากกินดีใช้งานได้", "dashboard")

    /** `page` is a page of Kindee (Rule.page), or null for this app's own screen. */
    private fun post(id: Int, channelOf: Pair<String, String>, title: String, text: String, page: String?, more: NotificationCompat.Builder.() -> Unit = {}) {
        val (channel, channelName) = channelOf
        manager.createNotificationChannel(NotificationChannel(channel, channelName, NotificationManager.IMPORTANCE_DEFAULT))
        val open = if (page == null) Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) else KindeeActivity.at(context, page)
        manager.notify(id, NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title).setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(context, if (page == null) 1 else 0, open, PendingIntent.FLAG_IMMUTABLE))
            .apply(more)
            .build())
    }

    private companion object { val REMINDERS = "reminders" to "เตือนจากกินดี" }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = ReminderWorker.now(context)
}

class ReminderWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as PhoneApp
        app.sendDrinks()   // first, so that they count. It has a worker of its own to try again.
        val reminded = app.remind()
        KindeeWidget.redraw(app)
        return if (reminded) Result.success() else Result.retry()
    }

    companion object {
        /** Expedited, or a sleeping phone would run it hours later. */
        fun now(context: Context) {
            val work = OneTimeWorkRequestBuilder<ReminderWorker>().setConstraints(online)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST).build()
            WorkManager.getInstance(context).enqueueUniqueWork("remind", ExistingWorkPolicy.REPLACE, work)
        }
    }
}
