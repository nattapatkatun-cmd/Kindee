package kindee.core

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.roundToInt
import kotlinx.serialization.Serializable

/** `minute` is the default time, for the reminders whose time the user can change. */
enum class Rule(val group: String, val title: String, val about: String, val on: Boolean, val minute: Int? = null) {
    WATER("ร่างกาย", "ดื่มน้ำ", "เมื่อตามเป้าไม่ทัน ดูตอน 11:00 15:00 และ 19:00", true),
    WEIGHT("ร่างกาย", "ชั่งน้ำหนัก", "เมื่อวันนี้ยังไม่มีค่า", true, 8 * 60 + 30),
    BED("ร่างกาย", "เข้านอน", "30 นาทีก่อนเวลาที่กินดีแนะนำ", true),
    MEAL("อาหาร", "ลืมบันทึกมื้อ", "1 ชั่วโมงหลังเวลาที่ปกติบันทึกมื้อนั้น", true),
    PROTEIN("อาหาร", "โปรตีนขาด", "บอกว่าขาดอีกกี่กรัม", true, 19 * 60),
    CALORIES("อาหาร", "แคลอรีเหลือหรือเกิน", "สรุปของวัน", false, 20 * 60),
    WORKOUT("ออกกำลังกาย", "วันนี้มีเวท", "เมื่อยังไม่ได้เริ่ม", true, 17 * 60 + 30),
    STEPS("ออกกำลังกาย", "ก้าวยังน้อย", "เมื่อต่ำกว่าปกติของคุณมาก", false, 18 * 60),
    RECOVERY("สุขภาพ", "การฟื้นตัวเช้านี้", "เมื่อข้อมูลการนอนเข้า", true),
    RHR("สุขภาพ", "ชีพจรขณะพักสูงผิดปกติ", "สูงกว่าปกติของคุณ 3 วันติด", true, 9 * 60),
    STALL("สุขภาพ", "น้ำหนักนิ่ง", "ไม่ขยับ 2 สัปดาห์", true, 9 * 60),
    WEEKLY("สรุปและระบบ", "สรุปประจำสัปดาห์", "เช้าวันจันทร์", true, 8 * 60 + 30),
    BODYCOMP("สรุปและระบบ", "ถึงเวลาวัด InBody", "ครบ 4 สัปดาห์จากครั้งก่อน", false, 9 * 60),
    SYNC("สรุปและระบบ", "ซิงค์มีปัญหา", "ไม่มีข้อมูลเข้าเกิน 2 วัน", true, 9 * 60),
}

/** What a tapped reminder opens in Kindee: a key of DEEP_LINKS in index.html. Null = the sync screen. */
val Rule.page: String?
    get() = when (this) {
        Rule.WATER, Rule.PROTEIN, Rule.CALORIES -> "dashboard"
        Rule.MEAL -> "analyze"
        Rule.WEIGHT, Rule.STALL, Rule.BODYCOMP -> "weight"
        Rule.WORKOUT, Rule.STEPS -> "fitness-today"
        Rule.BED, Rule.RECOVERY, Rule.RHR -> "fitness-sleep"
        Rule.WEEKLY -> "fitness-insights"
        Rule.SYNC -> null
    }

@Serializable
data class MealHabit(val name: String, val from: String, val at: String)

/** settings/notifyPlan (WATCH.md): what only the web app computes. */
@Serializable
data class NotifyPlan(
    val v: Int, val date: String, val cal: Int = 0, val pro: Int = 0, val bedtime: String? = null,
    val meals: List<MealHabit> = emptyList(), val stall: Boolean = false, val bodyCompDate: String? = null,
)

fun parseNotifyPlan(text: String?): NotifyPlan? =
    text?.let { runCatching { json.decodeFromString<NotifyPlan>(it) }.getOrNull() }?.takeIf { it.v == 1 }

data class LoggedMeal(val minute: Int, val kcal: Double, val protein: Double)

/** Today as the server has it. Null = unknown, which is never treated as "not done". */
data class Facts(
    val plan: NotifyPlan? = null,
    val waterMl: Int = 0, val waterGoalMl: Int? = null, val waterIds: Set<String> = emptySet(),
    val meals: List<LoggedMeal> = emptyList(),
    val weighed: Boolean = false,
    val workout: String? = null, val trained: Boolean = false,
    val recovery: String? = null, val sleepScore: Int? = null, val nightHours: Double? = null,
    val rhr: Map<LocalDate, Int> = emptyMap(),
    val steps: Int? = null, val usualSteps: Int? = null,
    val lastData: LocalDate? = null,
)

data class Notice(val rule: Rule, val key: String, val title: String, val text: String)

