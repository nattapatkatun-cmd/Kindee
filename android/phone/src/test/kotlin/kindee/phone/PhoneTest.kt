package kindee.phone

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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
        draw(name)
    }

    private fun draw(name: String) {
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

    private val today = java.time.LocalDate.of(2026, 12, 28)
    private class FakeCloud(val settings: Map<String, String> = emptyMap(), val rows: Map<String, List<Map<String, Any?>>> = emptyMap()) : Cloud {
        override suspend fun setting(key: String) = settings[key]
        override suspend fun all(collection: String, sinceDate: String?) =
            rows[collection].orEmpty().filter { sinceDate == null || it["date"].toString() >= sinceDate }
    }
    private val watchPlan = File("../../test/fixtures/watch/plan.json").readText()   // Push on Sundays, rest on Mondays

    @Test fun factsAreTodaysAndFromEveryPlaceTheyMayBe() = runBlocking {
        val d = "2026-12-28"
        val cloud = FakeCloud(mapOf("watchPlan" to watchPlan, "waterLog" to """{"$d":300}"""), mapOf(
            "waterEvents" to listOf(mapOf("date" to d, "ml" to 250L), mapOf("date" to "2026-12-29", "ml" to 999L)),
            "meals" to listOf(mapOf("id" to at(28, 12, 30), "date" to d, "calories" to 600.5, "protein" to 40L)),
            "sleepLog" to listOf(mapOf("date" to d, "hours" to "6.5", "sleepScore" to 55L)),
            "watchSessions" to listOf(mapOf("startedAt" to at(28, 8))),
            "healthDays" to listOf(mapOf("date" to "2026-12-26", "rhr" to mapOf("bpm" to 58L)), mapOf("date" to d, "weight" to mapOf("kg" to 72.4)), mapOf("date" to "x"))))
        val f = loadFacts(cloud, null, at(28, 18), 3000 to 8000, bkk)
        assertEquals(listOf<Any?>(550, 2700, true, true, null, "Moderate", 6.5), listOf(f.waterMl, f.waterGoalMl, f.weighed, f.trained, f.workout, f.recovery, f.nightHours))
        assertEquals(listOf(kindee.core.LoggedMeal(750, 600.5, 40.0)), f.meals)
        assertEquals(mapOf(today.minusDays(2) to 58) to today, f.rhr to f.lastData)
        loadFacts(FakeCloud(mapOf("watchPlan" to watchPlan)), null, at(27, 18), null, bkk).let { assertEquals("Push" to false, it.workout to it.trained) }
        loadFacts(FakeCloud(), null, at(28, 18), null, bkk).let { assertEquals(listOf(null, null, null, false), listOf(it.waterGoalMl, it.nightHours, it.lastData, it.weighed)) }
    }

    private val shown get() = shadowOf(app.getSystemService(android.app.NotificationManager::class.java))
    private fun allowed(yes: Boolean = true) = shown.setNotificationsEnabled(yes)

    @Test fun aReminderIsShownOnceAndSetsTheNextAlarm() = runBlocking {
        allowed()
        val alerts = Alerts(app, bkk)
        val cloud = FakeCloud(mapOf("watchPlan" to watchPlan))
        alerts.check(cloud, at(28, 8, 40))
        val texts = shown.allNotifications.map { it.extras.getString("android.title") }
        assertEquals(setOf("ชั่งน้ำหนักเช้านี้", "สรุปสัปดาห์ที่แล้ว"), texts.toSet())
        assertEquals(at(28, 9), shadowOf(app.getSystemService(android.app.AlarmManager::class.java)).nextScheduledAlarm!!.triggerAtTime)
        app.getSystemService(android.app.NotificationManager::class.java).cancelAll()
        alerts.check(cloud, at(28, 8, 50))
        assertEquals(0, shown.size())

        kindee.core.Rule.entries.forEach { alerts.turn(it, false) }
        assertNull(shadowOf(app.getSystemService(android.app.AlarmManager::class.java)).nextScheduledAlarm)
        alerts.check(cloud, at(29, 8, 40))
        assertEquals("everything is off", 0, shown.size())
        alerts.turn(kindee.core.Rule.WEIGHT, true)
        allowed(false)
        alerts.check(cloud, at(29, 8, 40))
        assertEquals(0, shown.size())
    }

    @Test fun onlyANewerReleaseOfThePhoneAppIsOffered() = runBlocking {
        fun release(tag: String, file: String = "kindee.apk") = """{"tag_name":"$tag","name":"0.9","assets":[{"name":"$file","browser_download_url":"https://x/y.apk"}]}"""
        val updates = Updates(app)
        assertEquals(Release(999, "0.9", "https://x/y.apk"), updates.look { release("phone-v999") })
        assertEquals("asked again too soon", 999L, updates.look(every = 1000) { error("not called") }!!.code)
        assertEquals(listOf(true, false), List(2) { updates.isNews(updates.known()!!) })
        assertNull(updates.look { release("phone-v0") })
        assertNull(Updates.parse(release("watch-v999")))
        assertNull(Updates.parse(release("phone-v999", "notes.txt")))
        assertNull(Updates.parse("""{"message":"Not Found"}"""))
    }

    @Test fun eachReminderHasASwitch() {
        val all = HEART + WEIGHT + BACKGROUND
        val alerts = Alerts(app, bkk)
        var turned: Pair<kindee.core.Rule, Boolean>? = null
        var updated = 0
        compose.setContent {
            PhoneScreen(ScreenState(signedIn = true, granted = all, wanted = all, canNotify = true, reminders = alerts.settings(), version = "0.4", update = Release(5, "0.5", "")),
                onRule = { r, on -> turned = r to on }, onUpdate = { updated++ })
        }
        compose.onNodeWithText("อัปเดต").performClick()
        assertEquals(1, updated)
        kindee.core.Rule.entries.forEach { compose.onNodeWithTag(it.name).performScrollTo() }
        compose.onNodeWithTag("CALORIES").performScrollTo().performClick()
        assertEquals(kindee.core.Rule.CALORIES to true, turned)
        draw("4-reminders")
    }
}
