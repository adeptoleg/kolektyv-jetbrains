package dev.kolektyv.phpstorm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedCursorTest {
    private fun ev(id: Long) = FeedEvent(id, "message", "worker", "a", "s$id", null)

    @Test
    fun cursorMovesToLastIdAndDropsSeenEvents() {
        val cursor = FeedCursor()
        assertEquals(0L, cursor.after)
        val page = CollectiveJson.parseFeedPage(sample("events.json"))
        val fresh = cursor.accept(page)
        assertEquals(15, fresh.size)
        assertEquals(35144L, cursor.after)

        // The same page again (a repeated poll) gives nothing new and keeps the cursor.
        assertTrue(cursor.accept(page).isEmpty())
        assertEquals(35144L, cursor.after)

        // An empty page with last_id null keeps the cursor.
        assertTrue(cursor.accept(FeedPage(emptyList(), null, false)).isEmpty())
        assertEquals(35144L, cursor.after)

        // A next page: only the newer event passes; output is oldest first.
        val next = cursor.accept(FeedPage(listOf(ev(35146), ev(35144), ev(35145)), 35146, false))
        assertEquals(listOf(35145L, 35146L), next.map { it.id })
        assertEquals(35146L, cursor.after)
    }

    @Test
    fun cursorNeverMovesBack() {
        val cursor = FeedCursor(100)
        assertTrue(cursor.accept(FeedPage(listOf(ev(50)), 50, false)).isEmpty())
        assertEquals(100L, cursor.after)
    }
}

class TaskPickerTest {
    @Test
    fun activeFirstThenRecentDoneWithoutDuplicates() {
        val active = listOf(TaskSummary("a1", "A1", "running"), TaskSummary("a2", "A2", "paused"))
        val done = (1..7).map { TaskSummary("d$it", "D$it", "done") } + TaskSummary("a1", "A1", "done")
        val entries = TaskPicker.entries(listOf(active[0], active[1]), listOf(TaskSummary("a1", "A1", "done")) + done)
        assertEquals(listOf("a1", "a2", "d1", "d2", "d3", "d4", "d5"), entries.map { it.id })
    }
}

class ApiErrorsTest {
    @Test
    fun mapsErrorJsonToMessage() {
        val e = ApiErrors.fromResponse(422, """{"error":"invalid_decision","message":"Рішення недоступне в цьому статусі"}""")
        assertEquals(422, e.status)
        assertEquals("invalid_decision", e.error)
        assertEquals("Рішення недоступне в цьому статусі", e.message)
    }

    @Test
    fun mapsMessageWithoutErrorField() {
        val e = ApiErrors.fromResponse(401, """{"message":"Unauthenticated."}""")
        assertNull(e.error)
        assertEquals("Unauthenticated.", e.message)
    }

    @Test
    fun fallsBackForNonJsonBody() {
        assertEquals("Сервер Колективу відповів HTTP 502", ApiErrors.fromResponse(502, "<html>Bad gateway</html>").message)
        assertEquals("Сервер Колективу відповів HTTP 500", ApiErrors.fromResponse(500, "").message)
        assertEquals("Сервер Колективу відповів HTTP 500", ApiErrors.fromResponse(500, """{"error":"x"}""").message)
    }
}

class ApiUrlTest {
    @Test
    fun buildsUrlAndDropsEmptyQueryValues() {
        assertEquals(
            "http://127.0.0.1:18200/api/v1/events?task=t1&limit=200",
            CollectiveApi.buildUrl("http://127.0.0.1:18200/", "/api/v1/events", mapOf("task" to "t1", "after" to null, "limit" to "200")),
        )
        assertEquals("http://h/api/v1/tasks", CollectiveApi.buildUrl("http://h", "/api/v1/tasks", mapOf("status" to null)))
        assertEquals("http://h/api/v1/tasks?status=done", CollectiveApi.buildUrl("http://h", "/api/v1/tasks", mapOf("status" to "done")))
    }
}

class DecisionsTest {
    @Test
    fun taskDecisionsDependOnStatus() {
        assertEquals(listOf("plan"), Decisions.forTask("draft"))
        assertEquals(listOf("approve", "reject"), Decisions.forTask("plan_review"))
        assertEquals(listOf("pause"), Decisions.forTask("running"))
        assertEquals(listOf("resume"), Decisions.forTask("paused"))
        assertTrue(Decisions.forTask("done").isEmpty())
    }

    @Test
    fun nodeDecisionsOnlyForBlocked() {
        assertEquals(listOf("accept", "retry", "cancel"), Decisions.forNode("blocked"))
        assertTrue(Decisions.forNode("working").isEmpty())
    }

    @Test
    fun defaultReason() {
        assertEquals("з IDE", CollectiveApi.DEFAULT_REASON)
    }
}
