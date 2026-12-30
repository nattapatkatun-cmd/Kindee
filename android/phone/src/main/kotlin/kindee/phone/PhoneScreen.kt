package kindee.phone

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kindee.core.Reminders
import kindee.core.Rule
import kotlin.math.roundToInt

data class ScreenState(
    val configured: Boolean = true,
    val available: Boolean = true,
    val signedIn: Boolean = false,
    val granted: Set<String> = emptySet(),
    val wanted: Set<String> = emptySet(),
    val report: Report = Report(),
    val busy: Boolean = false,
    val canNotify: Boolean = false,
    val reminders: List<ReminderSetting> = emptyList(),
    val version: String = "",
    val update: Release? = null,
    val updating: Boolean = false,
    val updateError: String? = null,
    /** Read when allowed, never needed: SpO2, VO2 max, skin temperature. */
    val extras: Set<String> = emptySet(),
)

// Calm Journal, the web app's colours (index.html, data-theme). The ones it has no name for are set
// too, or Material's purple shows through.
internal val Dark = darkColorScheme(
    primary = Color(0xFF8FA87C), onPrimary = Color(0xFF181815),
    background = Color(0xFF181815), onBackground = Color(0xFFEEECE2), surface = Color(0xFF181815), onSurface = Color(0xFFEEECE2),
    surfaceContainerHighest = Color(0xFF1F1F1B), surfaceVariant = Color(0xFF2C2C26), onSurfaceVariant = Color(0xFFA5A596),
    outline = Color(0xFF75756A), outlineVariant = Color(0xFF3A3A33), error = Color(0xFFE09A8D), onError = Color(0xFF181815),
)
internal val Light = lightColorScheme(
    primary = Color(0xFF55704A), onPrimary = Color.White,
    background = Color(0xFFF6F4EE), onBackground = Color(0xFF22221C), surface = Color(0xFFFFFDF8), onSurface = Color(0xFF22221C),
    surfaceContainerHighest = Color(0xFFEFECE1), surfaceVariant = Color(0xFFE4E0D2), onSurfaceVariant = Color(0xFF5C5C50),
    outline = Color(0xFF8C8C7C), outlineVariant = Color(0xFFD5D1C2), error = Color(0xFFA1503F), onError = Color.White,
)

@Composable
fun PhoneScreen(
    s: ScreenState,
    onSignIn: () -> Unit = {}, onSignOut: () -> Unit = {}, onAllow: () -> Unit = {}, onSync: () -> Unit = {},
    onScale: (String) -> Unit = {}, onOpen: () -> Unit = {}, scaleName: (String) -> String = { it },
    onNotify: () -> Unit = {}, onRule: (Rule, Boolean) -> Unit = { _, _ -> }, onTime: (Rule) -> Unit = {}, onUpdate: () -> Unit = {},
    onTest: () -> Unit = {},
) = MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).safeDrawingPadding().padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Not edge to edge on the unfolded screen.
            Column(Modifier.widthIn(max = 480.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Image(painterResource(R.drawable.ic_launcher_foreground), contentDescription = null, modifier = Modifier.size(64.dp))
                    Column {
                        Text("กินดี ซิงค์", style = MaterialTheme.typography.headlineSmall)
                        Muted("ส่งน้ำหนัก การนอน และชีพจรขณะพักเข้ากินดี")
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val canSync = s.signedIn && s.granted.isNotEmpty()
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(onOpen, Modifier.weight(1f).heightIn(min = 48.dp), contentPadding = Tight) { Text("เปิดกินดี") }
                        OutlinedButton(onSync, Modifier.weight(1f).heightIn(min = 48.dp), enabled = canSync && !s.busy, contentPadding = Tight) {
                            Text(if (s.busy) "กำลังซิงค์…" else "ซิงค์ตอนนี้")
                        }
                    }
                    if (canSync) LastSync(s)
                }
                s.report.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                s.update?.let { r ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("มีเวอร์ชันใหม่ ${r.name}", style = MaterialTheme.typography.titleSmall)
                            Muted("ข้อมูลและการล็อกอินไม่หาย ครั้งแรกต้องอนุญาตให้กินดีติดตั้งแอปก่อน แล้วกลับมากดอีกครั้ง")
                            Button(onUpdate, Modifier.fillMaxWidth(), enabled = !s.updating) { Text(if (s.updating) "กำลังดาวน์โหลด…" else "อัปเดต") }
                        }
                    }
                }
                s.updateError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                when {
                    !s.configured -> Text("ยังไม่ได้ใส่ google-services.json ตอนสร้างแอป ดูขั้นตอนใน android/README.md")
                    !s.available -> Text("เครื่องนี้ไม่มี Health Connect หรือยังไม่ได้อัปเดต")
                    !s.signedIn -> {
                        Text("ใช้บัญชี Google เดียวกับในกินดี")
                        Button(onSignIn, Modifier.fillMaxWidth()) { Text("เข้าสู่ระบบด้วย Google") }
                    }
                    else -> Ready(s, onAllow, onScale, scaleName)
                }
                if (s.signedIn) ReminderList(s, onNotify, onRule, onTime, onTest)
                Muted("กลับมาหน้านี้ได้โดยกดค้างที่ไอคอนกินดี แล้วเลือก ตั้งค่าซิงค์")
                Muted(
                    "อ่านจาก Health Connect เท่านั้น ไม่เขียนกลับ: น้ำหนัก (ไม่อ่านไขมันหรือมวลกล้ามเนื้อ) และหัวใจ การนอน การออกกำลังกาย กับ SpO2 VO2 max อุณหภูมิผิวถ้าอนุญาต " +
                        "ชีพจรขณะพักคำนวณในเครื่องนี้ ส่งเฉพาะน้ำหนัก การนอน ผลชีพจร และค่าเสริมของแต่ละวันเข้าบัญชีกินดีของคุณ",
                )
                if (s.version.isNotEmpty()) Muted("เวอร์ชัน ${s.version}")
                if (s.signedIn) TextButton(onSignOut, Modifier.align(Alignment.CenterHorizontally)) { Text("ออกจากระบบ") }
            }
        }
    }
}

