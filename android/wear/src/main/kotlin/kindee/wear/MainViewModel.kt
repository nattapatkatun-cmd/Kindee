package kindee.wear

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kindee.core.LibraryExercise
import kindee.core.PlanDay
import kindee.core.Workout
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class MainViewModel(private val app: Application) : AndroidViewModel(app) {
    val repo = (app as KindeeApp).repo
    val cloud = repo.state

    private val store = WorkoutStore(app)
    private val _workout = MutableStateFlow(store.load())
    val workout: StateFlow<Workout?> = _workout

    /** Set when the reminder is tapped: show the finish button. */
    val showFinish = MutableStateFlow(false)

    /** The page a tile button asked for; null once shown. */
    val open = MutableStateFlow<String?>(null)

    private fun change(next: Workout?) {
        val before = _workout.value
        _workout.value = next
        store.save(next)
        if ((next == null) != (before == null)) WaterTile.refresh(app)
        if (next?.restEndsAt != before?.restEndsAt) RestAlarm.set(app, next?.restEndsAt ?: 0)
        FinishReminder.set(app, next?.remindAt(now()) ?: 0)
        if (next == null) Notifications.hideWorkout(app)
        else if (next.setCount != before?.setCount) Notifications.showWorkout(app, next.setCount)
    }

    private fun edit(f: (Workout) -> Workout) { _workout.value?.let { change(f(it)) } }

    fun start(day: PlanDay) { if (_workout.value == null) change(Workout.start(day, now())) }

    /** Adds to the workout, starting one if there is none. Returns where the exercise is. */
    fun add(ex: LibraryExercise, day: PlanDay): Int {
        start(day)
        edit { it.add(ex) }
        return _workout.value!!.exercises.lastIndex
    }

    fun swap(index: Int, ex: LibraryExercise): Int {
        val (next, at) = _workout.value?.swap(index, ex) ?: return index
        change(next)
        return at
    }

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
}

/** The workout in progress, on disk. */
class WorkoutStore(context: Context) {
    private val prefs = context.getSharedPreferences("workout", Context.MODE_PRIVATE)
    fun load(): Workout? = Workout.decode(prefs.getString("current", null))
    fun save(w: Workout?) = prefs.edit().putString("current", w?.encode()).apply()
}
