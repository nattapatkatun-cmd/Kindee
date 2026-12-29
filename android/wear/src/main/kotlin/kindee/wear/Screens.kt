package kindee.wear

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.clickable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.ScalingLazyListScope
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.itemsIndexed
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.CompactButton
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.OutlinedButton
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.compose.navigation.SwipeDismissableNavHost
import androidx.wear.compose.navigation.composable
import androidx.wear.compose.navigation.rememberSwipeDismissableNavController
import kindee.core.PlanDay
import kindee.core.Workout
import kindee.core.appDay
import kindee.core.dow
import kindee.core.formatRest
import kindee.core.formatWeight
import kindee.core.stepReps
import kindee.core.stepWeight
import kotlinx.coroutines.delay

private val DAYS = listOf("อาทิตย์", "จันทร์", "อังคาร", "พุธ", "พฤหัสบดี", "ศุกร์", "เสาร์")

@Composable
fun KindeeWearApp(model: MainViewModel, onSignIn: () -> Unit, onWorkoutStart: () -> Unit, toast: (String) -> Unit) {
    val cloud by model.cloud.collectAsStateWithLifecycle()
    val workout by model.workout.collectAsStateWithLifecycle()
    MaterialTheme {
        AppScaffold {
            if (!cloud.signedIn) {
                SignInScreen(cloud.configured, onSignIn)
                return@AppScaffold
            }
            val nav = rememberSwipeDismissableNavController()
            SwipeDismissableNavHost(nav, startDestination = "home") {
                composable("home") {
                    HomeScreen(
                        cloud = cloud,
                        workout = workout,
                        today = appDay(System.currentTimeMillis()).dow(),
                        onWater = model.repo::addWater,
                        onUndoWater = { toast(model.repo.undoWater()?.let { "ยกเลิก ${it.ml} ml แล้ว" } ?: "ไม่มีรายการให้ยกเลิก") },
                        onDay = { day -> onWorkoutStart(); model.start(day); nav.navigate("workout") },
                        onResume = { nav.navigate("workout") },
                        onOtherDays = { nav.navigate("days") },
                        onSignOut = model.repo::signOut,
                    )
                }
                composable("days") {
                    DaysScreen(cloud.plan?.days.orEmpty()) { day ->
                        onWorkoutStart(); model.start(day)
                        nav.navigate("workout") { popUpTo("home") }
                    }
                }
                composable("workout") {
                    workout?.let { w ->
                        WorkoutScreen(
                            w,
                            onExercise = { nav.navigate("exercise/$it") },
                            onFinish = {
                                model.finish { saved ->
                                    if (saved) nav.popBackStack("home", false)
                                    toast(if (saved) "บันทึกแล้ว" else "บันทึกไม่สำเร็จ ข้อมูลยังอยู่ ลองอีกครั้ง")
                                }
                            },
                            onDiscard = { model.discard(); nav.popBackStack("home", false) },
                        )
                    }
                }
                composable("exercise/{index}") { entry ->
                    val index = entry.arguments?.getString("index")?.toIntOrNull() ?: 0
                    workout?.takeIf { index in it.exercises.indices }?.let { w ->
                        ExerciseScreen(
                            w, index,
                            onLog = { kg, reps -> model.logSet(index, kg, reps) },
                            onUndo = { model.undoSet(index) },
                            onAdjustRest = model::adjustRest,
                            onSkipRest = model::skipRest,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ListScreen(content: ScalingLazyListScope.() -> Unit) {
    val state = rememberScalingLazyListState()
    ScreenScaffold(scrollState = state) { padding ->
        ScalingLazyColumn(state = state, contentPadding = padding, modifier = Modifier.fillMaxSize(), content = content)
    }
}

@Composable
fun SignInScreen(configured: Boolean, onSignIn: () -> Unit) = ListScreen {
    item { ListHeader { Text("กินดี") } }
    if (configured) {
        item { Text("ใช้บัญชี Google เดียวกับบนมือถือ", textAlign = TextAlign.Center) }
        item { Button(onClick = onSignIn, modifier = Modifier.fillMaxWidth()) { Text("เข้าสู่ระบบด้วย Google") } }
    } else {
        item { Text("ยังไม่ได้ใส่ google-services.json ตอนสร้างแอป ดูขั้นตอนใน android/README.md", textAlign = TextAlign.Center) }
    }
}

@Composable
fun HomeScreen(
    cloud: CloudState,
    workout: Workout?,
    today: Int,
    onWater: (Int) -> Unit,
    onUndoWater: () -> Unit,
    onDay: (PlanDay) -> Unit,
    onResume: () -> Unit,
    onOtherDays: () -> Unit,
    onSignOut: () -> Unit,
) = ListScreen {
    val day = cloud.plan?.day(today)
    cloud.error?.let { item { Text(it, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center) } }
    item { ListHeader { Text("น้ำ ${cloud.waterMl} / ${cloud.plan?.waterGoalMl ?: "–"} ml") } }
    item {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(250, 500).forEach { ml ->
                FilledTonalButton(onClick = { onWater(ml) }, modifier = Modifier.weight(1f)) {
                    Text("+$ml", Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
                }
            }
        }
    }
    item { CompactButton(onClick = onUndoWater, colors = ButtonDefaults.outlinedButtonColors()) { Text("ยกเลิกแก้วล่าสุด") } }
    item { ListHeader { Text("ยกเวท") } }
    when {
        workout != null -> item {
            Button(
                onClick = onResume,
                modifier = Modifier.fillMaxWidth(),
                secondaryLabel = { Text("${workout.setCount} เซ็ตแล้ว") },
            ) { Text("ทำต่อ") }
        }
        day != null && day.exercises.isNotEmpty() -> item {
            Button(
                onClick = { onDay(day) },
                modifier = Modifier.fillMaxWidth(),
                secondaryLabel = { Text("${day.theme} · ${day.exercises.size} ท่า", maxLines = 2, overflow = TextOverflow.Ellipsis) },
            ) { Text("เริ่มท่าวันนี้") }
        }
        !cloud.planLoaded -> item { Text("กำลังโหลดแผน…") }
        cloud.plan?.days.isNullOrEmpty() -> item { Text("ยังไม่มีแผน สร้างแผนในแอปกินดีบนมือถือก่อน", textAlign = TextAlign.Center) }
        else -> item { Text("วันนี้ไม่มีท่าเวทในแผน", textAlign = TextAlign.Center) }
    }
    if (workout == null && cloud.plan?.days.orEmpty().any { it.exercises.isNotEmpty() }) {
        item { OutlinedButton(onClick = onOtherDays, modifier = Modifier.fillMaxWidth()) { Text("เลือกแผนวันอื่น") } }
    }
    item { CompactButton(onClick = onSignOut, colors = ButtonDefaults.childButtonColors()) { Text("ออกจากระบบ") } }
}

@Composable
fun DaysScreen(days: List<PlanDay>, onDay: (PlanDay) -> Unit) = ListScreen {
    item { ListHeader { Text("เลือกวัน") } }
    items(days.filter { it.exercises.isNotEmpty() }) { day ->
        FilledTonalButton(
            onClick = { onDay(day) },
            modifier = Modifier.fillMaxWidth(),
            secondaryLabel = { Text("${day.theme} · ${day.exercises.size} ท่า", maxLines = 2, overflow = TextOverflow.Ellipsis) },
        ) { Text(DAYS.getOrElse(day.dow) { "" }) }
    }
}

@Composable
fun WorkoutScreen(workout: Workout, onExercise: (Int) -> Unit, onFinish: () -> Unit, onDiscard: () -> Unit) {
    var confirmDiscard by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    ListScreen {
        item { ListHeader { Text(workout.theme.ifBlank { "ยกเวท" }, maxLines = 2, textAlign = TextAlign.Center) } }
        itemsIndexed(workout.exercises) { i, ex ->
            val done = ex.sets.size >= ex.plan.sets
            FilledTonalButton(
                onClick = { onExercise(i) },
                modifier = Modifier.fillMaxWidth(),
                secondaryLabel = { Text("${ex.sets.size}/${ex.plan.sets} เซ็ต · ${ex.plan.reps} ครั้ง" + if (done) " ✓" else "") },
            ) { Text(ex.plan.name, maxLines = 2, overflow = TextOverflow.Ellipsis) }
        }
        if (workout.setCount > 0) {
            item {
                Button(onClick = { if (!saving) { saving = true; onFinish() } }, modifier = Modifier.fillMaxWidth()) {
                    Text("จบและบันทึก ${workout.setCount} เซ็ต")
                }
            }
        }
        item {
            // Two taps: this throws away sets that exist nowhere else.
            CompactButton(
                onClick = { if (confirmDiscard || workout.setCount == 0) onDiscard() else confirmDiscard = true },
                colors = ButtonDefaults.outlinedButtonColors(),
            ) { Text(if (confirmDiscard) "แตะอีกครั้งเพื่อทิ้ง" else "ทิ้ง ไม่บันทึก") }
        }
    }
    // Saving failed if the workout is still here; allow another try.
    LaunchedEffect(saving) { if (saving) { delay(6_000); saving = false } }
}

@Composable
fun ExerciseScreen(
    workout: Workout,
    index: Int,
    onLog: (Double, Int) -> Unit,
    onUndo: () -> Unit,
    onAdjustRest: (Int) -> Unit,
    onSkipRest: () -> Unit,
) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(workout.restEndsAt) {
        now = System.currentTimeMillis()
        while (workout.restLeftMs(now) > 0) {
            delay(200)
            now = System.currentTimeMillis()
        }
    }
    if (workout.restLeftMs(now) > 0) {
        RestScreen(workout, index, now, onAdjustRest, onSkipRest, onUndo)
    } else {
        SetScreen(workout, index, onLog)
    }
}

@Composable
private fun SetScreen(workout: Workout, index: Int, onLog: (Double, Int) -> Unit) {
    val ex = workout.exercises[index]
    val start = workout.prefill(index)
    // Keyed on the set number, so each new set starts from the one before it.
    var kg by rememberSaveable(index, ex.sets.size) { mutableDoubleStateOf(start.first) }
    var reps by rememberSaveable(index, ex.sets.size) { mutableIntStateOf(start.second) }
    var editReps by rememberSaveable(index) { mutableStateOf(false) }
    var turned by remember { mutableFloatStateOf(0f) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }

    fun step(up: Boolean, bezel: Boolean) {
        val sign = if (up) 1 else -1
        if (editReps) reps = stepReps(reps, sign) else kg = stepWeight(kg, sign * if (bezel) 0.5 else 2.5)
    }

    ScreenScaffold {
        Column(
            Modifier
                .fillMaxSize()
                .onRotaryScrollEvent {
                    turned += it.verticalScrollPixels
                    while (kotlin.math.abs(turned) >= BEZEL_STEP_PX) {
                        step(up = turned > 0, bezel = true)
                        turned -= if (turned > 0) BEZEL_STEP_PX else -BEZEL_STEP_PX
                    }
                    true
                }
                .focusRequester(focus)
                .focusable()
                .padding(horizontal = 14.dp, vertical = 22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(Modifier.padding(horizontal = 22.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(ex.plan.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                Text("เซ็ต ${ex.sets.size + 1} จาก ${ex.plan.sets}", style = MaterialTheme.typography.labelSmall)
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StepButton("−") { step(up = false, bezel = false) }
                Value(formatWeight(kg), "kg", !editReps) { editReps = false }
                Value(reps.toString(), "ครั้ง", editReps) { editReps = true }
                StepButton("+") { step(up = true, bezel = false) }
            }
            Button(onClick = { onLog(kg, reps) }, modifier = Modifier.width(130.dp)) {
                Text("จบเซ็ต", Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
            }
        }
    }
}

private const val BEZEL_STEP_PX = 48f

@Composable
private fun StepButton(label: String, onClick: () -> Unit) {
    CompactButton(onClick = onClick, colors = ButtonDefaults.filledTonalButtonColors()) { Text(label) }
}

@Composable
private fun Value(value: String, unit: String, selected: Boolean, onClick: () -> Unit) {
    val color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.clickable(onClick = onClick).padding(4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, color = color, maxLines = 1, style = MaterialTheme.typography.numeralSmall)
        Text(unit, color = color, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun RestScreen(
    workout: Workout, index: Int, now: Long,
    onAdjust: (Int) -> Unit, onSkip: () -> Unit, onUndo: () -> Unit,
) {
    val ex = workout.exercises[index]
    val last = ex.sets.lastOrNull()
    val left = workout.restLeftMs(now)
    val total = maxOf(ex.plan.restSec * 1000L, left)
    ScreenScaffold {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(progress = { left.toFloat() / total }, strokeWidth = 5.dp, modifier = Modifier.fillMaxSize())
            Column(Modifier.padding(top = 14.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(formatRest(left), style = MaterialTheme.typography.numeralLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    StepButton("−15") { onAdjust(-15) }
                    StepButton("+15") { onAdjust(15) }
                }
                CompactButton(onClick = onSkip) { Text("ข้ามพัก") }
                last?.let {
                    Text(
                        "ลบ ${formatWeight(it.weight)} × ${it.reps}",
                        Modifier.clickable(onClick = onUndo).padding(4.dp),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
    }
}
