package dev.kolektyv.phpstorm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BalloonTrackerTest {
    private fun card(
        status: String,
        nodes: List<NodeInfo> = emptyList(),
        questions: List<Question> = emptyList(),
        id: String = "t1",
    ) = TaskCard(id, "Task $id", status, 0.0, 1.0, nodes, questions)

    private fun node(id: String, status: String) = NodeInfo(id, "Node $id", status, 1)
    private fun q(id: String) = Question(id, null, "worker", "Питання $id", "open")

    private fun kinds(alerts: List<Alert>) = alerts.map {
        when (it) {
            is Alert.StatusChanged -> "status:${it.task.status}"
            is Alert.NodeBlocked -> "blocked:${it.node.id}"
            is Alert.NewQuestion -> "question:${it.question.id}"
        }
    }

    @Test
    fun firstPollIsBaselineWithoutBalloons() {
        val t = BalloonTracker()
        assertTrue(t.update(card("plan_review", listOf(node("n1", "blocked")), listOf(q("q1")))).isEmpty())
    }

    @Test
    fun taskFirstSeenAfterBaselinePollAlerts() {
        val t = BalloonTracker()
        assertTrue(t.update(card("running", listOf(node("n1", "blocked")), listOf(q("q1")), id = "a")).isEmpty())
        t.baselineDone()
        // A task tracked at the baseline poll keeps its baseline state.
        assertTrue(t.update(card("running", listOf(node("n1", "blocked")), listOf(q("q1")), id = "a")).isEmpty())
        // A task first seen after the baseline poll alerts for its whole state.
        assertEquals(
            listOf("status:plan_review", "blocked:n2", "question:q2"),
            kinds(t.update(card("plan_review", listOf(node("n2", "blocked"), node("n3", "working")), listOf(q("q2")), id = "b"))),
        )
        assertTrue(t.update(card("plan_review", listOf(node("n2", "blocked")), listOf(q("q2")), id = "b")).isEmpty())
        // A new task with a status outside the balloon statuses alerts only for its questions.
        assertEquals(listOf("question:q3"), kinds(t.update(card("running", questions = listOf(q("q3")), id = "c"))))
    }

    @Test
    fun statusChangeToBalloonStatusesOnly() {
        val t = BalloonTracker()
        t.update(card("planning"))
        assertEquals(listOf("status:plan_review"), kinds(t.update(card("plan_review"))))
        assertTrue(t.update(card("plan_review")).isEmpty())
        assertTrue(t.update(card("running")).isEmpty())
        assertEquals(listOf("status:paused"), kinds(t.update(card("paused"))))
        assertTrue(t.update(card("running")).isEmpty())
        assertEquals(listOf("status:done"), kinds(t.update(card("done"))))
        assertTrue(BalloonTracker().apply { update(card("running")) }.update(card("failed")).isEmpty())
    }

    @Test
    fun blockedNodeOncePerBlocking() {
        val t = BalloonTracker()
        t.update(card("running", listOf(node("n1", "working"), node("n2", "working"))))
        assertEquals(
            listOf("blocked:n1"),
            kinds(t.update(card("running", listOf(node("n1", "blocked"), node("n2", "working"))))),
        )
        // Stays blocked: no new balloon.
        assertTrue(t.update(card("running", listOf(node("n1", "blocked"), node("n2", "working")))).isEmpty())
        // Leaves blocked, then blocked again: a new balloon.
        assertTrue(t.update(card("running", listOf(node("n1", "ready"), node("n2", "working")))).isEmpty())
        assertEquals(
            listOf("blocked:n1"),
            kinds(t.update(card("running", listOf(node("n1", "blocked"), node("n2", "working"))))),
        )
    }

    @Test
    fun nodeBlockedAtBaselineGivesNoBalloonUntilReblocked() {
        val t = BalloonTracker()
        t.update(card("running", listOf(node("n1", "blocked"))))
        assertTrue(t.update(card("running", listOf(node("n1", "blocked")))).isEmpty())
    }

    @Test
    fun newOpenQuestionOnce() {
        val t = BalloonTracker()
        t.update(card("running", questions = listOf(q("q1"))))
        assertEquals(listOf("question:q2"), kinds(t.update(card("running", questions = listOf(q("q1"), q("q2"))))))
        assertTrue(t.update(card("running", questions = listOf(q("q1"), q("q2")))).isEmpty())
        // A question that was answered and is gone does not come back as new.
        t.update(card("running", questions = listOf(q("q2"))))
        assertTrue(t.update(card("running", questions = listOf(q("q2")))).isEmpty())
    }

    @Test
    fun tasksAreTrackedSeparately() {
        val t = BalloonTracker()
        t.update(card("running", id = "a"))
        t.update(card("running", id = "b"))
        assertTrue(t.update(card("running", id = "a")).isEmpty())
        assertEquals(listOf("status:paused"), kinds(t.update(card("paused", id = "b"))))
    }

    @Test
    fun pollsTasksThatLeftTheActiveListUntilTerminal() {
        val t = BalloonTracker()
        t.update(card("running", id = "a"))
        t.update(card("done", id = "old"))
        assertEquals(listOf("x", "a"), t.idsToPoll(listOf("x")))
        t.update(card("done", id = "a"))
        assertEquals(listOf("x"), t.idsToPoll(listOf("x")))
        t.update(card("running", id = "gone"))
        t.forget("gone")
        assertEquals(listOf("x"), t.idsToPoll(listOf("x")))
    }

    @Test
    fun alertTextIsUkrainian() {
        val t = BalloonTracker()
        t.update(card("planning"))
        val a = t.update(card("plan_review")).single()
        assertEquals("Колектив: план чекає рішення", a.title)
        assertEquals("Task t1", a.text)
    }
}
