package dev.kolektyv.phpstorm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ConnectionGenerationTest {
    @Test
    fun firstObservationKeepsGenerationZero() {
        val g = ConnectionGeneration()
        assertEquals(0L, g.observe("http://a", "t1"))
        assertEquals(0L, g.observe("http://a", "t1"))
        assertTrue(g.isCurrent(0))
    }

    @Test
    fun urlChangeStartsNewGenerationAndOldOneIsStale() {
        val g = ConnectionGeneration()
        val old = g.observe("http://a", "t1")
        val new = g.observe("http://b", "t1")
        assertEquals(old + 1, new)
        assertFalse(g.isCurrent(old))
        assertTrue(g.isCurrent(new))
    }

    @Test
    fun tokenChangeOrRemovalStartsNewGeneration() {
        val g = ConnectionGeneration()
        g.observe("http://a", "t1")
        assertEquals(1L, g.observe("http://a", "t2"))
        assertEquals(2L, g.observe("http://a", null))
        // Blank and missing tokens are the same connection.
        assertEquals(2L, g.observe("http://a", ""))
        // Back to an earlier pair: still a change, the generation never goes back.
        assertEquals(3L, g.observe("http://a", "t1"))
    }
}

class CardBatchTest {
    private fun card(id: String) = TaskCard(id, "T $id", "running", 0.0, null, emptyList(), emptyList())

    @Test
    fun failingTaskDoesNotStopOtherTasks() {
        val calls = mutableListOf<String>()
        val result = CardBatch.load(listOf("a", "b", "c", "d", "e")) { id ->
            calls += id
            when (id) {
                "b" -> throw CollectiveApiException(500, "server", "внутрішня помилка")
                "c" -> throw CollectiveApiException(404, "not_found", "немає")
                "d" -> throw IllegalStateException("bad json")
                else -> card(id)
            }
        }
        assertEquals(listOf("a", "b", "c", "d", "e"), calls)
        assertEquals(setOf("a", "e"), result.cards.keys)
        assertEquals(setOf("c"), result.missing)
        assertEquals(setOf("b", "d"), result.failed.keys)
        assertEquals("внутрішня помилка", result.failed["b"])
        assertEquals("Не вдалося оновити задач: 2 (внутрішня помилка)", result.failureText())
    }

    @Test
    fun noFailureGivesNoStatusText() {
        val result = CardBatch.load(listOf("a", "b")) { card(it) }
        assertEquals(setOf("a", "b"), result.cards.keys)
        assertNull(result.failureText())
        val one = CardBatch.load(listOf("a", "b")) { if (it == "a") throw CollectiveApiException(0, "connection", "немає з'єднання") else card(it) }
        assertEquals("Помилка картки задачі: немає з'єднання", one.failureText())
    }

    private class Stop : RuntimeException()

    @Test
    fun beforeEachExceptionStopsTheBatch() {
        val calls = mutableListOf<String>()
        try {
            CardBatch.load(listOf("a", "b", "c"), beforeEach = { if (calls.size == 1) throw Stop() }) { calls += it; card(it) }
            fail("Stop expected")
        } catch (_: Stop) {
        }
        assertEquals(listOf("a"), calls)
    }
}

class ActionStatusTest {
    @Test
    fun errorStaysUntilDismissed() {
        val s = ActionStatus()
        s.start()
        s.error("сервер недоступний")
        assertEquals(ActionStatus.Result("Помилка: сервер недоступний", true), s.current)
        // A later success of an action started earlier does not hide the error.
        s.success("Відповідь надіслано")
        assertEquals(true, s.current?.error)
        s.dismiss()
        assertNull(s.current)
    }

    @Test
    fun startingAnotherActionClearsTheError() {
        val s = ActionStatus()
        s.error("x")
        s.start()
        assertNull(s.current)
        s.success("Рішення надіслано")
        assertEquals(ActionStatus.Result("Рішення надіслано", false), s.current)
    }

    @Test
    fun newerErrorReplacesSuccessAndOlderError() {
        val s = ActionStatus()
        s.success("Повідомлення надіслано")
        s.error("a")
        s.error("b")
        assertEquals("Помилка: b", s.current?.text)
    }
}
