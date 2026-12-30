package kindee.phone

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.LocalContext
import androidx.glance.LocalSize
import androidx.glance.action.Action
import androidx.glance.action.ActionParameters
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.updateAll
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.width
import androidx.glance.material3.ColorProviders
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.text.SimpleDateFormat
import java.time.ZoneId
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kindee.core.Facts
import kindee.core.Glimpse
import kindee.core.WidgetView
import kindee.core.appDay
import kindee.core.formatThousands
import kindee.core.widgetView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow

/** The last reading of today, whoever read it. */
class TodayStore(context: Context, private val zone: ZoneId = ZoneId.systemDefault()) {
    private val prefs = context.getSharedPreferences("today", Context.MODE_PRIVATE)
    fun last() = Glimpse.parse(prefs.getString("last", null))
    /** `began`: before the first read, so that nothing sent later is taken to be in it. */
    fun save(f: Facts, began: Long) = prefs.edit { putString("last", Glimpse.of(f, began, zone).toText()) }
    fun isFresh(now: Long, maxAge: Long) = last()?.let { it.date == appDay(now, zone).toString() && now - it.at in 0 until maxAge } == true
    fun forget() = prefs.edit { clear() }
}

/** Today on the home screen. It draws what is stored on the phone; reading is WidgetWorker's. */
class KindeeWidget : GlanceAppWidget() {
    override val sizeMode = SizeMode.Exact

    override suspend fun provideGlance(context: Context, id: GlanceId) = provideContent {
        val drawing by drawings.collectAsState()
        WidgetContent(remember(drawing) { look(context) })
    }

    private fun look(context: Context): WidgetView {
        val signedIn = (context.applicationContext as? PhoneApp)?.uid != null
        return widgetView(signedIn, TodayStore(context).last(), Drinks(context).all(), System.currentTimeMillis(), ZoneId.systemDefault())
    }

    companion object {
        /** A widget drawn moments ago is still being composed, and only looks again when this changes. */
        private val drawings = MutableStateFlow(0)

        fun placed(context: Context) =
            AppWidgetManager.getInstance(context)?.getAppWidgetIds(ComponentName(context, WidgetReceiver::class.java))?.isNotEmpty() == true

        /** Never the reason that a sync or a drink fails. */
        suspend fun redraw(context: Context) {
            if (!placed(context)) return
            drawings.value++
            try {
                KindeeWidget().updateAll(context)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Kindee", "widget", e)
            }
        }
    }
}

class WidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget = KindeeWidget()

    /** The first one was placed. */
    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        WidgetWorker.read(context)
    }
}

class AddWater : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        if ((context.applicationContext as? PhoneApp)?.uid == null) return
        if (Drinks(context).tap(ML)) DrinkWorker.now(context)
        KindeeWidget.redraw(context)
    }

    companion object { const val ML = 250 }
}

class ReadAgain : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) = WidgetWorker.read(context)
}

/**
 * Opens a page of Kindee. A widget fires the very same intent on every tap, and Android would answer
 * the second one by showing the open Kindee on whatever page it is. This one is gone at once, and
 * KindeeActivity.at() makes a new intent each time.
 */
class WidgetOpenActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startActivity(KindeeActivity.at(this, intent.data?.schemeSpecificPart ?: "dashboard"))
        finish()
    }

    companion object {
        fun at(context: Context, page: String): Intent =
            Intent(context, WidgetOpenActivity::class.java).setData("page:$page".toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

class WidgetWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val maxAge = inputData.getLong(MAX_AGE, -1)
        val read = maxAge < 0 || (applicationContext as PhoneApp).readToday(maxAge)
        KindeeWidget.redraw(applicationContext)
        return if (read) Result.success() else Result.retry()
    }

    companion object {
        private const val MAX_AGE = "maxAge"

        private fun start(context: Context, name: String, maxAge: Long?, delayMinutes: Long = 0) {
            if (!KindeeWidget.placed(context)) return
            val work = OneTimeWorkRequestBuilder<WidgetWorker>().setInitialDelay(delayMinutes, TimeUnit.MINUTES)
            if (maxAge != null) work.setConstraints(online).setInputData(workDataOf(MAX_AGE to maxAge))
            WorkManager.getInstance(context).enqueueUniqueWork(name, ExistingWorkPolicy.REPLACE, work.build())
        }

        /** From the phone alone. */
        fun redraw(context: Context) = start(context, "widget-draw", maxAge = null)
        fun read(context: Context) = start(context, "widget-read", maxAge = 20_000)
        /** Kindee was opened, most likely to log something: look once that is probably done. */
        fun afterKindee(context: Context) = start(context, "widget-after", maxAge = 60_000, delayMinutes = 5)
    }
}

