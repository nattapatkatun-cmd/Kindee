package kindee.wear

import android.view.ViewConfiguration
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.ScalingLazyListScope
import androidx.wear.compose.foundation.lazy.ScalingLazyListState
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.itemsIndexed
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.foundation.pager.HorizontalPager
import androidx.wear.compose.foundation.pager.PagerState
import androidx.wear.compose.foundation.pager.rememberPagerState
import androidx.wear.compose.material3.AnimatedPage
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.HorizontalPagerScaffold
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.compose.navigation.SwipeDismissableNavHost
import androidx.wear.compose.navigation.composable
import androidx.wear.compose.navigation.rememberSwipeDismissableNavController
import kindee.core.ExerciseLog
import kindee.core.LibraryExercise
import kindee.core.PlanDay
import kindee.core.PlanExercise
import kindee.core.WatchPlan
import kindee.core.Workout
import kindee.core.appDay
import kindee.core.dow
import kindee.core.formatRest
import kindee.core.formatThousands
import kindee.core.formatWeight
import kindee.core.stepReps
import kindee.core.stepWeight
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

private val DAYS = listOf("อาทิตย์", "จันทร์", "อังคาร", "พุธ", "พฤหัสบดี", "ศุกร์", "เสาร์")
private const val PAGE_WATER = 0
private const val PAGE_PROGRAM = 1

