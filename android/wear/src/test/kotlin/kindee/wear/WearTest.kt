package kindee.wear

import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.AdaptiveIconDrawable
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.VibratorManager
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performRotaryScrollInput
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.test.core.app.ApplicationProvider
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.foundation.pager.rememberPagerState
import androidx.wear.protolayout.DeviceParametersBuilders
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.material3.materialScope
import androidx.wear.protolayout.expression.VersionBuilders
import androidx.wear.tiles.renderer.TileRenderer
import java.io.File
import java.util.concurrent.TimeUnit
import kindee.core.LibraryExercise
import kindee.core.PlanDay
import kindee.core.PlanExercise
import kindee.core.WatchPlan
import kindee.core.WaterEvent
import kindee.core.Workout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSensor
import org.robolectric.shadows.SensorEventBuilder

// 480 × 480 px round, the panel of a Galaxy Watch Ultra.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w228dp-h228dp-round-watch-340dpi")
class WearTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<Application>()

    private val push = PlanDay(
        0, "Push — อก ไหล่ หลังแขน",
        listOf(
            PlanExercise("bench-press", "Bench Press", 3, 8, 120, 62.5, 8),
            PlanExercise("incline", "Incline Dumbbell Bench Press", 3, 10, 120, 22.0, 10),
            PlanExercise("pushdown", "Triceps Pushdown", 3, 12, 75, 20.0, 12),
            PlanExercise(null, "Zottman Wrist Roller", 2, 12, 75),
        ),
    )
    private val cloud = CloudState(
        signedIn = true, planLoaded = true, plan = WatchPlan(1, 2700, listOf(push, PlanDay(1, "พัก"))),
        drinks = listOf(WaterEvent("1", "2026-12-27", 1250, 1, "watch")),
    )

    private fun show(name: String, content: @Composable () -> Unit) {
        compose.setContent { MaterialTheme(colorScheme = KindeeColors) { AppScaffold { content() } } }
        shot(name)
    }

    /** Saved with the corners cut off, as the wearer sees it. */
    private fun shot(name: String) {
        compose.waitForIdle()
        val view = compose.activity.window.decorView
        val src = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(src))
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
        Canvas(out).drawCircle(src.width / 2f, src.height / 2f, src.width / 2f, paint)
        File("build/screens").apply { mkdirs() }.resolve("$name.png").outputStream().use { out.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun signIn() = show("1-signin") { SignInScreen(true) {} }

    @Test fun waterButtonsAddWhatTheySay() {
        val drunk = mutableListOf<Int>()
        show("2-water") { WaterScreen(cloud, { drunk += it }, {}) }
        compose.onNodeWithText("+250 ml").performClick()
        compose.onNodeWithText("+500 ml").performClick()
        assertEquals(listOf(250, 500), drunk)
        compose.onNodeWithText("เป้าหมาย 46%").assertExists()
    }

    @Test fun programStartsFromTheButtonOrFromAnExercise() {
        val started = mutableListOf<Int>()
        show("3-program") { HomeScreen(rememberPagerState(1) { 2 }, water = {}) { Program(null, onStart = { day, i -> assertEquals(push, day); started += i }) } }
        compose.onNodeWithText("เริ่มยกเวท").performClick()
        compose.onNodeWithText("Incline Dumbbell Bench Press").performClick()
        assertEquals(listOf(0, 1), started)
    }

    @Test fun programDuringAWorkout() {
        var w = Workout.start(push, 0)
        repeat(3) { w = w.logSet(0, 62.5, 8, 0) }
        val opened = mutableListOf<Int>()
        var finished = 0
        show("7-in-progress") { HomeScreen(rememberPagerState(1) { 2 }, water = {}) { Program(w.logSet(1, 22.0, 10, 0), onExercise = { opened += it }, onFinish = { finished++ }) } }
        compose.onNodeWithText("1 จาก 4 ท่า").assertExists()
        compose.onNodeWithText("เริ่มยกเวท").assertDoesNotExist()
        repeat(3) { compose.onRoot().performTouchInput { swipeUp() } }
        compose.onNodeWithText("จบและบันทึก 4 เซ็ต").performClick()
        assertEquals(1, finished)
        shot("8-finish")
        repeat(3) { compose.onRoot().performTouchInput { swipeDown() } }
        compose.onNodeWithText("Incline Dumbbell Bench Press").performClick()
        assertEquals(listOf(1), opened)
    }

    @Composable
    private fun Program(w: Workout?, onStart: (PlanDay, Int) -> Unit = { _, _ -> }, onExercise: (Int) -> Unit = {}, onFinish: () -> Unit = {}) =
        ProgramScreen(cloud, w, 0, onStart, onExercise, onFinish, {}, {}, {})

    @Test fun setThenRestThenNextSet() {
        var w by mutableStateOf(Workout.start(push, 0))
        compose.mainClock.autoAdvance = true
        show("4-set") {
            ExerciseScreen(
                w, 0, 124,
                onLog = { kg, reps -> w = w.logSet(0, kg, reps, System.currentTimeMillis()) },
                onUndo = { w = w.undoSet(0) },
                onAdjustRest = { w = w.adjustRest(it, System.currentTimeMillis()) },
                onSkipRest = { w = w.skipRest() },
            )
        }
        repeat(5) { compose.onNodeWithText("+").performClick() }   // 62.5 → 65
        compose.onNodeWithText("8").performClick()          // now editing reps
        compose.onNodeWithText("−").performClick()          // 8 → 7
        compose.mainClock.autoAdvance = false               // the countdown never goes idle
        compose.onNodeWithText("จบเซ็ต (เซ็ต 1)").performClick()
        compose.mainClock.advanceTimeBy(100)
        assertEquals(65.0 to 7, w.exercises[0].sets.single().let { it.weight to it.reps })
        shot("5-rest")
        compose.onNodeWithText("ข้ามพัก").performClick()
        compose.mainClock.autoAdvance = true
        compose.onNodeWithText("เซ็ต 2 จาก 3").assertExists()
        compose.onNodeWithText("65").assertExists()
        compose.onNodeWithText("รวม 455 kg").assertExists()
        shot("6-next-set")
    }

    private val library = listOf(
        LibraryExercise("bench-press", "Bench Press", "push", "Chest", 8, 120, 62.5, 8),
        LibraryExercise("ohp", "Overhead Press", "push", "Shoulders", 8, 120),
        LibraryExercise("machine-press", "Chest Press Machine", "push", "Chest", 8, 120),
        LibraryExercise("db-bench", "Dumbbell Bench Press", "push", "Chest", 9, 120, 24.0, 9),
        LibraryExercise("squat", "Barbell Squat", "legs", "Quads/Glutes", 8, 120),
    )
    private val withLibrary = cloud.copy(plan = cloud.plan!!.copy(library = library))

    @Test fun swapStartsInTheSameGroup() {
        val picked = mutableListOf<String>()
        var swaps = 0
        var picking by mutableStateOf(false)
        show("15-swap-button") {
            if (!picking) ExerciseScreen(Workout.start(push, 0), 0, 124, { _, _ -> }, {}, {}, {}, onSwap = { swaps++ })
            else PickScreen(withLibrary.plan!!, push.exercises, push.exercises[0]) { picked += it.exerciseId }
        }
        compose.onNodeWithText("เปลี่ยนท่า").performClick()
        assertEquals(1, swaps)
        picking = true
        shot("16-pick")
        compose.onNodeWithText("Bench Press").assertDoesNotExist()   // already in the workout
        compose.onNodeWithText("Chest · 24 × 9").assertExists()
        compose.onNodeWithText("Dumbbell Bench Press").performClick()
        assertEquals(listOf("db-bench"), picked)
    }

    @Test fun addAsksForTheGroupFirst() {
        val picked = mutableListOf<String>()
        show("17-pick-group") { PickScreen(withLibrary.plan!!, push.exercises, null) { picked += it.exerciseId } }
        compose.onNodeWithText("Core").assertDoesNotExist()   // nothing in it
        compose.onNodeWithText("Legs").performClick()
        compose.onNodeWithText("Barbell Squat").performClick()
        assertEquals(listOf("squat"), picked)
    }

    @Test fun aRestDayCanStillStartAWorkout() {
        var adds = 0
        show("18-rest-day") { ProgramScreen(withLibrary, null, 1, { _, _ -> }, {}, {}, {}, {}, {}, onAdd = { adds++ }) }
        compose.onNodeWithText("เลือกท่าเอง").performClick()
        assertEquals(1, adds)
        val model = MainViewModel(app)
        assertEquals(0, model.add(library[4], PlanDay(1, "พัก")))
        assertEquals("squat", model.workout.value!!.exercises.single().plan.exerciseId)
        assertEquals(0, model.swap(0, library[1]))
        assertEquals("Overhead Press", MainViewModel(app).workout.value!!.exercises.single().plan.name)
        model.discard()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun oneBezelTickIsOnePressOfAButton() {
        show("4-set") { ExerciseScreen(Workout.start(push, 0), 0, null, { _, _ -> }, {}, {}, {}) }
        val tick = ViewConfiguration.get(app).scaledVerticalScrollFactor
        fun turn(ticks: Int) = repeat(kotlin.math.abs(ticks)) {
            compose.onRoot().performRotaryScrollInput { rotateToScrollVertically(if (ticks > 0) -tick else tick) }
            compose.waitForIdle()
        }
        turn(+1)
        compose.onNodeWithText("63").assertExists()
        turn(-3)
        compose.onNodeWithText("61.5").assertExists()
        compose.onNodeWithText("−").performClick()
        compose.onNodeWithText("61").assertExists()
        compose.onNodeWithText("8").performClick()          // now reps
        turn(+2)
        compose.onNodeWithText("10").assertExists()
        compose.onNodeWithText("61").assertExists()
    }

    @Test fun restWithTheLongestText() {
        val now = System.currentTimeMillis()
        compose.mainClock.autoAdvance = false
        show("9-rest-long") { ExerciseScreen(Workout.start(push, now).logSet(0, 102.5, 12, now), 0, null, { _, _ -> }, {}, {}, {}) }
        compose.mainClock.advanceTimeBy(2_000)   // the clock from the previous screen fades out
        shot("9-rest-long")
        compose.onNodeWithText("ถัดไป: เซ็ต 2 (102.5 kg × 12)").assertExists()
    }

    private fun tile(name: String, c: CloudState, lifting: Boolean): View {
        val layout = materialScope(
            app, DeviceParametersBuilders.DeviceParameters.Builder().setScreenWidthDp(226).setScreenHeightDp(226).setScreenDensity(2.125f).setFontScale(1f)
                .setScreenShape(DeviceParametersBuilders.SCREEN_SHAPE_ROUND).setDevicePlatform(DeviceParametersBuilders.DEVICE_PLATFORM_WEAR_OS)
                .setRendererSchemaVersion(VersionBuilders.VersionInfo.Builder().setMajor(1).setMinor(600).build()).build(),
            allowDynamicTheme = false, defaultColorScheme = TileColors,
        ) { waterTileLayout(app, c, lifting, 7) }
        val parent = FrameLayout(app)
        val done = TileRenderer(app, Runnable::run) {}.inflateAsync(
            LayoutElementBuilders.Layout.fromLayoutElement(layout), ResourceBuilders.Resources.Builder().setVersion("0").build(), parent,
        )
        shadowOf(android.os.Looper.getMainLooper()).idle()
        done.get(5, TimeUnit.SECONDS)
        val px = View.MeasureSpec.makeMeasureSpec(480, View.MeasureSpec.EXACTLY)
        parent.measure(px, px)
        parent.layout(0, 0, 480, 480)
        val out = Bitmap.createBitmap(480, 480, Bitmap.Config.ARGB_8888)
        parent.draw(Canvas(out).apply { drawCircle(240f, 240f, 240f, Paint(Paint.ANTI_ALIAS_FLAG)) })
        File("build/screens").apply { mkdirs() }.resolve("$name.png").outputStream().use { out.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return parent
    }
    /** Only text that takes up room on the screen. */
    private fun texts(v: View): List<String> =
        if (v is ViewGroup) (0 until v.childCount).flatMap { texts(v.getChildAt(it)) }
        else listOfNotNull((v as? TextView)?.takeIf { it.width > 0 && it.height > 0 }?.text?.toString())

    @Test fun tileShowsWaterAndTheWayToTheWorkout() {
        val loaded = cloud.copy(drinksLoaded = true, beforeLoaded = true)
        assertEquals(listOf("น้ำ 1,250 / 2,700 ml", "+250", "+500", "ยกเวท"), texts(tile("11-tile", loaded, false)))
        assertTrue("ยกต่อ" in texts(tile("12-tile-lifting", loaded, true)))
        assertTrue("an unknown total is not shown as 0", "น้ำ – / 2,700 ml" in texts(tile("13-tile-loading", cloud, false)))
        assertTrue("เปิดแอป" in texts(tile("14-tile-signed-out", CloudState(), false)))
    }

    @Test fun oneTapOnTheTileIsOneDrink() {
        val id = TileTaps.id(250, 1000)
        assertEquals(250, TileTaps(app).take(id))
        assertNull("the same tap delivered twice", TileTaps(app).take(id))
        assertEquals(500, TileTaps(app).take(TileTaps.id(500, 2000)))
        assertNull(TileTaps(app).take(""))
        assertNull(TileTaps(app).take("open-program"))
    }

    @Test fun launcherIcon() {
        val icon = app.getDrawable(R.mipmap.ic_launcher) as AdaptiveIconDrawable
        assertNotNull(icon.monochrome)
        icon.setBounds(0, 0, 432, 432)
        val out = Bitmap.createBitmap(432, 432, Bitmap.Config.ARGB_8888)
        icon.draw(Canvas(out))
        File("build/screens").apply { mkdirs() }.resolve("icon.png").outputStream().use { out.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun pulseIsReadOnlyWithPermissionAndSkinContact() {
        val sensors = shadowOf(app.getSystemService(SensorManager::class.java))
        val sensor = ShadowSensor.newInstance(Sensor.TYPE_HEART_RATE)
        sensors.addSensor(sensor)
        var allowed by mutableStateOf(false)
        var bpm: Int? = null
        compose.setContent { if (allowed) bpm = rememberHeartRate().value else rememberHeartRate() }
        compose.waitForIdle()
        assertEquals("refused: the sensor is left alone", 0, sensors.listeners.size)

        shadowOf(app).grantPermissions(HEART_RATE_PERMISSION)
        allowed = true
        compose.waitForIdle()
        fun reading(value: Float, accuracy: Int): Int? {
            val e = SensorEventBuilder.newBuilder().setSensor(sensor).setValues(floatArrayOf(value)).build()
            e.accuracy = accuracy
            sensors.sendSensorEventToListeners(e)
            compose.waitForIdle()
            return bpm
        }
        assertEquals(124, reading(123.6f, SensorManager.SENSOR_STATUS_ACCURACY_HIGH))
        assertNull(reading(80f, SensorManager.SENSOR_STATUS_NO_CONTACT))
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.STARTED)
        assertEquals("not on screen: the sensor is off", 0, sensors.listeners.size)
    }

    @Test fun aWorkoutSurvivesTheAppBeingClosedAndItsRestAlarmIsSet() {
        val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
        val model = MainViewModel(app)
        model.start(push)
        assertNull(alarms.peekNextScheduledAlarm())
        model.logSet(0, 60.0, 8)
        val alarm = alarms.peekNextScheduledAlarm()
        assertNotNull("an alarm-clock alarm is the kind that is not delayed", alarm!!.alarmClockInfo)
        assertEquals(model.workout.value!!.restEndsAt, alarm.alarmClockInfo!!.triggerTime)
        assertEquals(model.workout.value, MainViewModel(app).workout.value)

        model.adjustRest(15)
        assertEquals(model.workout.value!!.restEndsAt, alarms.peekNextScheduledAlarm()!!.alarmClockInfo!!.triggerTime)
        model.skipRest()
        assertNull("skipping the rest cancels its alarm", alarms.scheduledAlarms.find { it.alarmClockInfo != null })

        // Not signed in: nothing can be stored, so the workout must stay.
        var saved: Boolean? = null
        model.finish { saved = it }
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(false, saved)
        assertEquals(1, model.workout.value!!.setCount)
        model.discard()
        assertNull(MainViewModel(app).workout.value)
        assertEquals("no reminder is left behind", 0, alarms.scheduledAlarms.size)
    }

    @Test fun forgettingToFinishIsAskedAboutOnceAndLeadsToTheButton() {
        val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
        val notes = shadowOf(app.getSystemService(NotificationManager::class.java))
        val model = MainViewModel(app)
        model.start(push)
        assertEquals(0, alarms.scheduledAlarms.size)
        model.logSet(0, 60.0, 8)
        val reminder = alarms.scheduledAlarms.single { it.alarmClockInfo == null }
        assertEquals(model.workout.value!!.restEndsAt + Workout.REMIND_MS, reminder.triggerAtMs)

        ReminderReceiver().onReceive(app, Intent())
        val note = notes.allNotifications.single { it.extras.getString("android.title") == "ยกเสร็จหรือยัง" }
        assertEquals(MainActivity.ACTION_FINISH, shadowOf(note.contentIntent).savedIntent.action)
        assertEquals("asking does not save or drop anything", 1, model.workout.value!!.setCount)
        model.logSet(0, 60.0, 8)
        assertTrue("a new set takes the question away", notes.allNotifications.none { it.extras.getString("android.title") == "ยกเสร็จหรือยัง" })

        var shown = false
        show("10-asked") {
            HomeScreen(rememberPagerState(0) { 2 }, showProgram = true, water = {}) {
                ProgramScreen(withLibrary, model.workout.value, 0, { _, _ -> }, {}, {}, {}, {}, {}, showFinish = true, onFinishShown = { shown = true })
            }
        }
        compose.onNodeWithText("จบและบันทึก 2 เซ็ต").assertIsDisplayed()
        assertTrue(shown)
        model.discard()
    }

    @Test fun theEndOfARestVibratesAndNotifies() {
        RestReceiver().onReceive(app, Intent())
        assertTrue(shadowOf(app.getSystemService(VibratorManager::class.java).defaultVibrator).isVibrating)
        val shown = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications
        assertEquals("หมดเวลาพัก", shown.single().extras.getString("android.title"))
    }
}
