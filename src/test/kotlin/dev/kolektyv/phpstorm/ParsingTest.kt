package dev.kolektyv.phpstorm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

internal fun sample(name: String): String = File("docs/samples/$name").readText()

class ParsingTest {
    @Test
    fun parsesTaskCard() {
        val card = CollectiveJson.parseTaskCard(sample("task.json"))
        assertEquals("01m8j058btp4ak2pteja6z0yp0", card.id)
        assertEquals("done", card.status)
        assertEquals(2.10809, card.spentUsd, 1e-9)
        assertEquals(3.0, card.budgetUsd!!, 1e-9)
        assertEquals(4, card.nodes.size)
        val second = card.nodes[1]
        assertEquals("01m8j096v86n77adyamxcx6trs", second.id)
        assertEquals("done", second.status)
        assertEquals(4, second.attempts)
        assertEquals("Pure binding comparison module and node:test", card.nodes[0].title)
        assertTrue(card.openQuestions.isEmpty())
        assertEquals("$2.11 / $3.00", Decisions.spend(card))
    }

    @Test
    fun parsesOpenQuestionsOfTaskCard() {
        val json = """{"data":{"id":"t1","title":"T","status":"running","limits":{"budget_usd":null},"spent_usd":0.5,
            "nodes":[],"open_questions":[{"id":"q1","task_id":"t1","node_id":null,"asked_by":"worker","body":"Який шлях?",
            "status":"open","answer":null,"answered_by":null,"created_at":null}]}}"""
        val card = CollectiveJson.parseTaskCard(json)
        assertNull(card.budgetUsd)
        assertEquals(listOf(Question("q1", null, "worker", "Який шлях?", "open")), card.openQuestions)
        assertEquals("$0.50 / —", Decisions.spend(card))
    }

    @Test
    fun parsesFeedPage() {
        val page = CollectiveJson.parseFeedPage(sample("events.json"))
        assertEquals(15, page.events.size)
        assertEquals(35144L, page.lastId)
        assertFalse(page.hasMore)
        val first = page.events.first()
        assertEquals(35130L, first.id)
        assertEquals("status", first.kind)
        assertEquals("human", first.actorRole)
        assertEquals("2026-11-28T21:14:41.000000Z", first.createdAt)
        assertTrue(first.summary.startsWith("задача створена"))
    }

    @Test
    fun parsesCursorLastIdGivenAsString() {
        val page = CollectiveJson.parseFeedPage("""{"data":[],"cursor":{"last_id":"77","has_more":true}}""")
        assertEquals(77L, page.lastId)
        assertTrue(page.hasMore)
        val empty = CollectiveJson.parseFeedPage("""{"data":[],"cursor":{"last_id":null,"has_more":false}}""")
        assertNull(empty.lastId)
    }

    @Test
    fun parsesStatus() {
        val status = CollectiveJson.parseStatus(sample("status.json"))
        assertEquals(6, status.activeTasks.size)
        val first = status.activeTasks.first()
        assertEquals("01m8hyfzb3srw04gzq1xz14cax", first.id)
        assertEquals("draft", first.status)
        assertEquals("demo-shop", first.project)
        assertEquals("paused", status.activeTasks[1].status)
        assertEquals(0, status.openQuestions)
        assertEquals(35524L, status.lastEventId)
    }

    @Test
    fun parsesTaskList() {
        val json = """{"data":[{"id":"a","title":"A","status":"done"},{"id":"b","title":"B","status":"failed"}],
            "links":{},"meta":{}}"""
        assertEquals(listOf(TaskSummary("a", "A", "done"), TaskSummary("b", "B", "failed")), CollectiveJson.parseTaskList(json))
    }

    @Test
    fun formatsFeedLine() {
        val e = CollectiveJson.parseFeedPage(sample("events.json")).events.first()
        assertEquals("21:14:41", FeedFormat.time(e.createdAt, java.time.ZoneOffset.UTC))
        val html = FeedFormat.lineHtml(e.copy(summary = "<b> app/Foo.php"), java.time.ZoneOffset.UTC)
        assertTrue(html, html.contains("21:14:41"))
        assertTrue(html, html.contains("<b>status</b> · human"))
        assertTrue(html, html.contains("&lt;b&gt; <a href=\"kolektyv-open:app/Foo.php\">app/Foo.php</a>"))
    }
}
