package dev.kolektyv.phpstorm

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** What the user sees of a plan before the decision: the fields of the server, the room page, the side panel, the questions. */
class PlanViewTest {
    @Before
    fun ukrainian() {
        I18n.override = "uk"
    }

    @After
    fun reset() {
        I18n.override = null
    }

    private fun card(waits: String = """{"plan_rev":4,"critic":null,"uncommitted":null}""", status: String = "plan_review") = CollectiveJson.parseTaskCard(
        """{"data":{"id":"t1","title":"Кошик","status":"$status","goal":"Мета\r\nзадачі","verify_command":"make test","spent_usd":0.1,
        "limits":{"budget_usd":2},"open_questions":[],"plan_waits":$waits,
        "decisions":[{"id":"D1","decision":"Ціна з податком","basis":"human","quote":"з податком"},{"id":"D2","decision":"Округлення вгору","basis":"assumption"},
            {"id":"D3","decision":"Як у Cart","basis":"repository"}],
        "deferred":[{"title":"Знижки","why":"окрема задача"}],"decision_map":{"n1":["D1","D3"]},
        "nodes":[{"id":"n1","title":"Сума","status":"pending","attempts":0,"parent_id":null,"goal":"Порахувати","definition_of_done":"тест зелений","verify_command":null,
            "file_plan":[{"path":"a/Read.php","action":"read"},{"path":"a/New.php","action":"create"},{"path":"a/Cart.php","action":"modify"}],"depends_on":[]},
          {"id":"n2","title":"Вигляд","status":"pending","attempts":0,"parent_id":"n1","goal":"Показати","definition_of_done":null,"verify_command":"npm t",
            "file_plan":["old/style.css"],"depends_on":["n1","gone"]}]}}""",
    )

    @Suppress("UNCHECKED_CAST")
    private fun page(c: TaskCard, exists: (String) -> Boolean = { false }) =
        RoomModel.card(CardViews.of(c, emptySet(), emptySet()), c, exists)

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.list(key: String) = this[key] as List<Map<String, Any?>>

    @Test
    fun readsThePlanOfTheServer() {
        val c = card("""{"plan_rev":4,"critic":"pending","uncommitted":{"count":12,"files":["a/Cart.php"],"why":"чому"}}""")
        assertTrue(c.planWaits && c.plan.criticPending)
        assertEquals(Uncommitted(12, listOf("a/Cart.php"), "чому"), c.plan.uncommitted)
        assertEquals(listOf("D2", "D3"), c.plan.undecided.map { it.id })
        assertEquals(mapOf("n1" to listOf("D1", "D3")), c.plan.decisionMap)
        assertEquals(listOf(PlanFile("old/style.css", "")), c.nodes[1].files)
        assertEquals("n1", c.nodes[1].parentId)
    }

