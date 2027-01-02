package dev.kolektyv.phpstorm

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class PlanOrderTest {
    @Before
    fun language() {
        I18n.override = "uk"
    }

    @After
    fun reset() {
        I18n.override = null
    }

    private val today = LocalDate.parse("2027-01-02")

    private fun item(key: String, benefit: Int? = null, score: Double? = null, added: String? = null, changed: String? = null, status: String = "planned",
        exact: Boolean = true, vararg inside: RoadmapItem) = RoadmapItem(key, null, key, status, items = inside.toList(), total = inside.size, benefit = benefit, score = score,
        added = added?.let(LocalDate::parse), addedExact = exact, changed = changed?.let(LocalDate::parse))

    private fun state(vararg items: RoadmapItem, facts: Boolean = true) =
        RoadmapState(Roadmap(RoadmapVersion("7", 21, null, "", emptyList(), items.toList(), facts), null, "none", 1, null, 0, false))

    private fun group(s: RoadmapState, v: RoadmapView) = RoadmapRules.tree(s, v.copy(today = today)).single()

    private fun keys(nodes: List<SideNode<RoadmapTarget>>): List<String> = nodes.flatMap { listOf(it.key) + keys(it.children) }

    @Test
    fun equalItemsStayAsInThePlanAndUnknownOnesAreLast() {
        val items = listOf(item("none1"), item("zero", 0, 0.0, "2026-12-01", "2026-12-30"), item("b", 80, 20.0, "2026-12-20"), item("none2"),
            item("a", 80, 80.0, "2026-12-20", "2026-12-31"), item("c", 90, 20.0, "2026-12-25", "2026-12-30"))
        fun order(o: PlanOrder) = o.sort(items).map { it.key }
        assertEquals(items.map { it.key }, order(PlanOrder.PLAN))
        assertEquals(listOf("c", "b", "a", "zero", "none1", "none2"), order(PlanOrder.BENEFIT))
        assertEquals(listOf("a", "b", "c", "zero", "none1", "none2"), order(PlanOrder.SCORE))
        assertEquals(listOf("c", "b", "a", "zero", "none1", "none2"), order(PlanOrder.ADDED))
        assertEquals("never changed — last", listOf("a", "zero", "c", "none1", "b", "none2"), order(PlanOrder.CHANGED))
    }

    @Test
    fun aBenefitOfZeroIsAScoreAndNoBenefitIsNot() {
        fun fits(b: PlanBenefit) = listOf(null, 0, 49, 50, 74, 75, 100).filter { b.fits(item("x", it)) }
        assertEquals(listOf(null, 0, 49, 50, 74, 75, 100), fits(PlanBenefit.ANY))
        assertEquals(listOf(0, 49, 50, 74, 75, 100), fits(PlanBenefit.SCORED))
        assertEquals(listOf(50, 74, 75, 100), fits(PlanBenefit.HALF))
        assertEquals(listOf(75, 100), fits(PlanBenefit.HIGH))
    }

    @Test
    fun theLastDaysCountFromTheDayOfTheUser() {
        val at = Instant.parse("2027-01-02T23:30:00Z")
        fun day(zone: String) = LocalDate.now(Clock.fixed(at, ZoneId.of(zone)))
        val i = item("x", added = "2026-12-27")
        assertTrue("2 January in Lisbon: the seventh day", PlanPeriod.ADDED_7.fits(i, day("Europe/Lisbon")))
        assertFalse("3 January in Kyiv: the eighth", PlanPeriod.ADDED_7.fits(i, day("Europe/Kyiv")))
        assertTrue("the server is a day ahead", PlanPeriod.ADDED_7.fits(item("x", added = "2027-01-03"), day("America/New_York")))
        assertTrue(PlanPeriod.ADDED_30.fits(item("x", added = "2026-12-04"), today))
        assertFalse(PlanPeriod.ADDED_30.fits(item("x", added = "2026-12-03"), today))
        assertFalse("added is not changed", PlanPeriod.CHANGED_30.fits(i, today))
        assertTrue(PlanPeriod.CHANGED_7.fits(item("x", added = "2026-01-01", changed = "2027-01-02"), today))
        assertTrue("no date, no filter", PlanPeriod.ANY.fits(item("x"), today))
        assertFalse(PlanPeriod.ADDED_30.fits(item("x"), today))
        val old = item("x", added = "2027-01-01", exact = false, changed = "2027-01-01")
        assertFalse("«yesterday or earlier» is not new", PlanPeriod.ADDED_7.fits(old, today) || PlanPeriod.ADDED_30.fits(old, today))
        assertTrue("the date of the change is exact", PlanPeriod.CHANGED_7.fits(old, today))
    }

    private val nested = state(
        item("shop", status = "active", inside = arrayOf(
            item("pay", 60, 60.0, "2026-12-30"),
            item("cart", status = "done", inside = arrayOf(item("sum", 90, 22.5, "2026-12-16", "2027-01-01", exact = false), item("tax", 95, status = "done"))))),
        item("docs", 40, added = "2026-10-01"),
    )

    @Test
    fun inAnotherOrderTheListIsFlatAndNamesTheSections() {
        val g = group(nested, RoadmapView(order = PlanOrder.BENEFIT))
        assertEquals(listOf("tax", "sum", "pay", "docs", "shop", "cart"), keys(g.children))
        assertNull("nothing is hidden", g.hint)
        assertEquals("заплановано · користь 90 · Усередині: shop › cart", g.children[1].hint)
        assertEquals("в роботі · 0/2 · без оцінки", g.children[4].hint)
        fun hint(o: PlanOrder, key: String) = group(nested, RoadmapView(order = o)).children.first { it.key == key }.hint!!
        assertTrue(hint(PlanOrder.SCORE, "sum").contains("користь ÷ зусилля 22.5 ·"))
        assertTrue("60, not 60.0", hint(PlanOrder.SCORE, "pay").contains("зусилля 60 ·"))
        assertTrue(hint(PlanOrder.SCORE, "docs").endsWith("користь 40, зусилля невідомі"))
        assertTrue(hint(PlanOrder.ADDED, "sum").contains("додано 2026-12-16 або раніше"))
        assertTrue(hint(PlanOrder.ADDED, "pay").contains("додано 2026-12-30 ·"))
        assertTrue(hint(PlanOrder.ADDED, "tax").contains("коли додано — невідомо"))
        assertTrue(hint(PlanOrder.CHANGED, "pay").contains("не змінювався"))
        assertEquals("the whole item stays the target", listOf("pay", "cart"), (g.children[4].open as RoadmapTarget.Item).item.items.map { it.key })
    }

    @Test
    fun theFiltersWorkTogetherAndSayHowManyAreHidden() {
        val high = RoadmapView(benefit = PlanBenefit.HALF)
        val tree = group(nested, high)
        assertEquals("the tree keeps the way", listOf("shop", "pay", "cart", "sum", "tax"), keys(tree.children))
        assertEquals("сховано: 1 з 6", tree.hint)
        val open = high.copy(filter = RoadmapFilter.OPEN)
        assertEquals(listOf("shop", "pay", "cart", "sum"), keys(group(nested, open).children))
        val flat = group(nested, open.copy(order = PlanOrder.BENEFIT))
        assertEquals("flat: only what fits", listOf("sum", "pay"), keys(flat.children))
        assertEquals("сховано: 4 з 6", flat.hint)
        assertEquals(listOf("sum"), keys(group(nested, open.copy(order = PlanOrder.BENEFIT, period = PlanPeriod.CHANGED_7)).children))
        assertEquals("somebody works on it, and it is recent", listOf("pay"),
            keys(group(nested, RoadmapView(RoadmapFilter.NOW, now = setOf("pay", "docs"), period = PlanPeriod.ADDED_7, order = PlanOrder.ADDED)).children))
        val found = open.copy(found = setOf("docs", "tax"), order = PlanOrder.BENEFIT, period = PlanPeriod.ADDED_7)
        assertEquals("a search goes past the filters, in the chosen order", listOf("tax", "docs"), keys(group(nested, found).children))
    }

    @Test
    fun anEmptyResultSaysWhyAndHowToReset() {
        val g = group(nested, RoadmapView(RoadmapFilter.ACTIVE, benefit = PlanBenefit.HIGH, period = PlanPeriod.ADDED_7))
        assertEquals("Таких пунктів у плані немає", g.children.single().text)
        assertEquals("Фільтри: Лише в роботі · Користь від 75 · Додані за останні 7 днів. Кнопка «Скинути фільтри» покаже весь план.", g.children.single().hint)
        assertEquals("сховано: 6 з 6", g.hint)
        assertTrue("an empty plan hides nothing", group(state(), RoadmapView(benefit = PlanBenefit.HIGH, order = PlanOrder.ADDED)).children.isEmpty())
    }

    @Test
    fun theFieldsOfTheServerAreReadAndAnOldOneIsRecognized() {
        fun plan(fields: String) = RoadmapJson.parse("""{"data":{"active":{"id":1,"version":1,"items":[{"key":"a","title":"A","status":"planned"$fields}]}}}""").active!!
        val a = plan(""","benefit":80,"effort":"large","score":20,"added":"2026-12-16","added_exact":false,"changed":"2026-12-30"""")
        assertTrue(a.facts)
        assertEquals(item("a", 80, 20.0, "2026-12-16", "2026-12-30", exact = false).copy(title = "A"), a.items[0])
        val none = plan(""","benefit":null,"effort":null,"score":null,"added":null,"added_exact":false,"changed":null""")
        assertTrue("nothing is scored yet, but the server can say it", none.facts)
        assertNull(none.items[0].benefit ?: none.items[0].added)
        assertNull("no date at all", plan(""","benefit":1,"added":"soon"""").items[0].added)
        assertFalse(plan("").facts)
    }

    @Test
    fun anUnknownSavedChoiceChangesNothing() {
        assertEquals(listOf(PlanOrder.PLAN, PlanBenefit.ANY, PlanPeriod.ANY), listOf(PlanOrder.of("x"), PlanBenefit.of("x"), PlanPeriod.of(null)))
        PlanOrder.entries.forEach { assertEquals(it, PlanOrder.of(it.id)) }
        PlanBenefit.entries.forEach { assertEquals(it, PlanBenefit.of(it.id)) }
        PlanPeriod.entries.forEach { assertEquals(it, PlanPeriod.of(it.id)) }
    }
}