/** For two buttons side by side on a narrow screen. */
private val Tight = PaddingValues(horizontal = 12.dp, vertical = 8.dp)

@Composable
private fun LastSync(s: ScreenState) {
    val last = if (s.report.at > 0) "ซิงค์ล่าสุด " + SimpleDateFormat("d/M HH:mm", Locale.US).format(Date(s.report.at)) else "ยังไม่เคยซิงค์"
    Text(
        last + if (BACKGROUND in s.granted) " · ซิงค์เองประมาณทุกชั่วโมง" else " · ซิงค์เมื่อเปิดแอปนี้เท่านั้น",
        Modifier.fillMaxWidth(), textAlign = TextAlign.Center, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun Ready(s: ScreenState, onAllow: () -> Unit, onScale: (String) -> Unit, scaleName: (String) -> String) {
    val r = s.report
    if (!s.granted.containsAll(s.wanted)) {
        Text(if (s.granted.isEmpty()) "ต้องอนุญาตให้อ่าน Health Connect ก่อน" else "ยังอนุญาตไม่ครบ บางอย่างจะไม่ซิงค์")
        Button(onAllow, Modifier.fillMaxWidth()) { Text("อนุญาต Health Connect") }
    }
    val weight = WEIGHT in s.granted
    val heart = s.granted.containsAll(HEART)
    if (!weight && !heart) return
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Cell("น้ำหนัก", r.kg?.toString(), "กก.", r.kgDate, weight, Modifier.weight(1f))
                Cell("การนอน", r.sleep?.let { h -> (h * 60).roundToInt().let { "%d:%02d".format(Locale.US, it / 60, it % 60) } }, "ชม.", r.sleepDate, heart, Modifier.weight(1f))
                Cell("ชีพจรขณะพัก", r.bpm?.toString(), "bpm", r.bpmDate, heart, Modifier.weight(1f))
            }
            if (weight) {
                // Two scales rarely agree, so exactly one is used. One already in use needs no choosing.
                val choose = r.scales.size > 1 || (r.scale == null && r.scales.isNotEmpty())
                when {
                    r.scales.isEmpty() -> Muted("ยังไม่มีน้ำหนักใน Health Connect ใน 30 วันที่ผ่านมา")
                    choose -> Text(if (r.scale == null) "เลือกแอปตาชั่งที่จะใช้" else "แอปตาชั่ง", style = MaterialTheme.typography.titleSmall)
                }
                if (choose) r.scales.forEach { app ->
                    Row(Modifier.fillMaxWidth().clickable { onScale(app) }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = app == r.scale, onClick = { onScale(app) })
                        Text(scaleName(app))
                    }
                }
            }
            if (heart && !s.granted.containsAll(s.extras)) {
                Muted("อ่านเพิ่มได้ ไม่บังคับ: ${extraNames(s.extras - s.granted)}")
                OutlinedButton(onAllow, Modifier.fillMaxWidth()) { Text("อนุญาตค่าเสริม") }
            }
            Fold("ค่าเหล่านี้มาจากไหน") {
                if (weight) Muted("น้ำหนัก: ใช้ค่าแรกของวัน" + (r.scale?.let { " จาก ${scaleName(it)}" } ?: "") + " และไม่ทับค่าที่กรอกเอง")
                if (heart) Muted("การนอน: จากนาฬิกา กินดีใช้เฉพาะคืนที่ Polar ไม่มีข้อมูลและไม่ได้กรอกเอง")
                if (heart) Muted("ชีพจรขณะพัก: คำนวณจากช่วงที่ตื่นและอยู่นิ่ง ต้องมีข้อมูลการนอนของคืนนั้น และหัวใจตอนตื่นอย่างน้อย 2 ชั่วโมง วันที่ข้อมูลไม่พอจะเว้นว่าง ค่าของวันนี้จะมาพรุ่งนี้ อาจไม่ตรงกับใน Samsung Health เพราะ Samsung ไม่ส่งค่าของตัวเองให้แอปอื่น")
                fun last(value: String?, date: String?) = value?.let { "ล่าสุด $it (${shortDate(date)})" } ?: "Samsung Health ยังไม่ส่งค่ามา"
                if (OXYGEN in s.granted) Muted("SpO2: ออกซิเจนในเลือดช่วงหลับ ถ้าไม่มีใช้ค่าระหว่างวัน " + last(r.oxygen?.let { "$it%" }, r.oxygenDate))
                if (VO2_MAX in s.granted) Muted("VO2 max: นาฬิกาประเมินตอนออกกำลังกายที่บันทึกบนนาฬิกา " + last(r.vo2Max?.toString(), r.vo2MaxDate))
                if (SKIN in s.granted) Muted("อุณหภูมิผิว: ต่างจากปกติของคุณกี่องศาช่วงหลับ " + last(r.skin?.let { "%+.1f°C".format(Locale.US, it) }, r.skinDate))
            }
        }
    }
}

