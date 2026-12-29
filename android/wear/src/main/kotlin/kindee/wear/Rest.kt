package kindee.wear

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import androidx.wear.ongoing.OngoingActivity
import androidx.wear.ongoing.Status

private fun openApp(context: Context) = PendingIntent.getActivity(
    context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
)

/** An alarm-clock alarm: the system delivers it on time even with the screen off or the app closed. */
object RestAlarm {
    private fun intent(context: Context) = PendingIntent.getBroadcast(
        context, 0, Intent(context, RestReceiver::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun set(context: Context, at: Long) {
        val alarms = context.getSystemService(AlarmManager::class.java)
        Notifications.cancelRestOver(context)
        if (at <= System.currentTimeMillis()) return alarms.cancel(intent(context))
        alarms.setAlarmClock(AlarmManager.AlarmClockInfo(at, openApp(context)), intent(context))
    }
}

class RestReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // Usage "alarm" is what lets an app that is not on screen vibrate.
        context.getSystemService(VibratorManager::class.java).defaultVibrator.vibrate(
            VibrationEffect.createWaveform(longArrayOf(0, 400, 200, 400, 200, 600), -1),
            VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM),
        )
        if (!MainActivity.visible) Notifications.showRestOver(context)
    }
}

object Notifications {
    private const val WORKOUT = "workout"
    private const val REST = "rest"
    private const val WORKOUT_ID = 1
    private const val REST_ID = 2

    private fun manager(context: Context) = context.getSystemService(NotificationManager::class.java)

    fun createChannels(context: Context) {
        manager(context).createNotificationChannels(
            listOf(
                NotificationChannel(WORKOUT, "กำลังยกเวท", NotificationManager.IMPORTANCE_LOW),
                // RestReceiver does the vibrating.
                NotificationChannel(REST, "หมดเวลาพัก", NotificationManager.IMPORTANCE_HIGH).apply { enableVibration(false) },
            ),
        )
    }

    /** Shows the workout on the watch face and in recents, so it is one tap to get back to it. */
    fun showWorkout(context: Context, sets: Int) {
        val touch = openApp(context)
        val builder = NotificationCompat.Builder(context, WORKOUT)
            .setSmallIcon(R.drawable.ic_workout)
            .setContentTitle("กำลังยกเวท")
            .setContentText("$sets เซ็ต")
            .setCategory(NotificationCompat.CATEGORY_WORKOUT)
            .setContentIntent(touch)
            .setOngoing(true)
        OngoingActivity.Builder(context.applicationContext, WORKOUT_ID, builder)
            .setStaticIcon(R.drawable.ic_workout)
            .setTouchIntent(touch)
            .setStatus(Status.Builder().addTemplate("ยกเวท $sets เซ็ต").build())
            .build()
            .apply(context.applicationContext)
        manager(context).notify(WORKOUT_ID, builder.build())
    }

    fun hideWorkout(context: Context) = manager(context).cancel(WORKOUT_ID)

    fun showRestOver(context: Context) = manager(context).notify(
        REST_ID,
        NotificationCompat.Builder(context, REST)
            .setSmallIcon(R.drawable.ic_workout)
            .setContentTitle("หมดเวลาพัก")
            .setContentText("เริ่มเซ็ตถัดไปได้เลย")
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setContentIntent(openApp(context))
            .setAutoCancel(true)
            .build(),
    )

    fun cancelRestOver(context: Context) = manager(context).cancel(REST_ID)
}
