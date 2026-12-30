package kindee.core

import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals

class GlimpseTest {
    private val bkk = ZoneId.of("Asia/Bangkok")
    private fun at(d: Int, h: Int, m: Int = 0) = LocalDateTime.of(2026, 12, d, h, m).atZone(bkk).toInstant().toEpochMilli()
    private fun drink(id: String, ml: Int, sentAt: Long?, date: String = "2026-12-28") = OwnDrink(WaterEvent(id, date, ml, 0, "phone"), sentAt)
    private val facts = Facts(
        plan = NotifyPlan(1, "2026-12-28", cal = 2000, pro = 140), waterMl = 750, waterGoalMl = 2700, waterIds = setOf("a"),
        meals = listOf(LoggedMeal(480, 420.5, 30.2), LoggedMeal(750, 610.0, 41.0)),
    )
    private val read = Glimpse.of(facts, at(28, 13), bkk)

    @Test fun `today's numbers against today's goal`() {
        val v = widgetView(true, Glimpse.parse(read.toText()), emptyList(), at(28, 14), bkk)
        assertEquals(WidgetView(true, 1031, 970, 71, 140, 750, 2700, at(28, 13)), v)
        assertEquals(-200, widgetView(true, read.copy(kcal = 2200.0), emptyList(), at(28, 14), bkk).kcalLeft)
    }

    @Test fun `a goal of another day is not used`() {
        val g = Glimpse.of(facts.copy(plan = facts.plan!!.copy(date = "2026-12-27")), at(28, 13), bkk)
        val v = widgetView(true, g, emptyList(), at(28, 14), bkk)
        assertEquals(listOf<Int?>(1031, null, 71, null), listOf(v.kcal, v.kcalLeft, v.protein, v.proGoal))
    }

    @Test fun `yesterday's reading is gone at 4 in the morning`() {
        assertEquals(970, widgetView(true, read, emptyList(), at(29, 3, 59), bkk).kcalLeft)
        assertEquals(WidgetView(true), widgetView(true, read, emptyList(), at(29, 4), bkk))
        assertEquals(WidgetView(false), widgetView(false, read, emptyList(), at(28, 14), bkk))
    }

    @Test fun `each drink counts once, from the tap on`() {
        fun water(vararg own: OwnDrink) = widgetView(true, read, own.toList(), at(28, 14), bkk).waterMl
        assertEquals(1000, water(drink("b", 250, null)), "waiting")
        assertEquals(1000, water(drink("b", 250, at(28, 13, 30))), "sent after the reading")
        assertEquals(750, water(drink("a", 250, at(28, 13, 1))), "the reading has it already")
        assertEquals(750, water(drink("a", 250, null)), "stored, but the answer was lost")
        assertEquals(750, water(drink("c", 250, at(28, 12))), "deleted in the web app since")
        assertEquals(750, water(drink("d", 250, null, "2026-12-27")), "yesterday's")
        assertEquals(250, widgetView(true, null, listOf(drink("b", 250, null)), at(28, 14), bkk).waterMl)
    }
}
