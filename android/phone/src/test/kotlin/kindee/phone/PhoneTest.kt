package kindee.phone

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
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
import kindee.core.Reading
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
@Config(sdk = [36], qualifiers = "w400dp-h880dp-night-420dpi", application = Application::class)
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
        var broken = false
        var extrasRead = 0
        private fun extra(from: Instant, to: Instant, vararg r: Reading): List<Reading> {
            extrasRead++
            if (broken) error("Health Connect")
            return r.toList().within(from, to) { it.at }
        }
        override suspend fun oxygen(from: Instant, to: Instant) = extra(from, to, Reading(at(27, 2), 95.0), Reading(at(27, 3), 92.0))
        override suspend fun vo2Max(from: Instant, to: Instant) = extra(from, to, Reading(at(10, 18), 43.1), Reading(at(27, 18), 44.2))
        override suspend fun skin(from: Instant, to: Instant) = extra(from, to, Reading(at(27, 2), 0.3))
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

    @Test fun theExtrasAreOptionalAndBringTheirOlderDaysOnceAllowed() = runBlocking {
        val source = Fake()
        sync(source).run()
        assertEquals("not allowed, not read", 0, source.extrasRead)
        assertTrue(sent.none { "spo2" in it.second || "vo2Max" in it.second || "skinTemp" in it.second })

        source.allowed += VITALS
        source.broken = true
        sent.clear()
        sync(source).run()
        assertTrue("one that cannot be read holds nothing back", sync(source).report().run { at > 0 && error == null && kg == 72.4 })

        source.broken = false
        sync(source).run()
        val docs = sent.toMap()
        assertEquals("the older days too", mapOf("value" to 43.1), docs["2026-12-10"]!!["vo2Max"])
        assertEquals(mapOf("avg" to 93.5, "min" to 92.0, "asleep" to true), docs["2026-12-27"]!!["spo2"])
        assertEquals(mapOf("delta" to 0.3), docs["2026-12-27"]!!["skinTemp"])
        assertTrue("with the rest of the day", "weight" in docs["2026-12-27"]!!)
        sync(source).report().let { assertEquals(listOf<Any?>(93.5, "2026-12-27", 44.2, 0.3), listOf(it.oxygen, it.oxygenDate, it.vo2Max, it.skin)) }
        val n = sent.size
        sync(source).run()
        assertEquals(n, sent.size)
    }

    @Config(qualifiers = "w360dp-h1400dp-night-420dpi")
    @Test fun offersTheExtrasAndSaysWhatArrived() {
        val all = HEART + WEIGHT + BACKGROUND
        var asked = 0
        val state = androidx.compose.runtime.mutableStateOf(ScreenState(signedIn = true, granted = all, wanted = all, extras = VITALS, report = Report(at = at(27, 21), kg = 72.4)))
        compose.setContent { PhoneScreen(state.value, onAllow = { asked++ }) }
        draw("8-extras")
        compose.onNodeWithText("ยังอนุญาตไม่ครบ บางอย่างจะไม่ซิงค์").assertDoesNotExist()
        compose.onNodeWithText("อนุญาตค่าเสริม").performClick()
        assertEquals(1, asked)
        state.value = state.value.copy(granted = all + VITALS, report = Report(at = at(27, 21), kg = 72.4, oxygen = 95.4, oxygenDate = "2026-12-27"))
        compose.onNodeWithText("อนุญาตค่าเสริม").assertDoesNotExist()
        compose.onNodeWithText("ค่าเหล่านี้มาจากไหน", substring = true).performClick()
        draw("9-extras-fold")
        compose.onNodeWithText("ล่าสุด 95.4% (27/12)", substring = true).assertExists()
        compose.onNodeWithText("VO2 max: ", substring = true).assertExists()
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
        listOf("72.4 กก.", "3:15 ชม.", "58 bpm").forEach { compose.onNodeWithText(it).assertExists() }
        compose.onNodeWithText("eufy").performClick()
        assertEquals("com.eufy", picked)
    }

    @Config(qualifiers = "w360dp-h780dp-notnight-420dpi")
    @Test fun lightAndNarrow() {
        val all = HEART + WEIGHT + BACKGROUND
        shot("6-light", ScreenState(signedIn = true, granted = all, wanted = all, canNotify = true, reminders = Alerts(app, bkk).settings(), report = Report(
            at(27, 21), listOf("com.arboleaf.scale"), "com.arboleaf.scale", 72.45, "2026-12-27", 58, "2026-12-27", 10.25, "2026-12-27")))
        compose.onNodeWithText("arboleaf").assertDoesNotExist()   // one scale, already in use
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

    private fun water(ml: Int = 0) = FakeCloud(mapOf("watchPlan" to watchPlan), mapOf("waterEvents" to listOf(mapOf("date" to "2026-12-28", "ml" to ml))))
    private fun tap(p: android.app.PendingIntent) = WaterReceiver().onReceive(app, shadowOf(p).savedIntent)

    @Test fun waterIsLoggedFromTheReminderOnceAndSentWhenThereIsAConnection() = runBlocking {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        allowed()
        val alerts = Alerts(app, bkk)
        val drinks = Drinks(app, bkk)
        kindee.core.Rule.entries.forEach { alerts.turn(it, it == kindee.core.Rule.WATER) }
        alerts.check(water(), at(28, 15, 5))
        val buttons = shown.allNotifications.single().actions
        assertEquals(listOf("+250 ml", "+500 ml"), buttons.map { it.title })

        tap(buttons[1].actionIntent)
        assertEquals("gone at once", 0, shown.size())
        tap(buttons[1].actionIntent)
        tap(buttons[0].actionIntent)
        val drink = drinks.waiting().single()
        assertEquals(500 to "phone", drink.ml to drink.src)
        assertEquals(1, WorkManager.getInstance(app).getWorkInfosForUniqueWork("drinks").get().size)

        assertTrue(runCatching { drinks.send { error("offline") } }.isFailure)
        val stored = mutableListOf<kindee.core.WaterEvent>()
        drinks.send { stored += it }
        drinks.send { stored += it }
        assertEquals("kept while offline, then sent once, as the same document", listOf(drink), stored)

        alerts.check(water(), at(28, 19, 5))
        tap(shown.allNotifications.single().actions[0].actionIntent)
        assertEquals("the next reminder counts again", listOf(250), drinks.waiting().map { it.ml })
    }

    @Test fun aDrinkBelongsToTheAppDayOfTheTap() {
        val drinks = Drinks(app, bkk)
        assertTrue(drinks.add(250, "a", at(28, 3, 59)))
        assertTrue(drinks.add(250, "b", at(28, 4)))
        assertEquals(listOf("2026-12-27", "2026-12-28"), drinks.waiting().map { it.date })
    }

    @Test fun aReminderOpensItsPage() = runBlocking {
        allowed()
        val alerts = Alerts(app, bkk)
        fun opens(n: android.app.Notification) = shadowOf(n.contentIntent).savedIntent
        alerts.check(FakeCloud(mapOf("watchPlan" to watchPlan)), at(28, 8, 40))
        val weight = shown.allNotifications.single { it.extras.getString("android.title") == "ชั่งน้ำหนักเช้านี้" }.let(::opens)
        assertEquals(KindeeActivity::class.java.name, weight.component!!.className)
        assertTrue("or Android would not navigate a second time", !weight.filterEquals(KindeeActivity.at(app, "weight")))

        // Through the browser helper, which drops an address it does not trust.
        val browser = android.content.ComponentName("a.browser", "a.browser.Main")
        shadowOf(app.packageManager).addActivityIfNotPresent(browser)
        shadowOf(app.packageManager).addIntentFilterForActivity(browser, android.content.IntentFilter(Intent.ACTION_VIEW).apply {
            addCategory(Intent.CATEGORY_BROWSABLE); addCategory(Intent.CATEGORY_DEFAULT); addDataScheme("http"); addDataScheme("https")
        })
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        KindeeActivity.markSetupSeen(app)
        val kindee = Robolectric.buildActivity(KindeeActivity::class.java, weight).create()
        val urls = generateSequence(shadowOf(kindee.get())::getNextStartedActivity).mapNotNull { it.dataString }.toList()
        kindee.destroy()
        assertEquals(listOf("https://nattapatkatun-cmd.github.io/Kindee/#go=weight"), urls)

        app.getSystemService(android.app.NotificationManager::class.java).cancelAll()
        alerts.showUpdate("0.6")
        assertEquals(MainActivity::class.java.name, opens(shown.allNotifications.single()).component!!.className)
    }

    @Test fun theTestNotificationIsNotOneOfTheDaysReminders() = runBlocking {
        allowed()
        val alerts = Alerts(app, bkk)
        repeat(kindee.core.Reminders.MAX_A_DAY + 1) { alerts.showTest() }
        assertEquals(1, shown.size())
        alerts.check(FakeCloud(mapOf("watchPlan" to watchPlan)), at(28, 8, 40))
        assertEquals("both reminders still come", 3, shown.size())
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
        var tested = 0
        var timed: kindee.core.Rule? = null
        compose.setContent {
            PhoneScreen(ScreenState(signedIn = true, granted = all, wanted = all, canNotify = true, reminders = alerts.settings(), version = "0.5", update = Release(6, "0.6", "")),
                onRule = { r, on -> turned = r to on }, onUpdate = { updated++ }, onTime = { timed = it }, onTest = { tested++ })
        }
        compose.onNodeWithText("เปิดอยู่ 11/14").assertExists()
        compose.onNodeWithText("ทดสอบแจ้งเตือน").performClick()
        assertEquals(1, tested)
        draw("4-reminders-closed")
        compose.onNodeWithTag("WEIGHT").assertDoesNotExist()
        listOf("ร่างกาย", "อาหาร", "ออกกำลังกาย", "สุขภาพ", "สรุปและระบบ").forEach { compose.onNodeWithText(it).performScrollTo().performClick() }
        compose.onAllNodesWithText("08:30")[0].performScrollTo().performClick()
        assertEquals(kindee.core.Rule.WEIGHT, timed)
        compose.onNodeWithText("อัปเดต").performScrollTo().performClick()
        assertEquals(1, updated)
        kindee.core.Rule.entries.forEach { compose.onNodeWithTag(it.name).performScrollTo() }
        compose.onNodeWithTag("CALORIES").performScrollTo().performClick()
        assertEquals(kindee.core.Rule.CALORIES to true, turned)
        draw("5-reminders-open")
    }
}
