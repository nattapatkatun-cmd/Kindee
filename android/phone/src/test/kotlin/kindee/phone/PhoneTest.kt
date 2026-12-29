package kindee.phone

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import kindee.core.HeartSample
import kindee.core.SleepSession
import kindee.core.Span
import kindee.core.Weighing
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w400dp-h880dp-420dpi", application = Application::class)
class PhoneTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val bkk = ZoneId.of("Asia/Bangkok")
    private fun at(d: Int, h: Int, m: Int = 0) = LocalDateTime.of(2026, 12, d, h, m).atZone(bkk).toInstant().toEpochMilli()

    private inner class Fake : HealthSource {
        var allowed = HEART + WEIGHT
        var weights = listOf(Weighing(72.4, at(27, 7), "com.arboleaf.scale"), Weighing(73.9, at(27, 6), "com.eufy"), Weighing(72.0, at(5, 7), "com.arboleaf.scale"))
        var asked: Instant? = null
        private fun <T> List<T>.within(from: Instant, to: Instant, t: (T) -> Long) = filter { t(it) in from.toEpochMilli() until to.toEpochMilli() }
        override suspend fun granted() = allowed
        override suspend fun weighings(from: Instant, to: Instant) = weights.within(from, to) { it.at }.also { asked = from }
        override suspend fun heart(from: Instant, to: Instant) =
            (0..2000).map { HeartSample(at(27, 0) + it * 60_000L, if (it < 360) 45 else 58) }.within(from, to) { it.at }
        override suspend fun sleep(from: Instant, to: Instant) = listOf(SleepSession(Span(at(26, 23), at(27, 6)))).within(from, to) { it.span.start }
        override suspend fun exercise(from: Instant, to: Instant) = emptyList<Span>()
    }

    private val sent = mutableListOf<Pair<String, Map<String, Any>>>()
    private fun sync(source: HealthSource, now: Long = at(28, 9)) = Sync(app, source, { d, m -> sent += d to m }, { now }, bkk)

    @Test fun sendsEachDayOnceAndOnlyFromTheChosenScale() = runBlocking {
        val source = Fake()
        sync(source).run()
        assertEquals(listOf("2026-12-05", "2026-12-27"), sent.map { it.first })
        assertEquals(72.4, (sent[1].second["weight"] as Map<*, *>)["kg"])
        assertEquals(58L, (sent[1].second["rhr"] as Map<*, *>)["bpm"])
        assertEquals(7.0, (sent[1].second["sleep"] as Map<*, *>)["hours"])
        assertEquals("com.arboleaf.scale", sync(source).scale)
        sync(source).report().let { assertEquals(listOf<Any?>(72.4, "2026-12-27", 58), listOf(it.kg, it.kgDate, it.bpm)) }

        sync(source).run()
        assertEquals("nothing new, nothing sent", 2, sent.size)
        assertEquals("later runs read a few days", at(25, 4), source.asked!!.toEpochMilli())

        sync(source).scale = "com.eufy"
        sync(source).run()
        assertEquals(73.9, (sent.last().second["weight"] as Map<*, *>)["kg"])
    }

    @Test fun anUnknownScaleIsNotGuessed() = runBlocking {
        val source = Fake().apply { weights = weights.map { it.copy(app = "com.eufy") } }
        sync(source).run()
        assertNull(sync(source).scale)
        assertEquals(listOf("com.eufy"), sync(source).report().scales)
        assertTrue(sent.none { "weight" in it.second })
        sync(source).scale = "com.eufy"
        sync(source).run()
        assertEquals("the older days follow once it is chosen", listOf("2026-12-05", "2026-12-27"), sent.filter { "weight" in it.second }.map { it.first })
    }

    @Test fun theRestingHeartRateWaitsForTheDayToEnd() = runBlocking {
        sync(Fake(), at(27, 21)).run()
        assertTrue(sent.none { "rhr" in it.second })
        assertTrue("the night does not wait", "sleep" in sent.last().second)
        sync(Fake()).run()
        assertEquals("2026-12-27", sent.last().first)
        assertTrue("rhr" in sent.last().second)
    }

    @Test fun aScaleFoundLaterStillBringsItsOlderDays() = runBlocking {
        val source = Fake().apply { weights = emptyList() }
        sync(source).run()
        source.weights = Fake().weights
        sync(source).run()
        sync(source).run()
        assertEquals(listOf("2026-12-05", "2026-12-27"), sent.filter { "weight" in it.second }.map { it.first }.distinct().sorted())
    }

    @Test fun aFailedUploadIsSentAgain() = runBlocking {
        val source = Fake()
        runCatching { Sync(app, source, { _, _ -> error("offline") }, { at(28, 9) }, bkk).run() }
        sync(source).run()
        assertEquals(2, sent.size)
    }

    @Test fun onlyWhatWasAllowedIsRead() = runBlocking {
        sync(Fake().apply { allowed = setOf(WEIGHT) }).run()
        assertTrue(sent.isNotEmpty() && sent.none { "rhr" in it.second })
        sent.clear()
        sync(Fake().apply { allowed = HEART }).run()
        assertTrue(sent.none { "weight" in it.second })
    }

    @Test fun theIconOpensKindeeOnceTheSyncScreenWasSeen() {
        assertEquals(KindeeActivity::class.java.name, app.packageManager.getLaunchIntentForPackage(app.packageName)!!.component!!.className)
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        fun open() = Robolectric.buildActivity(KindeeActivity::class.java, Intent(Intent.ACTION_MAIN).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)).create()
        assertEquals(MainActivity::class.java.name, open().let { shadowOf(it.get()).nextStartedActivity.component!!.className.also { _ -> it.destroy() } })

        KindeeActivity.markSetupSeen(app)
        val opened = generateSequence(shadowOf(open().get())::getNextStartedActivity).toList()
        assertTrue(opened.none { it.component?.className == MainActivity::class.java.name })
        assertEquals(1, WorkManager.getInstance(app).getWorkInfosForUniqueWork("opened").get().size)
    }

    private fun shot(name: String, s: ScreenState, onAllow: () -> Unit = {}, onScale: (String) -> Unit = {}) {
        compose.setContent { PhoneScreen(s, onAllow = onAllow, onScale = onScale, scaleName = { if ("arbo" in it) "arboleaf" else "eufy" }) }
        compose.waitForIdle()
        val view = compose.activity.window.decorView
        val out = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(out))
        File("build/screens").apply { mkdirs() }.resolve("$name.png").outputStream().use { out.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun signedOut() = shot("1-signin", ScreenState())

    @Test fun asksForAccess() {
        var asked = 0
        shot("2-allow", ScreenState(signedIn = true, wanted = HEART + WEIGHT), onAllow = { asked++ })
        compose.onNodeWithText("อนุญาต Health Connect").performClick()
        assertEquals(1, asked)
    }

    @Test fun showsWhatWasSent() {
        var picked = ""
        val all = HEART + WEIGHT + BACKGROUND
        shot("3-ready", ScreenState(signedIn = true, granted = all, wanted = all, report = Report(
            at(27, 21), listOf("com.arboleaf.scale", "com.eufy"), "com.arboleaf.scale", 72.4, "2026-12-27", 58, "2026-12-27", 3.25, "2026-12-27")), onScale = { picked = it })
        compose.onNodeWithText("72.4 กก.").assertExists()
        compose.onNodeWithText("eufy").performClick()
        assertEquals("com.eufy", picked)
    }
}