@Composable
fun KindeeWearApp(model: MainViewModel, onSignIn: () -> Unit, onWorkoutStart: () -> Unit, toast: (String) -> Unit) {
    val cloud by model.cloud.collectAsStateWithLifecycle()
    val workout by model.workout.collectAsStateWithLifecycle()
    MaterialTheme(colorScheme = KindeeColors) {
        AppScaffold {
            if (!cloud.signedIn) {
                SignInScreen(cloud.configured, onSignIn)
                return@AppScaffold
            }
            val nav = rememberSwipeDismissableNavController()
            val showFinish by model.showFinish.collectAsStateWithLifecycle()
            LaunchedEffect(showFinish) { if (showFinish) nav.popBackStack("home", false) }
            val pages = rememberPagerState(initialPage = if (workout != null) PAGE_PROGRAM else PAGE_WATER) { 2 }
            val open by model.open.collectAsStateWithLifecycle()
            LaunchedEffect(open) {
                val page = open ?: return@LaunchedEffect
                nav.popBackStack("home", false)
                pages.scrollToPage(if (page == MainActivity.OPEN_PROGRAM) PAGE_PROGRAM else PAGE_WATER)
                if (page == MainActivity.OPEN_PROGRAM) workout?.lastIndex?.let { nav.navigate("exercise/$it") }
                model.open.value = null
            }
            SwipeDismissableNavHost(nav, startDestination = "home") {
                composable("home") {
                    HomeScreen(
                        pages = pages,
                        showProgram = showFinish,
                        water = {
                            WaterScreen(
                                cloud,
                                onWater = model.repo::addWater,
                                onUndo = { toast(model.repo.undoWater()?.let { "ยกเลิก ${it.ml} ml แล้ว" } ?: "ไม่มีรายการให้ยกเลิก") },
                            )
                        },
                        program = {
                            ProgramScreen(
                                cloud, workout,
                                today = appDay(System.currentTimeMillis()).dow(),
                                onStart = { day, index ->
                                    onWorkoutStart()
                                    model.start(day)
                                    nav.navigate("exercise/$index")
                                },
                                onExercise = { nav.navigate("exercise/$it") },
                                onFinish = {
                                    model.finish { saved ->
                                        toast(if (saved) "บันทึกแล้ว" else "บันทึกไม่สำเร็จ ข้อมูลยังอยู่ ลองอีกครั้ง")
                                    }
                                },
                                onDiscard = model::discard,
                                onAdd = { nav.navigate("pick/-1") },
                                onOtherDays = { nav.navigate("days") },
                                onSignOut = model.repo::signOut,
                                showFinish = showFinish,
                                onFinishShown = { model.showFinish.value = false },
                            )
                        },
                    )
                }
                composable("days") {
                    DaysScreen(cloud.plan?.days.orEmpty()) { day ->
                        onWorkoutStart()
                        model.start(day)
                        nav.popBackStack("home", false)
                    }
                }
                composable("exercise/{index}") { entry ->
                    val index = entry.arguments?.getString("index")?.toIntOrNull() ?: 0
                    val bpm by rememberHeartRate()
                    workout?.takeIf { index in it.exercises.indices }?.let { w ->
                        ExerciseScreen(
                            w, index, bpm,
                            onLog = { kg, reps -> model.logSet(index, kg, reps) },
                            onUndo = { model.undoSet(index) },
                            onAdjustRest = model::adjustRest,
                            onSkipRest = model::skipRest,
                            onSwap = if (cloud.plan?.library.isNullOrEmpty()) null else ({ nav.navigate("pick/$index") }),
                        )
                    }
                }
                // -1 adds an exercise, anything else replaces that one.
                composable("pick/{index}") { entry ->
                    val index = entry.arguments?.getString("index")?.toIntOrNull() ?: -1
                    val plan = cloud.plan ?: return@composable
                    val today = appDay(System.currentTimeMillis()).dow()
                    val day = plan.day(today)?.takeIf { it.exercises.isNotEmpty() } ?: PlanDay(today)
                    PickScreen(
                        plan,
                        inUse = workout?.exercises?.map { it.plan } ?: day.exercises,
                        replacing = workout?.exercises?.getOrNull(index)?.plan,
                    ) { picked ->
                        if (workout == null) onWorkoutStart()
                        val at = if (index < 0) model.add(picked, day) else model.swap(index, picked)
                        // A new entry: the old one would bring back the weight typed for the old exercise.
                        nav.popBackStack("home", false)
                        nav.navigate("exercise/$at")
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
fun SignInScreen(configured: Boolean, onSignIn: () -> Unit) = ScreenScaffold {
    Column(
        Modifier.fillMaxSize().padding(horizontal = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
    ) {
        Icon(painterResource(R.drawable.ic_workout), contentDescription = null, tint = Violet, modifier = Modifier.size(38.dp))
        Text("KIN DEE • WORKOUT", color = Violet, style = MaterialTheme.typography.titleSmall)
        if (configured) {
            Text("ใช้บัญชี Google เดียวกับบนมือถือ", style = MaterialTheme.typography.bodySmall, maxLines = 1)
            Row(
                Modifier.clip(CircleShape).background(Color(0xFFF1EAFF)).clickable(onClick = onSignIn)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Image(painterResource(R.drawable.ic_google), contentDescription = null, modifier = Modifier.size(18.dp))
                Text("เข้าสู่ระบบด้วย Google", color = Color(0xFF1C1033), style = MaterialTheme.typography.labelSmall, maxLines = 1)
            }
        } else {
            Text(
                "ยังไม่ได้ใส่ google-services.json ตอนสร้างแอป ดูขั้นตอนใน android/README.md",
                style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center,
            )
        }
    }
}

/** Water, and one swipe to the left, today's programme. */
@Composable
fun HomeScreen(pages: PagerState, showProgram: Boolean = false, water: @Composable () -> Unit, program: @Composable () -> Unit) {
    LaunchedEffect(showProgram) { if (showProgram) pages.scrollToPage(PAGE_PROGRAM) }
    HorizontalPagerScaffold(pagerState = pages) {
        HorizontalPager(state = pages) { page ->
            AnimatedPage(page, pages) { if (page == PAGE_WATER) water() else program() }
        }
    }
}

@Composable
fun WaterScreen(cloud: CloudState, onWater: (Int) -> Unit, onUndo: () -> Unit) = ScreenScaffold {
    val goal = cloud.plan?.waterGoalMl?.takeIf { it > 0 }
    Column(
        Modifier.fillMaxSize().padding(top = 22.dp, bottom = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Text("น้ำดื่มวันนี้", style = MaterialTheme.typography.titleSmall)
        Box(Modifier.size(82.dp), contentAlignment = Alignment.Center) {
            WaterGauge(if (goal == null) 0f else cloud.waterMl.toFloat() / goal, Modifier.fillMaxSize())
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(painterResource(R.drawable.ic_drop), contentDescription = null, tint = Water, modifier = Modifier.size(13.dp))
                Text(formatThousands(cloud.waterMl), style = MaterialTheme.typography.titleMedium)
                Text("/ ${goal?.let(::formatThousands) ?: "–"} ml", style = MaterialTheme.typography.bodyExtraSmall)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(250, 500).forEach { ml ->
                Pill("+$ml ml", color = Color(0xFFBFE1FF), fill = Color(0xFF14293B), outline = Color(0xFF2F5B7E), padV = 10.dp) { onWater(ml) }
            }
        }
        Pill("ยกเลิกแก้วล่าสุด", icon = R.drawable.ic_undo, color = Color(0xFFD5C7FF), fill = Color.Transparent, padV = 4.dp,
            style = MaterialTheme.typography.labelSmall, onClick = onUndo)
        when {
            cloud.error != null -> Text(
                cloud.error, Modifier.padding(horizontal = 48.dp), color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyExtraSmall, textAlign = TextAlign.Center, maxLines = 2,
            )
            goal != null -> Text("เป้าหมาย ${cloud.waterMl * 100 / goal}%", color = Muted, style = MaterialTheme.typography.bodyExtraSmall)
        }
    }
}

/** Today's exercises before the workout, and the workout itself once it has started. */
@Composable
fun ProgramScreen(
    cloud: CloudState,
    workout: Workout?,
    today: Int,
    onStart: (PlanDay, Int) -> Unit,
    onExercise: (Int) -> Unit,
    onFinish: () -> Unit,
    onDiscard: () -> Unit,
    onOtherDays: () -> Unit,
    onSignOut: () -> Unit,
    onAdd: () -> Unit = {},
    showFinish: Boolean = false,
    onFinishShown: () -> Unit = {},
) {
    val day = cloud.plan?.day(today)?.takeIf { it.exercises.isNotEmpty() }
    val exercises = workout?.exercises ?: day?.exercises.orEmpty().map { ExerciseLog(it) }
    var confirmDiscard by remember(workout?.startedAt) { mutableStateOf(false) }
    var saving by remember(workout?.startedAt) { mutableStateOf(false) }
    // Saving failed if the workout is still here; allow another try.
    LaunchedEffect(saving) { if (saving) { delay(6_000); saving = false } }

    val canAdd = !cloud.plan?.library.isNullOrEmpty()
    val list = rememberScalingLazyListState(initialCenterItemIndex = 0)
    LaunchedEffect(showFinish) {
        if (showFinish) {
            list.scrollToItem(exercises.size + if (canAdd) 2 else 1)   // title, exercises, "add", then the finish button
            onFinishShown()
        }
    }
    Box(Modifier.fillMaxSize()) {
        ProgramList(list, startButton = workout == null && day != null) {
            if (exercises.isEmpty()) {
                item { ListHeader { Text("โปรแกรมวันนี้") } }
                item {
                    Text(
                        cloud.error ?: when {
                            !cloud.planLoaded -> "กำลังโหลดแผน…"
                            cloud.plan?.days.isNullOrEmpty() -> "ยังไม่มีแผน สร้างแผนในแอปกินดีบนมือถือก่อน"
                            else -> "วันนี้ไม่มีท่าเวทในแผน"
                        },
                        textAlign = TextAlign.Center,
                    )
                }
            } else {
                item {
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            (workout?.theme ?: day?.theme).orEmpty().ifBlank { "ยกเวท" },
                            maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
                            style = MaterialTheme.typography.titleSmall,
                        )
                        val done = exercises.count { it.done }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(painterResource(R.drawable.ic_workout), contentDescription = null, tint = Violet, modifier = Modifier.size(14.dp))
                            Bar(done.toFloat() / exercises.size, Modifier.width(70.dp).height(5.dp))
                            Text("$done จาก ${exercises.size} ท่า", color = Muted, style = MaterialTheme.typography.bodyExtraSmall)
                        }
                    }
                }
                itemsIndexed(exercises) { i, ex ->
                    ExerciseRow(ex) { if (workout != null) onExercise(i) else day?.let { onStart(it, i) } }
                }
            }
            if (canAdd) item {
                Pill(if (exercises.isEmpty()) "เลือกท่าเอง" else "เพิ่มท่า", icon = R.drawable.ic_add, color = Color(0xFFD5C7FF), onClick = onAdd)
            }
            if (workout != null) {
                if (workout.setCount > 0) item {
                    Pill(
                        "จบและบันทึก ${workout.setCount} เซ็ต", Modifier.fillMaxWidth(), icon = R.drawable.ic_check,
                        color = Color(0xFF1C1033), fill = Violet, padV = 14.dp,
                    ) { if (!saving) { saving = true; onFinish() } }
                }
                item {
                    // Two taps: this throws away sets that exist nowhere else.
                    Pill(if (confirmDiscard) "แตะอีกครั้งเพื่อทิ้ง" else "ทิ้ง ไม่บันทึก", fill = Color.Transparent, color = Muted) {
                        if (confirmDiscard || workout.setCount == 0) onDiscard() else confirmDiscard = true
                    }
                }
            } else {
                if (cloud.plan?.days.orEmpty().any { it.exercises.isNotEmpty() }) {
                    item { Pill("เลือกแผนวันอื่น", onClick = onOtherDays) }
                }
                item { Pill("ออกจากระบบ", fill = Color.Transparent, color = Muted, onClick = onSignOut) }
            }
        }
        // Not used for "finish": always under the thumb, it would be pressed by accident.
        if (workout == null && day != null) {
            Box(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(START_BUTTON)
                    .background(Color(0xFF4B3F6B)).clickable { onStart(day, 0) }.padding(top = 9.dp),
                contentAlignment = Alignment.TopCenter,
            ) { Text("เริ่มยกเวท", style = MaterialTheme.typography.labelMedium) }
        }
    }
}

private val START_BUTTON = 46.dp

/** Starts right under the clock, and can be scrolled clear of the start button. */
@Composable
private fun ProgramList(state: ScalingLazyListState, startButton: Boolean, content: ScalingLazyListScope.() -> Unit) =
    ScreenScaffold(scrollState = state) {
        ScalingLazyColumn(
            state = state, modifier = Modifier.fillMaxSize(), autoCentering = null,
            contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 24.dp, bottom = if (startButton) START_BUTTON + 24.dp else 44.dp),
            content = content,
        )
    }

@Composable
private fun ExerciseRow(ex: ExerciseLog, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Tile).clickable(onClick = onClick)
        .padding(horizontal = 12.dp, vertical = 6.dp),
    horizontalArrangement = Arrangement.spacedBy(8.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Column(Modifier.weight(1f)) {
        Text(ex.plan.name, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall)
        Text("เซ็ต ${ex.sets.size}/${ex.plan.sets} • ${ex.plan.reps} ครั้ง", color = Muted, style = MaterialTheme.typography.bodyExtraSmall)
    }
    if (ex.done) Icon(painterResource(R.drawable.ic_check), contentDescription = "ครบแล้ว", tint = Violet, modifier = Modifier.size(18.dp))
    else Bar(ex.sets.size.toFloat() / ex.plan.sets, Modifier.width(26.dp).height(7.dp))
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

private val GROUPS = listOf("push" to "Push", "pull" to "Pull", "legs" to "Legs", "core" to "Core", "custom" to "ท่าที่เพิ่มเอง")

/** The app's own exercises, one group at a time. Creating one is left to the phone. */
@Composable
fun PickScreen(plan: WatchPlan, inUse: List<PlanExercise>, replacing: PlanExercise?, onPick: (LibraryExercise) -> Unit) {
    var group by rememberSaveable { mutableStateOf(replacing?.let(plan::entry)?.group) }
    var picked by remember { mutableStateOf(false) }   // the list stays under the finger while it closes
    val open = group
    key(open) {
        ListScreen {
            item { ListHeader { Text(if (replacing == null) "เพิ่มท่า" else "เปลี่ยนท่า") } }
            if (open == null) {
                items(GROUPS.filter { (id, _) -> plan.choices(id, inUse).isNotEmpty() }) { (id, name) ->
                    FilledTonalButton(onClick = { group = id }, modifier = Modifier.fillMaxWidth()) { Text(name) }
                }
            } else {
                items(plan.choices(open, inUse, replacing)) { ex ->
                    FilledTonalButton(
                        onClick = { if (!picked) { picked = true; onPick(ex) } },
                        modifier = Modifier.fillMaxWidth(),
                        secondaryLabel = {
                            val last = ex.lastReps?.let { " · ${formatWeight(ex.lastWeight ?: 0.0)} × $it" }.orEmpty()
                            Text(ex.muscle + last, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        },
                    ) { Text(ex.name, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                }
                item { Pill("หมวดอื่น", fill = Color.Transparent, color = Muted) { group = null } }
            }
        }
    }
}

@Composable
fun ExerciseScreen(
    workout: Workout,
    index: Int,
    bpm: Int?,
    onLog: (Double, Int) -> Unit,
    onUndo: () -> Unit,
    onAdjustRest: (Int) -> Unit,
    onSkipRest: () -> Unit,
    onSwap: (() -> Unit)? = null,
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
        SetScreen(workout, index, bpm, onLog, onSwap)
    }
}

@Composable
private fun SetScreen(workout: Workout, index: Int, bpm: Int?, onLog: (Double, Int) -> Unit, onSwap: (() -> Unit)?) {
    val ex = workout.exercises[index]
    val number = ex.sets.size + 1
    val start = workout.prefill(index)
    // Keyed on the set number, so each new set starts from the one before it.
    var kg by rememberSaveable(index, ex.sets.size) { mutableDoubleStateOf(start.first) }
    var reps by rememberSaveable(index, ex.sets.size) { mutableIntStateOf(start.second) }
    var editReps by rememberSaveable(index) { mutableStateOf(false) }
    var turned by remember { mutableFloatStateOf(0f) }
    // What the system reports for one tick of the bezel; it depends on the screen's density.
    val context = LocalContext.current
    val pxPerTick = remember { ViewConfiguration.get(context).scaledVerticalScrollFactor }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }

    // The buttons and the bezel change the value by the same amount.
    fun step(sign: Int) {
        if (editReps) reps = stepReps(reps, sign) else kg = stepWeight(kg, sign * WEIGHT_STEP_KG)
    }

    ScreenScaffold {
        Column(
            Modifier
                .fillMaxSize()
                .onRotaryScrollEvent {
                    turned -= it.verticalScrollPixels / pxPerTick   // minus: as felt on a Galaxy Watch
                    while (turned >= 0.99f) { step(+1); turned -= 1 }
                    while (turned <= -0.99f) { step(-1); turned += 1 }
                    true
                }
                .focusRequester(focus)
                .focusable()
                .padding(start = 10.dp, end = 10.dp, top = 24.dp, bottom = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                ex.plan.name, Modifier.padding(horizontal = 26.dp),
                maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                Pill(
                    if (ex.done) "เซ็ต $number (แผน ${ex.plan.sets})" else "เซ็ต $number จาก ${ex.plan.sets}",
                    color = Color(0xFFD5C7FF), style = MaterialTheme.typography.labelSmall, padH = 10.dp, padV = 5.dp,
                )
                onSwap?.let {
                    Pill(
                        "เปลี่ยนท่า", icon = R.drawable.ic_swap, fill = Color.Transparent, outline = Color(0xFF4A4458),
                        style = MaterialTheme.typography.labelSmall, padH = 8.dp, padV = 5.dp, onClick = it,
                    )
                }
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StepButton("−") { step(-1) }
                Value(formatWeight(kg), "kg", !editReps) { editReps = false }
                Box(Modifier.width(1.dp).height(34.dp).background(Color(0xFF4A4458)))
                Value(reps.toString(), "ครั้ง", editReps) { editReps = true }
                StepButton("+") { step(+1) }
            }
            // Keeps its place while there is no reading, so nothing moves under the finger.
            Box(Modifier.height(22.dp), contentAlignment = Alignment.Center) {
                bpm?.let {
                    Pill(
                        "$it BPM", icon = R.drawable.ic_heart, color = Pulse, fill = Color(0xFF3A1A20),
                        style = MaterialTheme.typography.labelSmall, padH = 8.dp, padV = 3.dp,
                    )
                }
            }
            Pill(
                "จบเซ็ต (เซ็ต $number)", icon = R.drawable.ic_check, color = Color(0xFF1C1033), fill = Violet, padH = 18.dp, padV = 11.dp,
            ) { onLog(kg, reps) }
            Text(
                if (ex.volumeKg > 0) "รวม ${formatThousands(ex.volumeKg.roundToInt())} kg" else " ",
                color = Muted, style = MaterialTheme.typography.bodyExtraSmall,
            )
        }
    }
}

private const val WEIGHT_STEP_KG = 0.5

@Composable
private fun StepButton(label: String, onClick: () -> Unit) = Box(
    Modifier.size(38.dp).clip(CircleShape).background(Tile).clickable(onClick = onClick),
    contentAlignment = Alignment.Center,
) { Text(label, color = Violet, style = MaterialTheme.typography.titleLarge) }

/** The violet one is the one the buttons and the bezel change. */
@Composable
private fun Value(value: String, unit: String, selected: Boolean, onClick: () -> Unit) {
    Column(Modifier.clickable(onClick = onClick).padding(4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, color = if (selected) Violet else Color.White, maxLines = 1, style = MaterialTheme.typography.numeralSmall)
        Text(unit, color = if (selected) Violet else Muted, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun RestScreen(
    workout: Workout, index: Int, now: Long,
    onAdjust: (Int) -> Unit, onSkip: () -> Unit, onUndo: () -> Unit,
) {
    val ex = workout.exercises[index]
    val left = workout.restLeftMs(now)
    val total = maxOf(ex.plan.restSec * 1000L, left)
    val (kg, reps) = workout.prefill(index)
    val weight = if (kg > 0) "${formatWeight(kg)} kg" else formatWeight(kg)
    // No clock here: the ring runs through its place.
    ScreenScaffold(timeText = {}) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            RestRing(left.toFloat() / total, Modifier.fillMaxSize())
            Column(
                Modifier.padding(top = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text("พักระหว่างเซ็ต", style = MaterialTheme.typography.labelMedium)
                Text(
                    if (ex.done) "ครบ ${ex.plan.sets} เซ็ตแล้ว" else "ถัดไป: เซ็ต ${ex.sets.size + 1} ($weight × $reps)",
                    color = Muted, style = MaterialTheme.typography.bodyExtraSmall, maxLines = 1,
                )
                Text(formatRest(left), style = MaterialTheme.typography.numeralLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    val edge = Color(0xFF4A4458)
                    Pill("−15s", outline = edge, padH = 9.dp, padV = 9.dp) { onAdjust(-15) }
                    Pill("ข้ามพัก", color = Color(0xFFD5C7FF), outline = edge, padH = 9.dp, padV = 9.dp, onClick = onSkip)
                    Pill("+15s", outline = edge, padH = 9.dp, padV = 9.dp) { onAdjust(15) }
                }
                if (ex.sets.isNotEmpty()) {
                    Pill(
                        "ลบเซ็ตนี้", icon = R.drawable.ic_undo, color = Muted, fill = Color.Transparent,
                        style = MaterialTheme.typography.labelSmall, onClick = onUndo,
                    )
                }
            }
        }
    }
}
