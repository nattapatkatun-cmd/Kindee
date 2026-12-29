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
import android.os.VibratorManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.MaterialTheme
import java.io.File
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
            PlanExercise(null, "Zottman Wrist Roller", 2, 12, 75),
        ),
    )
    private val cloud = CloudState(
        signedIn = true, planLoaded = true, plan = WatchPlan(1, 2700, listOf(push, PlanDay(1, "พัก"))),
        drinks = listOf(WaterEvent("1", "2026-12-27", 1250, 1, "watch")),
    )

    private fun show(name: String, content: @Composable () -> Unit) {
        compose.setContent { MaterialTheme { AppScaffold { content() } } }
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

    @Test fun home() {
        val drunk = mutableListOf<Int>()
        show("2-home") { HomeScreen(cloud, null, 0, { drunk += it }, {}, {}, {}, {}, {}) }
        compose.onNodeWithText("+250").performClick()
        compose.onNodeWithText("+500").performClick()
        assertEquals(listOf(250, 500), drunk)
    }

    @Test fun workoutList() = show("3-workout") {
        WorkoutScreen(Workout.start(push, 0).logSet(0, 62.5, 8, 0), {}, {}, {})
    }

    @Test fun setThenRestThenNextSet() {
        var w by mutableStateOf(Workout.start(push, 0))
        compose.mainClock.autoAdvance = true
        show("4-set") {
            ExerciseScreen(
                w, 0,
                onLog = { kg, reps -> w = w.logSet(0, kg, reps, System.currentTimeMillis()) },
                onUndo = { w = w.undoSet(0) },
                onAdjustRest = { w = w.adjustRest(it, System.currentTimeMillis()) },
                onSkipRest = { w = w.skipRest() },
            )
        }
        compose.onNodeWithText("+").performClick()          // 62.5 → 65
        compose.onNodeWithText("8").performClick()          // now editing reps
        compose.onNodeWithText("−").performClick()          // 8 → 7
        compose.mainClock.autoAdvance = false               // the countdown never goes idle
        compose.onNodeWithText("จบเซ็ต").performClick()
        compose.mainClock.advanceTimeBy(100)
        assertEquals(65.0 to 7, w.exercises[0].sets.single().let { it.weight to it.reps })
        shot("5-rest")
        compose.onNodeWithText("ข้ามพัก").performClick()
        compose.mainClock.autoAdvance = true
        compose.onNodeWithText("เซ็ต 2 จาก 3").assertExists()
        compose.onNodeWithText("65").assertExists()
        shot("6-next-set")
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
        assertNull("skipping the rest cancels the alarm", alarms.peekNextScheduledAlarm())

        // Not signed in: nothing can be stored, so the workout must stay.
        var saved: Boolean? = null
        model.finish { saved = it }
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(false, saved)
        assertEquals(1, model.workout.value!!.setCount)
        model.discard()
        assertNull(MainViewModel(app).workout.value)
    }

    @Test fun theEndOfARestVibratesAndNotifies() {
        RestReceiver().onReceive(app, Intent())
        assertTrue(shadowOf(app.getSystemService(VibratorManager::class.java).defaultVibrator).isVibrating)
        val shown = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications
        assertEquals("หมดเวลาพัก", shown.single().extras.getString("android.title"))
    }
}