private val Colors = ColorProviders(light = Light, dark = Dark)

@Composable
internal fun WidgetContent(v: WidgetView) = GlanceTheme(Colors) {
    val context = LocalContext.current
    val c = GlanceTheme.colors
    Column(GlanceModifier.fillMaxSize().background(c.background).cornerRadius(24.dp).padding(horizontal = 14.dp, vertical = 10.dp)) {
        if (!v.signedIn) {
            Box(GlanceModifier.fillMaxSize().clickable(actionStartActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))), Alignment.Center) {
                Text("แตะเพื่อเข้าสู่ระบบกินดี", style = TextStyle(c.primary, 15.sp, FontWeight.Bold))
            }
            return@Column
        }
        val dashboard = GlanceModifier.clickable(actionStartActivity(WidgetOpenActivity.at(context, "dashboard")))
        // Left out where there is no room: first this line, then the goals under the numbers.
        val height = LocalSize.current.height
        val units = height >= 136.dp
        if (height >= 160.dp) Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(if (v.kcalLeft == null) "เปิดกินดีเพื่อดูเป้าวันนี้" else "กินดี วันนี้", dashboard.defaultWeight().padding(vertical = 4.dp), TextStyle(c.primary, 13.sp, FontWeight.Bold), maxLines = 1)
            Text(
                "↻ " + (v.at?.let { SimpleDateFormat("HH:mm", Locale.US).format(Date(it)) } ?: "อัปเดต"),
                GlanceModifier.clickable(actionRunCallback<ReadAgain>()).padding(start = 16.dp, top = 4.dp, bottom = 4.dp), TextStyle(c.onSurfaceVariant, 12.sp),
            )
        }
        Row(dashboard.fillMaxWidth().defaultWeight(), verticalAlignment = Alignment.CenterVertically) {
            val left = v.kcalLeft
            when {
                left == null -> Cell("กินแล้ว", v.kcal, "kcal", units)
                left >= 0 -> Cell("เหลือกินได้", left, "kcal", units)
                else -> Cell("เกินเป้า", -left, "kcal", units, c.error)
            }
            Cell("โปรตีน", v.protein, v.proGoal?.let { "/ $it g" } ?: "g", units)
            Cell("น้ำ", v.waterMl, v.waterGoalMl?.let { "/ ${formatThousands(it)} ml" } ?: "ml", units)
        }
        Spacer(GlanceModifier.height(if (units) 6.dp else 2.dp))
        Row(GlanceModifier.fillMaxWidth()) {
            Press("+${AddWater.ML} ml", c.surfaceVariant, c.onSurface, actionRunCallback<AddWater>())
            Spacer(GlanceModifier.width(8.dp))
            Press("ถ่ายอาหาร", c.primary, c.onPrimary, actionStartActivity(WidgetOpenActivity.at(context, "analyze")))
        }
    }
}

@Composable
private fun androidx.glance.layout.RowScope.Cell(title: String, value: Int?, unit: String, showUnit: Boolean, color: ColorProvider = GlanceTheme.colors.onBackground) =
    Column(GlanceModifier.defaultWeight()) {
        val small = TextStyle(GlanceTheme.colors.onSurfaceVariant, 11.sp)
        Text(title, style = small, maxLines = 1)
        Text(value?.let(::formatThousands) ?: "–", style = TextStyle(color, 20.sp, FontWeight.Bold), maxLines = 1)
        if (showUnit) Text(unit, style = small, maxLines = 1)
    }

@Composable
private fun androidx.glance.layout.RowScope.Press(text: String, back: ColorProvider, front: ColorProvider, action: Action) =
    Box(GlanceModifier.defaultWeight().height(44.dp).cornerRadius(22.dp).background(back).clickable(action), Alignment.Center) {
        Text(text, style = TextStyle(front, 14.sp, FontWeight.Bold), maxLines = 1)
    }
