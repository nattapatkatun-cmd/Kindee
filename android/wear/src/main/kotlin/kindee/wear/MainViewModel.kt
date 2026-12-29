package kindee.wear

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kindee.core.PlanDay
import kindee.core.Workout
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class MainViewModel(private val app: Application) : AndroidViewModel(app) {
    val repo = (app as KindeeApp).repo
    val cloud = repo.state

    private val prefs = app.getSharedPreferences("workout", Context.MODE_PRIVATE)
    private val _workout = MutableStateFlow(Workout.decode(prefs.getString(KEY, null)))
    val workout: StateFlow<Workout?> = _workout

    /** Set when the reminder is tapped: show the finish button. */
    val showFinish = MutableStateFlow(false)

    private fun change(next: Workout?) {
        val before = _workout.value
        _workout.value = next
        prefs.edit().putString(KEY, next?.encode()).apply()
        if (next?.restEndsAt != before?.restEndsAt) RestAlarm.set(app, next?.restEndsAt ?: 0)
        FinishReminder.set(app, next?.remindAt(now()) ?: 0)
        if (next == null) Notifications.hideWorkout(app)
        else if (next.setCount != before?.setCount) Notifications.showWorkout(app, next.setCount)
    }

    private fun edit(f: (Workout) -> Workout) { _workout.value?.let { change(f(it)) } }

    fun start(day: PlanDay) { if (_workout.value == null) change(Workout.start(day, now())) }
    fun logSet(index: Int, weight: Double, reps: Int) = edit { it.logSet(index, weight, reps, now()) }
    fun undoSet(index: Int) = edit { it.undoSet(index) }
    fun adjustRest(deltaSec: Int) = edit { it.adjustRest(deltaSec, now()) }
    fun skipRest() = edit { it.skipRest() }
    fun discard() = change(null)

    /** The workout stays on the watch until its session is safely stored. */
    fun finish(onResult: (Boolean) -> Unit) {
        val session = _workout.value?.toSession(now()) ?: return change(null).also { onResult(true) }
        viewModelScope.launch {
            val saved = repo.saveSession(session)
            if (saved) change(null)
            onResult(saved)
        }
    }

    private fun now() = System.currentTimeMillis()

    private companion object { const val KEY = "current" }
}