    @Test
    fun anOlderServerGivesAPlanThatCanBeDecided() {
        val c = CollectiveJson.parseTaskCard("""{"data":{"id":"t","title":"T","status":"plan_review","spent_usd":0,"decisions":null,"deferred":null,"decision_map":null,
            "nodes":[{"id":"n","title":"N","status":"pending","attempts":0}],"open_questions":[]}}""")
        assertEquals(PlanInfo(), c.plan)
        assertEquals(listOf(true, true), CardViews.of(c, emptySet(), emptySet()).decisions.map { it.enabled })
        assertEquals(listOf("Кроків: 1"), PlanText.summary(c))
        assertEquals(emptyList<Any>(), page(c).list("nodes")[0]["goal"])
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun thePageGetsTheStepsInWords() {
        val m = page(card()) { it == "a/Cart.php" }
        assertEquals("план чекає вашого рішення", m["statusText"])
        val plan = m["plan"] as Map<String, Any?>
        assertEquals(listOf("Кроків: 2", "Файлів зміниться: 3", "Вирішено без вас: 2"), plan["summary"])
        assertEquals(listOf("припущення", "з коду"), plan.list("undecided").map { it["basis"] })
        assertEquals(listOf("з податком"), plan.list("human").map { it["quote"] })
        assertEquals(listOf(mapOf("t" to "text", "v" to "Мета\nзадачі")), plan["goal"])
        val (first, second) = m.list("nodes")
        assertEquals(listOf("створити", "змінити", "прочитати"), first.list("files").map { it["action"] })
        assertEquals("a link only to a file that exists", listOf("text", "path", "text"), first.list("files").map { (it["path"] as Map<*, *>)["t"] })
        assertEquals("the check of the task, when the step has none", "make test", first["check"])
        assertEquals("D1, D3", first["rules"])
        assertEquals(listOf<Any?>("npm t", "1, ?", true), listOf(second["check"], second["after"], second["child"]))
    }

    @Test
    fun hiddenCharactersOfThePlanAreShown() {
        val c = card()
        val n = c.nodes[0].copy(goal = "a\u202Eb", verifyCommand = "rm\u200B x", files = listOf(PlanFile("a\u200B.php", "modify")))
        val node = page(c.copy(nodes = listOf(n))) { true }.list("nodes")[0]
        assertTrue(node.toString(), "a⟦U+202E⟧b" in node["goal"].toString() && "rm⟦U+200B⟧ x" == node["check"])
        assertEquals(mapOf("t" to "text", "v" to "a⟦U+200B⟧.php"), node.list("files")[0]["path"])
    }

    @Test
    fun anImageOfAPlanIsALink() {
        val c = card()
        val node = page(c.copy(nodes = listOf(c.nodes[0].copy(goal = "як docs/a.png")))) { true }.list("nodes")[0]
        assertEquals(listOf("text", "path"), node.list("goal").map { it["t"] })
    }

    @Test
    fun whileTheCriticWorksThePlanCannotBeApprovedOnlyRejected() {
        val c = card("""{"plan_rev":4,"critic":"pending","uncommitted":null}""")
        val shown = CardViews.of(c, emptySet(), emptySet()).decisions.associateBy { it.decision }
        assertFalse(shown.getValue("approve").enabled)
        assertEquals(I18n.message("plan.critic"), shown.getValue("approve").why)
        assertTrue(shown.getValue("reject").enabled)
        assertNotNull(Decisions.refusal("approve", c))
        assertNull(Decisions.refusal("approve", card()))
    }

    @Test
    fun aRoleGetsTheWordsOfTheUser() {
        assertEquals(listOf("reject", "retry"), listOf("plan", "approve", "reject", "pause", "resume", "accept", "retry", "cancel").filter(Decisions::needsReason))
        assertEquals(listOf(false, false, true, true, false), listOf(null, " \n", "ні", "x".repeat(2000), "x".repeat(2001)).map(Decisions::reasonFits))
        assertTrue("Кошик" in Decisions.taskQuestion("reject", card()))
        assertTrue("the approval covers what was decided without the user", "Вирішено без вас: 2" in Decisions.taskQuestion("approve", card()))
    }

    @Test
    fun theSidePanelNamesStatusesAndOffersThePlan() {
        val waiting = CardViews.of(card(), emptySet(), emptySet())
        assertTrue(waiting.planWaits)
        assertEquals("1. Сума", waiting.nodes[0].text)
        val c = card(status = "running")
        val running = CardViews.of(c.copy(nodes = listOf(c.nodes[0], c.nodes[1].copy(status = "blocked", attempts = 3))), emptySet(), emptySet())
        assertFalse(running.planWaits)
        assertEquals(listOf("1. Сума — ще не розпочато", "2. Вигляд — потрібне ваше рішення · спроб: 3"), running.nodes.map { it.text })
        assertEquals("newer_status", StatusText.of("newer_status", 0))
        for (s in StatusText.KNOWN) assertFalse(s, StatusText.of(s).startsWith("status."))
        assertEquals("Кроки: виконано 1 з 2", PlanText.progress(c.copy(nodes = listOf("done", "split", "cancelled", "ready").map { c.nodes[0].copy(status = it) })))
    }

    @Test
    fun withoutTheRoomTabThePlanIsAPage() {
        val text = PlanPage.page(card("""{"plan_rev":4,"critic":"pending","uncommitted":{"count":2,"files":["a/Cart.php"],"why":"чому"}}""")).text
        for (part in listOf("Вирішено без вас: 2", "D2. Округлення вгору (припущення)", "створити  a/New.php", "і ще 1", "чому", "npm t", "Критик плану", "«з податком»")) {
            assertTrue(part, part in text)
        }
    }
}
