package kindee.core

import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class RemindersTest {
    private val bkk = ZoneId.of("Asia/Bangkok")
    private val today = LocalDate.of(2026, 12, 29)   // a Tuesday
    private fun at(h: Int, m: Int = 0, d: Int = 29) = LocalDateTime.of(2026, 12, d, h, m).atZone(bkk).toInstant().toEpochMilli()
    private val plan = parseNotifyPlan(File(System.getProperty("fixtures"), "notify.json").readText())!!
    private fun titles(now: Long, f: Facts, vararg rules: Rule, sent: Map<String, LocalDate> = emptyMap(), times: Map<Rule, Int> = emptyMap()) =
        Reminders(rules.toSet(), times, bkk).due(now, f, sent).map { it.title }

    @Test fun `reads the plan the web app publishes`() {
        assertEquals(NotifyPlan(1, "2026-12-29", 2200, 150, "23:10", listOf(MealHabit("มื้อเที่ยง", "11:00", "12:30")), true, "2026-11-20"), plan)
        assertNull(parseNotifyPlan("""{"v":2,"date":"x"}"""))
        assertNull(parseNotifyPlan("nonsense"))
    }

    @Test fun `every reminder opens a page the web app knows, except the one about syncing`() {
        val links = json.decodeFromString<Map<String, String>>(File(System.getProperty("fixtures"), "links.json").readText())
        assertEquals(links, Rule.entries.mapNotNull { r -> r.page?.let { r.name to it } }.toMap())
        assertEquals(listOf(Rule.SYNC), Rule.entries.filter { it.page == null })
    }

    @Test fun `water only when behind, once per check`() {
        val f = Facts(waterGoalMl = 2800, waterMl = 300)
        assertEquals(1, titles(at(15, 5), f, Rule.WATER).size)
        assertEquals(0, titles(at(15, 5), f.copy(waterMl = 1200), Rule.WATER).size)
        assertEquals(0, titles(at(14), f, Rule.WATER).size)
        assertEquals(0, titles(at(15, 5), f, Rule.WATER, sent = mapOf("WATER@900" to today)).size)
        assertEquals(1, titles(at(19, 5), f, Rule.WATER, sent = mapOf("WATER@900" to today)).size)
        assertEquals(0, titles(at(15, 5), Facts(waterMl = 0), Rule.WATER).size, "no goal known")
    }

    @Test fun `what is done is not reminded, and times can be moved`() {
        assertEquals(1, titles(at(8, 40), Facts(), Rule.WEIGHT).size)
        assertEquals(0, titles(at(8, 40), Facts(weighed = true), Rule.WEIGHT).size)
        assertEquals(0, titles(at(8, 40), Facts(), Rule.WEIGHT, times = mapOf(Rule.WEIGHT to 7 * 60 + 540)).size)
        assertEquals(0, titles(at(12), Facts(), Rule.WEIGHT).size, "too late to matter")
        assertEquals(1, titles(at(18), Facts(workout = "Push"), Rule.WORKOUT).size)
        assertEquals(0, titles(at(18), Facts(workout = "Push", trained = true), Rule.WORKOUT).size)
        assertEquals(0, titles(at(18), Facts(), Rule.WORKOUT).size, "rest day")
    }

    @Test fun `food compares with today's own goal`() {
        val f = Facts(plan, meals = listOf(LoggedMeal(8 * 60, 600.0, 40.0)))
        assertEquals(listOf("บันทึกมื้อเที่ยงหรือยัง"), titles(at(13, 40), f, Rule.MEAL))
        assertEquals(0, titles(at(13, 40), f.copy(meals = f.meals + LoggedMeal(12 * 60, 500.0, 30.0)), Rule.MEAL).size)
        assertEquals(listOf("โปรตีนขาดอีก 110 กรัม"), titles(at(19, 10), f, Rule.PROTEIN))
        assertEquals(0, titles(at(19, 10), f.copy(meals = listOf(LoggedMeal(800, 900.0, 135.0))), Rule.PROTEIN).size, "close enough")
        assertEquals(listOf("เหลืออีก 1600 kcal"), titles(at(20, 10), f, Rule.CALORIES))
        assertEquals(listOf("เกินเป้า 100 kcal"), titles(at(20, 10), f.copy(meals = listOf(LoggedMeal(800, 2300.0, 150.0))), Rule.CALORIES))
        assertEquals(0, titles(at(20, 10), f.copy(plan = plan.copy(date = "2026-12-28")), Rule.CALORIES, Rule.PROTEIN).size, "yesterday's goal")
    }

    @Test fun `bedtime, also after midnight, and quiet afterwards`() {
        assertEquals(1, titles(at(22, 45), Facts(plan), Rule.BED).size)
        assertEquals(0, titles(at(21), Facts(plan), Rule.BED).size)
        val late = Facts(plan.copy(bedtime = "01:00"))
        assertEquals(1, titles(at(0, 35, d = 30), late, Rule.BED).size)
        assertEquals(0, titles(at(23, 20), Facts(plan, waterGoalMl = 2800), Rule.CALORIES, times = mapOf(Rule.CALORIES to 23 * 60 + 15)).size, "asleep")
    }

    @Test fun `recovery says what is known`() {
        assertEquals(listOf("ฟื้นตัวน้อย วันนี้ควรเบา"), titles(at(8), Facts(recovery = "Poor", sleepScore = 35, nightHours = 3.25), Rule.RECOVERY))
        assertEquals("นอน 3 ชม. 15 นาที เปิดกินดีเพื่อดูการฟื้นตัว", Reminders(setOf(Rule.RECOVERY), zone = bkk).due(at(8), Facts(nightHours = 3.25), emptyMap()).single().text)
        assertEquals(0, titles(at(8), Facts(), Rule.RECOVERY).size)
    }

    @Test fun `a raised resting heart rate needs three days and a baseline`() {
        fun rhr(vararg last: Int) = Facts(rhr = (4..14).associate { today.minusDays(it.toLong()) to 58 } + last.mapIndexed { i, v -> today.minusDays(3L - i) to v })
        assertEquals(1, titles(at(9, 5), rhr(64, 63, 66), Rule.RHR).size)
        assertEquals(0, titles(at(9, 5), rhr(64, 60, 66), Rule.RHR).size)
        assertEquals(0, titles(at(9, 5), Facts(rhr = (1..5).associate { today.minusDays(it.toLong()) to 70 }), Rule.RHR).size)
        assertEquals(0, titles(at(9, 5), rhr(64, 63, 66), Rule.RHR, sent = mapOf("RHR" to today.minusDays(3))).size, "said this week")
    }

    @Test fun `the slow ones`() {
        assertEquals(1, titles(at(9, 5), Facts(plan), Rule.STALL).size)
        assertEquals(0, titles(at(9, 5), Facts(plan.copy(date = "2026-12-20")), Rule.STALL).size)
        assertEquals(1, titles(at(9, 5), Facts(plan), Rule.BODYCOMP).size)
        assertEquals(0, titles(at(8, 35), Facts(), Rule.WEEKLY).size)
        assertEquals(1, titles(at(8, 35, d = 28), Facts(), Rule.WEEKLY).size)
        assertEquals(1, titles(at(9, 5), Facts(lastData = today.minusDays(3)), Rule.SYNC).size)
        assertEquals(0, titles(at(9, 5), Facts(lastData = today.minusDays(2)), Rule.SYNC).size)
        assertEquals(0, titles(at(9, 5), Facts(), Rule.SYNC).size, "never had any")
        assertEquals(1, titles(at(18, 5), Facts(steps = 2000, usualSteps = 8000), Rule.STEPS).size)
        assertEquals(0, titles(at(18, 5), Facts(steps = 6000, usualSteps = 8000), Rule.STEPS).size)
    }

    @Test fun `four a day at most, bedtime on top`() {
        val sent = (1..4).associate { "X$it" to today }
        assertEquals(0, titles(at(18), Facts(workout = "Push"), Rule.WORKOUT, sent = sent).size)
        assertEquals(1, titles(at(18), Facts(workout = "Push"), Rule.WORKOUT, sent = sent.mapValues { today.minusDays(1) }).size)
        assertEquals(1, titles(at(22, 45), Facts(plan), Rule.BED, sent = sent).size)
    }

    @Test fun `the next look`() {
        val r = Reminders(setOf(Rule.WEIGHT, Rule.MEAL, Rule.BED), zone = bkk)
        assertEquals(at(13, 30), r.next(at(9), plan))
        assertEquals(at(22, 40), r.next(at(13, 30), plan))
        assertEquals(at(8, 30, d = 30), r.next(at(22, 40), plan))
        assertEquals(at(8, 30, d = 30), r.next(at(1, 0, d = 30), plan), "after midnight")
        assertEquals(Long.MAX_VALUE, Reminders(emptySet(), zone = bkk).next(at(9), plan))
        assertNotNull(Rule.entries.all { it.title.isNotEmpty() })
    }
}