/** Minutes since the app day's midnight: 01:00 at night is 25:00. */
fun minuteOfDay(epochMs: Long, zone: ZoneId): Int {
    val t = Instant.ofEpochMilli(epochMs).atZone(zone).toLocalTime()
    return t.hour * 60 + t.minute + if (t.hour < 4) 24 * 60 else 0
}

/** `sent` holds, per key, the last app day it was sent. */
class Reminders(private val enabled: Set<Rule>, private val times: Map<Rule, Int> = emptyMap(), private val zone: ZoneId = ZoneId.systemDefault()) {
    private fun minuteOf(rule: Rule) = times[rule] ?: rule.minute ?: 0

    fun due(now: Long, f: Facts, sent: Map<String, LocalDate>): List<Notice> {
        val today = appDay(now, zone)
        val minute = minuteOfDay(now, zone)
        val all = enabled.sorted().mapNotNull { rule -> check(rule, today, minute, f) }
            .filter { n -> sent[n.key]?.let { ChronoUnit.DAYS.between(it, today) >= gapDays(n.rule) } ?: true }
        // Bedtime comes on top, or a busy day would leave no room for it.
        var room = MAX_A_DAY - sent.count { (key, day) -> day == today && !key.startsWith(Rule.BED.name) }
        return all.filter { it.rule == Rule.BED || room-- > 0 }
    }

    /** When to look again. */
    fun next(now: Long, plan: NotifyPlan?): Long {
        val today = appDay(now, zone)
        fun at(day: LocalDate, m: Int) = day.atStartOfDay(zone).plusMinutes(m.toLong()).toInstant().toEpochMilli()
        val minutes = enabled.flatMap { rule ->
            when (rule) {
                Rule.WATER -> WATER_CHECKS
                Rule.BED -> listOfNotNull(bed(plan)?.minus(BED_LEAD))
                Rule.MEAL -> plan?.meals.orEmpty().map { clock(it.at) + MEAL_DELAY }
                Rule.RECOVERY -> (6 * 60 + 30..11 * 60 + 30 step 60).toList()
                else -> listOf(minuteOf(rule))
            }
        }.ifEmpty { return Long.MAX_VALUE }
        return listOf(today, today.plusDays(1)).flatMap { d -> minutes.map { at(d, it) } }.filter { it > now }.min()
    }

