package kindee.phone

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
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
)

private val Colors = darkColorScheme(
    primary = Color(0xFFB794FF), onPrimary = Color(0xFF1C1033),
    background = Color(0xFF130F22), onBackground = Color.White, surface = Color(0xFF130F22), onSurface = Color.White,
    surfaceContainerHighest = Color(0xFF241D38), onSurfaceVariant = Color(0xFFB5B0C2),
)

@Composable
fun PhoneScreen(
    s: ScreenState,
    onSignIn: () -> Unit = {}, onSignOut: () -> Unit = {}, onAllow: () -> Unit = {}, onSync: () -> Unit = {},
    onScale: (String) -> Unit = {}, onOpen: () -> Unit = {}, scaleName: (String) -> String = { it },
    onNotify: () -> Unit = {}, onRule: (Rule, Boolean) -> Unit = { _, _ -> }, onTime: (Rule) -> Unit = {}, onUpdate: () -> Unit = {},
) = MaterialTheme(colorScheme = Colors) {
    Surface(Modifier.fillMaxSize()) {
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
                    else -> Ready(s, onAllow, onSync, onScale, scaleName)
                }
                if (s.signedIn) ReminderList(s, onNotify, onRule, onTime)
                s.report.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                OutlinedButton(onOpen, Modifier.fillMaxWidth()) { Text("เปิดกินดี") }
                Muted("กลับมาหน้านี้ได้โดยกดค้างที่ไอคอนกินดี แล้วเลือก ตั้งค่าซิงค์")
                Muted(
                    "อ่านจาก Health Connect เท่านั้น ไม่เขียนกลับ: น้ำหนัก (ไม่อ่านไขมันหรือมวลกล้ามเนื้อ) และหัวใจ การนอน การออกกำลังกาย " +
                        "ชีพจรขณะพักคำนวณในเครื่องนี้ ส่งเฉพาะน้ำหนัก การนอน และผลชีพจรของแต่ละวันเข้าบัญชีกินดีของคุณ",
                )
                if (s.version.isNotEmpty()) Muted("เวอร์ชัน ${s.version}")
                if (s.signedIn) TextButton(onSignOut, Modifier.align(Alignment.CenterHorizontally)) { Text("ออกจากระบบ") }
            }
        }
    }
}

@Composable
private fun Ready(s: ScreenState, onAllow: () -> Unit, onSync: () -> Unit, onScale: (String) -> Unit, scaleName: (String) -> String) {
    val r = s.report
    if (!s.granted.containsAll(s.wanted)) {
        Text(if (s.granted.isEmpty()) "ต้องอนุญาตให้อ่าน Health Connect ก่อน" else "ยังอนุญาตไม่ครบ บางอย่างจะไม่ซิงค์")
        Button(onAllow, Modifier.fillMaxWidth()) { Text("อนุญาต Health Connect") }
    }
    if (WEIGHT in s.granted) Info("น้ำหนัก", r.kg?.let { "$it กก." }, r.kgDate) {
        when {
            r.scales.isEmpty() -> Muted("ยังไม่มีน้ำหนักใน Health Connect ใน 30 วันที่ผ่านมา")
            r.scale == null -> Text("เลือกแอปตาชั่งที่จะใช้")
            else -> Muted("ใช้ค่าแรกของวัน และไม่ทับค่าที่กรอกเอง")
        }
        // Always listed: two scales rarely agree, so exactly one is used.
        r.scales.forEach { app ->
            Row(Modifier.fillMaxWidth().clickable { onScale(app) }, verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = app == r.scale, onClick = { onScale(app) })
                Text(scaleName(app))
            }
        }
    }
    if (s.granted.containsAll(HEART)) Info("การนอนจากนาฬิกา", r.sleep?.let { h -> (h * 60).roundToInt().let { "${it / 60} ชม. ${it % 60} นาที" } }, r.sleepDate) {
        Muted("กินดีใช้เฉพาะคืนที่ Polar ไม่มีข้อมูลและไม่ได้กรอกเอง")
    }
    if (s.granted.containsAll(HEART)) Info("ชีพจรขณะพัก (คำนวณ)", r.bpm?.let { "$it bpm" }, r.bpmDate) {
        Muted("จากช่วงที่ตื่นและอยู่นิ่ง ต้องมีข้อมูลการนอนของคืนนั้น และหัวใจตอนตื่นอย่างน้อย 2 ชั่วโมง วันที่ข้อมูลไม่พอจะเว้นว่าง ค่าของวันนี้จะมาพรุ่งนี้")
    }
    if (s.granted.isNotEmpty()) {
        Button(onSync, Modifier.fillMaxWidth(), enabled = !s.busy) { Text(if (s.busy) "กำลังซิงค์…" else "ซิงค์ตอนนี้") }
        val last = if (r.at > 0) "ซิงค์ล่าสุด " + SimpleDateFormat("d/M HH:mm", Locale.US).format(Date(r.at)) else "ยังไม่เคยซิงค์"
        Text(
            last + if (BACKGROUND in s.granted) " · ซิงค์เองประมาณทุกชั่วโมง" else " · ซิงค์เมื่อเปิดแอปนี้เท่านั้น",
            Modifier.fillMaxWidth(), textAlign = TextAlign.Center, style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun ReminderList(s: ScreenState, onNotify: () -> Unit, onRule: (Rule, Boolean) -> Unit, onTime: (Rule) -> Unit) = Card(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("การแจ้งเตือน", style = MaterialTheme.typography.titleMedium)
        Muted("รวมไม่เกินวันละ ${Reminders.MAX_A_DAY} ครั้ง ไม่นับเตือนเข้านอน เงียบช่วงนอน และไม่เตือนสิ่งที่ทำแล้ว")
        if (!s.canNotify) Button(onNotify, Modifier.fillMaxWidth()) { Text("อนุญาตการแจ้งเตือน") }
        s.reminders.groupBy { it.rule.group }.forEach { (group, rows) ->
            Text(group, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            rows.forEach { r ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(r.rule.title)
                        Muted(r.rule.about)
                        if (r.rule == Rule.STEPS && r.on && STEPS !in s.granted) Muted("ยังไม่ได้อนุญาตให้อ่านก้าวใน Health Connect ปิดแล้วเปิดใหม่เพื่ออนุญาต")
                    }
                    r.minute?.let { m -> TextButton({ onTime(r.rule) }, enabled = r.on) { Text("%02d:%02d".format(Locale.US, m / 60, m % 60)) } }
                    Switch(r.on, { onRule(r.rule, it) }, Modifier.testTag(r.rule.name), enabled = s.canNotify)
                }
            }
        }
    }
}

@Composable
private fun Info(title: String, value: String?, date: String?, more: @Composable () -> Unit) = Card(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Bottom) {
            Text(value ?: "–", style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.primary)
            date?.let { Muted(it) }
        }
        more()
    }
}

@Composable
private fun Muted(text: String) = Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