private fun extraNames(p: Set<String>) =
    listOf(OXYGEN to "SpO2", VO2_MAX to "VO2 max", SKIN to "อุณหภูมิผิว").filter { it.first in p }.joinToString(" ") { it.second }

/** 2026-12-27 → 27/12 */
private fun shortDate(date: String?) = date?.split("-")?.takeIf { it.size == 3 }?.let { (_, m, d) -> "${d.toInt()}/${m.toInt()}" }

@Composable
private fun Cell(title: String, value: String?, unit: String, date: String?, allowed: Boolean, modifier: Modifier) = Column(modifier) {
    Muted(title)
    Text(
        if (value == null) buildAnnotatedString { append("–") } else buildAnnotatedString {
            append(value)
            withStyle(SpanStyle(fontSize = MaterialTheme.typography.bodySmall.fontSize)) { append(" $unit") }
        },
        style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.primary,
    )
    if (!allowed) Muted("ยังไม่อนุญาต") else shortDate(date)?.let { Muted(it) }
}

@Composable
private fun ReminderList(s: ScreenState, onNotify: () -> Unit, onRule: (Rule, Boolean) -> Unit, onTime: (Rule) -> Unit, onTest: () -> Unit) = Card(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("การแจ้งเตือน", style = MaterialTheme.typography.titleMedium)
                Text("เปิดอยู่ ${s.reminders.count { it.on }}/${s.reminders.size}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
            }
            OutlinedButton(onTest, enabled = s.canNotify, contentPadding = Tight) { Text("ทดสอบแจ้งเตือน") }
        }
        Muted("รวมไม่เกินวันละ ${Reminders.MAX_A_DAY} ครั้ง ไม่นับเตือนเข้านอน เงียบช่วงนอน และไม่เตือนสิ่งที่ทำแล้ว")
        if (!s.canNotify) Button(onNotify, Modifier.fillMaxWidth()) { Text("อนุญาตการแจ้งเตือน") }
        s.reminders.groupBy { it.rule.group }.forEach { (group, rows) ->
            Fold(group, "${rows.count { it.on }}/${rows.size}") {
                rows.forEach { r ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(r.rule.title)
                            Muted(r.rule.about)
                            if (r.rule == Rule.STEPS && r.on && STEPS !in s.granted) Muted("ยังไม่ได้อนุญาตให้อ่านก้าวใน Health Connect ปิดแล้วเปิดใหม่เพื่ออนุญาต")
                        }
                        r.minute?.let { m -> TimePill("%02d:%02d".format(Locale.US, m / 60, m % 60), r.on) { onTime(r.rule) } }
                        Switch(r.on, { onRule(r.rule, it) }, Modifier.testTag(r.rule.name), enabled = s.canNotify)
                    }
                }
            }
        }
    }
}

@Composable
private fun TimePill(time: String, enabled: Boolean, onClick: () -> Unit) {
    val color = MaterialTheme.colorScheme.primary
    Surface(
        onClick, Modifier.alpha(if (enabled) 1f else 0.4f), enabled, CircleShape,
        color = color.copy(alpha = 0.14f), contentColor = color, border = BorderStroke(1.dp, color.copy(alpha = 0.5f)),
    ) { Text(time, Modifier.padding(horizontal = 12.dp, vertical = 6.dp), style = MaterialTheme.typography.labelLarge) }
}

/** A heading that opens and closes what is under it. Closed at first. */
@Composable
private fun Fold(title: String, count: String? = null, content: @Composable () -> Unit) {
    var open by rememberSaveable(title) { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button) { open = !open }.heightIn(min = 48.dp).semantics { stateDescription = if (open) "กางอยู่" else "พับอยู่" },
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = if (count == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary)
        count?.let { Muted(it) }
        Icon(painterResource(R.drawable.ic_chevron), contentDescription = null, Modifier.size(20.dp).rotate(if (open) 180f else 0f), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (open) content()
}

@Composable
private fun Muted(text: String) = Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
