package kindee.phone

import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.glance.GlanceId
import androidx.glance.appwidget.ExperimentalGlanceRemoteViewsApi
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.compose
import androidx.glance.appwidget.provideContent
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import kindee.core.Facts
import kindee.core.LoggedMeal
import kindee.core.NotifyPlan
import kindee.core.WidgetView
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w400dp-h880dp-night-420dpi", application = Application::class)
@OptIn(ExperimentalGlanceRemoteViewsApi::class)
class WidgetTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val bkk = ZoneId.of("Asia/Bangkok")
    private fun at(d: Int, h: Int, m: Int = 0) = LocalDateTime.of(2026, 12, d, h, m).atZone(bkk).toInstant().toEpochMilli()

    /** Draws the widget as a launcher would, saves the picture, and returns its texts. */
    private fun texts(name: String, v: WidgetView, w: Int = 340, h: Int = 160): List<String> {
        val widget = object : GlanceAppWidget() {
            override val sizeMode = SizeMode.Exact
            override suspend fun provideGlance(context: Context, id: GlanceId) = provideContent { WidgetContent(v) }
        }
        val remote = runBlocking { widget.compose(app, size = DpSize(w.dp, h.dp)) }
        val scale = app.resources.displayMetrics.density
        val frame = FrameLayout(app)
        frame.addView(remote.apply(app, frame))
        fun px(dp: Int) = View.MeasureSpec.makeMeasureSpec((dp * scale).toInt(), View.MeasureSpec.EXACTLY)
        frame.measure(px(w), px(h))
        frame.layout(0, 0, frame.measuredWidth, frame.measuredHeight)
        val out = Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888)
        frame.draw(Canvas(out))
        File("build/screens").apply { mkdirs() }.resolve("$name.png").outputStream().use { out.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val found = mutableListOf<String>()
        fun walk(x: View) {
            if (x is TextView && x.text.isNotEmpty()) {
                found += x.text.toString()
                assertTrue("cut off: ${x.text}", x.layout.let { l -> (0 until l.lineCount).all { l.getEllipsisCount(it) == 0 } } && x.layout.height <= x.height)
            }
            if (x is ViewGroup) (0 until x.childCount).forEach { walk(x.getChildAt(it)) }
        }
        walk(frame)
        return found
    }

    private val full = WidgetView(true, 1031, 1970, 171, 180, 1250, 2700, at(28, 13))

    @Test fun showsWhatIsLeftOfToday() {
        val t = texts("7-widget", full)
        assertTrue(t.toString(), t.containsAll(listOf("เหลือกินได้", "1,970", "171", "/ 180 g", "1,250", "/ 2,700 ml", "+250 ml", "ถ่ายอาหาร")))
        assertTrue("เกินเป้า" in texts("8-widget-over", full.copy(kcalLeft = -150)))
    }

    @Config(qualifiers = "w360dp-h780dp-notnight-420dpi")
    @Test fun fitsTheSmallestSizeInLight() {
        val t = texts("9-widget-small", full, 250, 110)
        assertTrue(t.toString(), "1,970" in t && "+250 ml" in t && "กินดี วันนี้" !in t)
        listOf(135, 136, 159, 160).forEach { texts("9-widget-$it", full, 250, it) }
    }

    @Test fun withoutTodaysGoalItSaysSoAndGuessesNothing() {
        val t = texts("10-widget-nogoal", full.copy(kcalLeft = null, proGoal = null))
        assertTrue(t.toString(), t.containsAll(listOf("เปิดกินดีเพื่อดูเป้าวันนี้", "กินแล้ว", "1,031")) && t.none { it.startsWith("/ 1") || it == "เหลือกินได้" })
        assertEquals("unknown is not 0", 3, texts("11-widget-unknown", WidgetView(true)).count { it == "–" })
        assertEquals(listOf("แตะเพื่อเข้าสู่ระบบกินดี"), texts("12-widget-signin", WidgetView(false)))
    }

    @Test fun readsOnlyWhatItShowsAndOnlyWhenItIsOld() = runBlocking {
        val asked = mutableListOf<String>()
        val cloud = object : Cloud {
            override suspend fun setting(key: String): String? { asked += key; return if (key == "waterLog") """{"2026-12-28":300}""" else null }
            override suspend fun all(collection: String, sinceDate: String?): List<Map<String, Any?>> {
                asked += "$collection since $sinceDate"
                return if (collection == "meals") listOf(mapOf("id" to at(28, 8), "date" to "2026-12-28", "calories" to 500L, "protein" to 30L))
                else listOf(mapOf("id" to "a", "date" to "2026-12-28", "ml" to 250L))
            }
        }
        val facts = loadEaten(cloud, NotifyPlan(1, "2026-12-28", 2000, 140), at(28, 13), bkk).first
        assertEquals(setOf("watchPlan", "waterLog", "meals since 2026-12-28", "waterEvents since 2026-12-28"), asked.toSet())
        val store = TodayStore(app, bkk)
        assertFalse(store.isFresh(at(28, 13), 60_000))
        store.save(facts, at(28, 13))
        assertEquals(listOf<Any?>(500.0, 550, setOf("a"), 2000), store.last()!!.let { listOf(it.kcal, it.waterMl, it.drinks, it.calGoal) })
        assertTrue(store.isFresh(at(28, 13) + 59_000, 60_000))
        assertFalse(store.isFresh(at(28, 13) + 61_000, 60_000))
        store.save(Facts(meals = listOf(LoggedMeal(0, 1.0, 1.0))), at(29, 3, 59))
        assertFalse("a new day", store.isFresh(at(29, 4), 600_000))
    }

    @Test fun theRemindersReadingIsHandedOn() = runBlocking {
        shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).setNotificationsEnabled(true)
        val cloud = object : Cloud {
            override suspend fun setting(key: String): String? = null
            override suspend fun all(collection: String, sinceDate: String?) = emptyList<Map<String, Any?>>()
        }
        var got: Facts? = null
        Alerts(app, bkk).check(cloud, at(28, 13)) { got = it }
        assertTrue(got != null)
    }

    @Test fun aTapIsADrinkAndADoubleTapIsOne() = runBlocking {
        val drinks = Drinks(app, bkk)
        assertEquals(listOf(true, false, true), listOf(at(28, 9), at(28, 9) + 400, at(28, 9) + 1500).map { drinks.tap(250, it) })
        assertEquals(500, drinks.waiting().sumOf { it.ml })
        drinks.send({ at(28, 9, 1) }) { }
        assertEquals("nothing left to send, still known to the widget", 0 to 2, drinks.waiting().size to drinks.all().count { it.sentAt == at(28, 9, 1) })
        drinks.send({ at(29, 10) }) { }
        assertEquals(0, drinks.all().size)
    }

    @Test fun nothingIsReadWithoutAWidget() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        fun queued() = WorkManager.getInstance(app).getWorkInfosForUniqueWork("widget-read").get().size
        WidgetWorker.read(app)
        assertEquals(0, queued())
        val provider = ComponentName(app, WidgetReceiver::class.java)
        app.packageManager.getReceiverInfo(provider, 0)
        shadowOf(AppWidgetManager.getInstance(app)).createWidget(WidgetReceiver::class.java, R.layout.widget_preview)
        WidgetWorker.read(app)
        assertEquals(1, queued())
    }

    @Test fun everyTapOpensItsPageAnew() {
        fun open() = Robolectric.buildActivity(WidgetOpenActivity::class.java, WidgetOpenActivity.at(app, "analyze")).create().get()
            .let { assertTrue(it.isFinishing); shadowOf(it).nextStartedActivity }
        val first: Intent = open()
        assertEquals("https://nattapatkatun-cmd.github.io/Kindee/#go=analyze", first.dataString)
        assertFalse(first.filterEquals(open()))
    }
}