    private fun check(rule: Rule, today: LocalDate, now: Int, f: Facts): Notice? {
        fun inWindow(from: Int, length: Int = WINDOW) = now in from until from + length
        val bed = bed(f.plan?.takeIf { age(it, today) <= 2 })
        if (rule == Rule.BED) {
            if (bed == null || !inWindow(bed - BED_LEAD, 45)) return null
            return Notice(rule, rule.name, "ใกล้เวลานอนแล้ว", "คืนนี้แนะนำเข้านอน ${f.plan!!.bedtime}")
        }
        // Quiet while asleep.
        if (now < 5 * 60 || now >= (bed ?: (23 * 60))) return null
        if (rule.minute != null && !inWindow(minuteOf(rule))) return null
        fun notice(title: String, text: String, key: String = rule.name) = Notice(rule, key, title, text)
        val fresh = f.plan?.takeIf { it.date == today.toString() }
        val recent = f.plan?.takeIf { age(it, today) <= 3 }
        return when (rule) {
            Rule.BED -> null
            Rule.WATER -> {
                val goal = f.waterGoalMl ?: return null
                val check = WATER_CHECKS.firstOrNull { inWindow(it) } ?: return null
                val pace = goal * (check - 8 * 60) / (14.0 * 60)
                if (f.waterMl >= pace * 0.75) return null
                notice("ดื่มน้ำหน่อยไหม", "วันนี้ ${f.waterMl} จาก $goal ml", "WATER@$check")
            }
            Rule.WEIGHT -> if (f.weighed) null else notice("ชั่งน้ำหนักเช้านี้", "วันนี้ยังไม่มีค่าน้ำหนัก")
            Rule.MEAL -> {
                val habit = f.plan?.takeIf { age(it, today) <= 14 }?.meals.orEmpty().firstOrNull { m ->
                    inWindow(clock(m.at) + MEAL_DELAY, 90) && f.meals.none { it.minute >= clock(m.from) }
                } ?: return null
                notice("บันทึก${habit.name}หรือยัง", "ปกติบันทึกประมาณ ${habit.at}", "MEAL@${habit.name}")
            }
            Rule.PROTEIN -> {
                val eaten = f.meals.sumOf { it.protein }.roundToInt()
                if (fresh == null || fresh.pro <= 0 || f.meals.isEmpty() || fresh.pro - eaten < maxOf(20, fresh.pro * 15 / 100)) return null
                notice("โปรตีนขาดอีก ${fresh.pro - eaten} กรัม", "วันนี้ได้ $eaten จาก ${fresh.pro} กรัม")
            }
            Rule.CALORIES -> {
                if (fresh == null || fresh.cal <= 0 || f.meals.isEmpty()) return null
                val eaten = f.meals.sumOf { it.kcal }.roundToInt()
                val left = fresh.cal - eaten
                notice(if (left >= 0) "เหลืออีก $left kcal" else "เกินเป้า ${-left} kcal", "วันนี้กิน $eaten จาก ${fresh.cal} kcal")
            }
            Rule.WORKOUT -> if (f.workout == null || f.trained) null else notice("วันนี้มีเวท", f.workout.ifEmpty { "เปิดโปรแกรมวันนี้ได้เลย" })
            Rule.STEPS -> {
                val usual = f.usualSteps ?: return null
                val steps = f.steps ?: return null
                if (usual < 2000 || steps >= usual * 0.6) return null
                notice("วันนี้เดินน้อยกว่าปกติ", "$steps ก้าว จากปกติทั้งวันประมาณ $usual")
            }
            Rule.RECOVERY -> {
                if (now !in 6 * 60 until 12 * 60) return null
                val advice = when (f.recovery) { "Optimal" -> "ฟื้นตัวดี ซ้อมหนักได้"; "Moderate" -> "ฟื้นตัวปานกลาง ซ้อมตามปกติ"; "Poor" -> "ฟื้นตัวน้อย วันนี้ควรเบา"; else -> null }
                if (f.sleepScore != null && advice != null) return notice(advice, "Sleep Score ${f.sleepScore}")
                val m = ((f.nightHours ?: return null) * 60).roundToInt()
                notice("ข้อมูลการนอนเข้าแล้ว", "นอน ${m / 60} ชม. ${m % 60} นาที เปิดกินดีเพื่อดูการฟื้นตัว")
            }
            Rule.RHR -> {
                val days = f.rhr.filterKeys { it < today && it >= today.minusDays(28) }.toSortedMap()
                val last = days.keys.toList().takeLast(3)
                val before = (days - last.toSet()).values.sorted()
                if (last.size < 3 || last.first() < today.minusDays(4) || before.size < 7) return null
                val usual = before[before.size / 2]
                if (last.any { days.getValue(it) < usual + 5 }) return null
                notice("ชีพจรขณะพักสูงกว่าปกติ 3 วันติด", "ล่าสุด ${days.getValue(last.last())} จากปกติ $usual bpm อาจพักไม่พอหรือกำลังไม่สบาย")
            }
            Rule.STALL -> if (recent?.stall != true) null else notice("น้ำหนักนิ่งมา 2 สัปดาห์", "เปิดกินดีดูการวิเคราะห์ก่อนปรับเป้า")
            Rule.WEEKLY -> if (today.dayOfWeek != DayOfWeek.MONDAY) null else notice("สรุปสัปดาห์ที่แล้ว", "เปิดกินดีเพื่อดูรายงาน")
            Rule.BODYCOMP -> {
                val days = ChronoUnit.DAYS.between(date(f.plan?.bodyCompDate) ?: return null, today)
                if (days < 28) null else notice("ถึงเวลาวัด InBody", "ครั้งล่าสุด $days วันก่อน")
            }
            Rule.SYNC -> {
                val days = ChronoUnit.DAYS.between(f.lastData ?: return null, today)
                if (days <= 2) null else notice("ไม่มีข้อมูลสุขภาพเข้ามา $days วัน", "กดค้างที่ไอคอนกินดี แล้วเลือก ตั้งค่าซิงค์")
            }
        }
    }

    private fun bed(plan: NotifyPlan?) = plan?.bedtime?.let { b -> clock(b).let { if (it < 12 * 60) it + 24 * 60 else it } }
    private fun age(plan: NotifyPlan, today: LocalDate) = date(plan.date)?.let { ChronoUnit.DAYS.between(it, today) } ?: Long.MAX_VALUE
    private fun date(s: String?) = s?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
    private fun gapDays(rule: Rule) = when (rule) { Rule.RHR, Rule.BODYCOMP -> 7; Rule.STALL -> 14; Rule.SYNC -> 3; else -> 1 }

    companion object {
        const val MAX_A_DAY = 4
        private const val WINDOW = 120
        private const val BED_LEAD = 30
        private const val MEAL_DELAY = 60
        private val WATER_CHECKS = listOf(11 * 60, 15 * 60, 19 * 60)
        /** "12:30" → minutes; also reads "12.30", as some locales write it. */
        fun clock(s: String): Int = runCatching { LocalTime.parse(s.replace('.', ':').padStart(5, '0')) }.getOrDefault(LocalTime.MIDNIGHT).let { it.hour * 60 + it.minute }
    }
}
