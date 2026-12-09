package dev.kolektyv.phpstorm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PollSchedulerTest {
    private val s = 1_000L

    @Test
    fun intervalsMatchTheBudget() {
        assertEquals(5_000L, PollIntervals.SELECTED_MS)
        assertEquals(30_000L, PollIntervals.ACTIVE_CARDS_MS)
        assertEquals(60_000L, PollIntervals.TASK_LIST_MS)
        assertEquals(60_000L, PollIntervals.STATUS_MS)
        assertEquals(30_000L, PollIntervals.BACKGROUND_MS)
    }

    @Test
    fun firstTickRequestsEverything() {
        val p = PollScheduler().due(0, PollMode.WINDOW, "a")
        assertEquals(PollPlan(taskList = true, activeCards = true, selected = "a"), p)
    }

    @Test
    fun selectedTaskIsDueEveryFiveSeconds() {
        val sch = PollScheduler()
        sch.due(0, PollMode.WINDOW, "a")
        val selectedAt = (1..12).filter { sch.due(it * 5 * s, PollMode.WINDOW, "a").selected == "a" }
        assertEquals((1..12).toList(), selectedAt)
        // Between two ticks the selected task is not due again.
        assertNull(sch.due(61 * s, PollMode.WINDOW, "a").selected)
    }

    @Test
    fun otherActiveCardsAreDueEveryThirtySeconds() {
        val sch = PollScheduler()
        sch.due(0, PollMode.WINDOW, "a")
        val cardsAt = (1..12).filter { sch.due(it * 5 * s, PollMode.WINDOW, "a").activeCards }.map { it * 5 }
        assertEquals(listOf(30, 60), cardsAt)
    }

    @Test
    fun taskListAndStatusAreDueEverySixtySeconds() {
        val sch = PollScheduler()
        sch.due(0, PollMode.WINDOW, "a")
        val listAt = (1..24).filter { sch.due(it * 5 * s, PollMode.WINDOW, "a").taskList }.map { it * 5 }
        assertEquals(listOf(60, 120), listAt)
    }

    @Test
    fun clockJitterWithinToleranceStillCounts() {
        val sch = PollScheduler()
        sch.due(0, PollMode.WINDOW, null)
        assertTrue(sch.due(30 * s - 200, PollMode.WINDOW, null).activeCards)
        assertFalse(sch.due(59 * s, PollMode.WINDOW, null).taskList)
        assertTrue(sch.due(60 * s - 200, PollMode.WINDOW, null).taskList)
    }

    @Test
    fun newSelectionIsDueAtOnce() {
        val sch = PollScheduler()
        sch.due(0, PollMode.WINDOW, "a")
        assertEquals("b", sch.due(1 * s, PollMode.WINDOW, "b").selected)
        assertNull(sch.due(2 * s, PollMode.WINDOW, "b").selected)
        sch.pollSelectedNow()
        assertEquals("b", sch.due(3 * s, PollMode.WINDOW, "b").selected)
    }

    @Test
    fun backgroundPollNeverRequestsTheSelectedTaskOrTheFeed() {
        val sch = PollScheduler()
        val p = sch.due(0, PollMode.BACKGROUND, "a")
        assertNull(p.selected)
        assertTrue(p.taskList)
        assertTrue(p.activeCards)
        val at30 = sch.due(30 * s, PollMode.BACKGROUND, "a")
        assertTrue(at30.activeCards)
        assertFalse(at30.taskList)
        assertTrue(sch.due(60 * s, PollMode.BACKGROUND, "a").taskList)
    }

    @Test
    fun hiddenTickBetweenTaskListsRefreshesTheRosterOnly() {
        val sch = PollScheduler()
        val first = sch.due(0, PollMode.BACKGROUND, null)
        assertTrue(first.taskList)
        assertFalse(first.roster)
        val at30 = sch.due(30 * s, PollMode.BACKGROUND, null)
        assertTrue(at30.roster)
        assertFalse(at30.taskList)
        val at60 = sch.due(60 * s, PollMode.BACKGROUND, null)
        assertTrue(at60.taskList)
        assertFalse(at60.roster)
        // The visible window keeps its 60 s picker list and never requests the roster.
        val win = PollScheduler()
        win.due(0, PollMode.WINDOW, null)
        assertFalse(win.due(30 * s, PollMode.WINDOW, null).roster)
    }

    @Test
    fun switchBetweenModesKeepsTheBudget() {
        val sch = PollScheduler()
        sch.due(0, PollMode.BACKGROUND, null)
        // The window becomes visible 10 s later: no second task list or status request before 60 s.
        val p = sch.due(10 * s, PollMode.WINDOW, "a")
        assertFalse(p.taskList)
        assertFalse(p.activeCards)
        assertEquals("a", p.selected)
    }

    @Test
    fun busyExecutorGetsNoWorkAndKeepsItsTime() {
        val sch = PollScheduler()
        val p = sch.due(0, PollMode.WINDOW, "a", cardThreadFree = false, feedThreadFree = false)
        assertTrue(p.isEmpty)
        val next = sch.due(5 * s, PollMode.WINDOW, "a")
        assertTrue(next.taskList)
        assertTrue(next.activeCards)
        assertEquals("a", next.selected)
    }

    @Test
    fun resetMakesEverythingDue() {
        val sch = PollScheduler()
        sch.due(0, PollMode.WINDOW, "a")
        sch.reset()
        assertEquals(PollPlan(true, true, "a"), sch.due(1 * s, PollMode.WINDOW, "a"))
    }

    private val statuses = linkedMapOf(
        "p" to TaskStatuses.PLANNING,
        "r" to TaskStatuses.PLAN_REVIEW,
        "x" to TaskStatuses.RUNNING,
        "d" to TaskStatuses.DRAFT,
        "z" to TaskStatuses.PAUSED,
        "o" to TaskStatuses.DONE,
        "f" to TaskStatuses.FAILED,
        "c" to TaskStatuses.CANCELLED,
    )

    @Test
    fun onlyActiveTasksGetCardRequests() {
        assertEquals(listOf("p", "r", "x"), PollScheduler.activeCardIds(statuses, null, PollMode.WINDOW))
    }

    @Test
    fun windowSkipsTheSelectedTaskInTheActiveCards() {
        assertEquals(listOf("p", "r"), PollScheduler.activeCardIds(statuses, "x", PollMode.WINDOW))
        // An inactive selected task is polled by its own 5 s request, never by the active cards.
        assertEquals(listOf("p", "r", "x"), PollScheduler.activeCardIds(statuses, "z", PollMode.WINDOW))
    }

    @Test
    fun backgroundPollsEveryActiveTask() {
        assertEquals(listOf("p", "r", "x"), PollScheduler.activeCardIds(statuses, "x", PollMode.BACKGROUND))
    }
}

class CardViewsTest {
    private fun card(
        status: String = TaskStatuses.RUNNING,
        nodes: List<NodeInfo> = listOf(NodeInfo("n1", "Вузол", "running", 1)),
        questions: List<Question> = listOf(Question("q1", null, "worker", "Що робити?", "open")),
        spent: Double = 1.0,
    ) = TaskCard("t1", "Задача", status, spent, 3.0, nodes, questions)

    @Test
    fun firstRenderChangesEveryPart() {
        assertEquals(CardPart.entries.toSet(), CardViews.changed(null, CardViews.of(card(), emptySet(), emptySet())))
    }

    @Test
    fun sameDataChangesNothing() {
        val shown = CardViews.of(card(), emptySet(), emptySet())
        assertTrue(CardViews.changed(shown, CardViews.of(card(), emptySet(), emptySet())).isEmpty())
    }

    @Test
    fun spendChangesOnlyTheHeader() {
        val shown = CardViews.of(card(), emptySet(), emptySet())
        assertEquals(setOf(CardPart.HEADER), CardViews.changed(shown, CardViews.of(card(spent = 2.0), emptySet(), emptySet())))
    }

    @Test
    fun blockedNodeChangesOnlyTheNodes() {
        val shown = CardViews.of(card(), emptySet(), emptySet())
        val next = CardViews.of(card(nodes = listOf(NodeInfo("n1", "Вузол", NODE_BLOCKED, 1))), emptySet(), emptySet())
        assertEquals(setOf(CardPart.NODES), CardViews.changed(shown, next))
        assertEquals(3, next.nodes.single().decisions.size)
    }

    @Test
    fun newQuestionChangesOnlyTheQuestions() {
        val shown = CardViews.of(card(), emptySet(), emptySet())
        val two = card().openQuestions + Question("q2", null, "critic", "Ще?", "open")
        assertEquals(setOf(CardPart.QUESTIONS), CardViews.changed(shown, CardViews.of(card(questions = two), emptySet(), emptySet())))
    }

    @Test
    fun statusChangeChangesHeaderDecisionsAndNodesTitle() {
        val shown = CardViews.of(card(), emptySet(), emptySet())
        val next = CardViews.of(card(status = TaskStatuses.PLAN_REVIEW), emptySet(), emptySet())
        assertEquals(setOf(CardPart.HEADER, CardPart.DECISIONS, CardPart.NODES), CardViews.changed(shown, next))
    }

    @Test
    fun inFlightStateChangesOnlyItsPart() {
        val shown = CardViews.of(card(), emptySet(), emptySet())
        val deciding = CardViews.of(card(), setOf(CardViews.taskKey("t1")), emptySet())
        assertEquals(setOf(CardPart.DECISIONS), CardViews.changed(shown, deciding))
        assertFalse(deciding.decisions.single().enabled)
        // An in-flight key of another task changes nothing.
        assertTrue(CardViews.changed(shown, CardViews.of(card(), setOf(CardViews.taskKey("t2")), emptySet())).isEmpty())
        val answering = CardViews.of(card(), emptySet(), setOf("q1"))
        assertEquals(setOf(CardPart.QUESTIONS), CardViews.changed(shown, answering))
    }

    @Test
    fun noTaskIsTheEmptyModel() {
        assertEquals(CardViews.EMPTY, CardViews.of(null, emptySet(), emptySet()))
        assertTrue(CardViews.changed(CardViews.EMPTY, CardViews.of(null, setOf("task:t1"), emptySet())).isEmpty())
    }
}

class ViewChangesTest {
    @Test
    fun atBottomOnlyAtTheEnd() {
        assertTrue(ViewChanges.atBottom(value = 900, extent = 100, maximum = 1000))
        assertTrue(ViewChanges.atBottom(value = 897, extent = 100, maximum = 1000))
        assertFalse(ViewChanges.atBottom(value = 500, extent = 100, maximum = 1000))
        // An empty or short feed is at the bottom.
        assertTrue(ViewChanges.atBottom(value = 0, extent = 100, maximum = 100))
    }

    @Test
    fun pickerChangesOnlyWithOtherEntries() {
        val a = TaskSummary("a", "A", "running")
        val b = TaskSummary("b", "B", "paused")
        assertFalse(ViewChanges.pickerChanged(listOf(a, b), listOf(a.copy(), b.copy())))
        assertTrue(ViewChanges.pickerChanged(listOf(a, b), listOf(a, b.copy(status = "running"))))
        assertTrue(ViewChanges.pickerChanged(listOf(a, b), listOf(b, a)))
    }
}

class BalloonFeedTest {
    private fun card(id: String, status: String = TaskStatuses.RUNNING, questions: List<String> = emptyList()) =
        TaskCard(id, "T $id", status, 0.0, null, emptyList(), questions.map { Question(it, null, "w", "?", "open") })

    private fun s(id: String, status: String) = TaskSummary(id, "T $id", status)

    @Test
    fun baselineEndsWhenEveryActiveTaskOfTheFirstListWasChecked() {
        val f = BalloonFeed()
        f.taskList(0, listOf(s("a", "running"), s("b", "planning"), s("z", "paused")))
        assertTrue(f.card(0, card("a", questions = listOf("q1"))).isEmpty())
        assertTrue(f.isBaselineOpen)
        assertTrue(f.card(0, card("b")).isEmpty())
        // The paused task is not polled, so it does not hold the baseline open.
        assertFalse(f.isBaselineOpen)
        assertEquals(1, f.card(0, card("a", questions = listOf("q1", "q2"))).size)
    }

    @Test
    fun inactiveTaskOfTheFirstListAlertsOnlyARealChangeOnItsFirstCard() {
        val f = BalloonFeed()
        f.taskList(0, listOf(s("a", "running"), s("z", "paused")))
        f.card(0, card("a"))
        // Resumed later: its old open question is not new.
        assertTrue(f.card(0, card("z", TaskStatuses.RUNNING, listOf("old"))).isEmpty())
        val other = BalloonFeed()
        other.taskList(0, listOf(s("a", "running"), s("z", "running")))
        other.card(0, card("a"))
        other.card(0, card("z"))
        assertEquals(listOf("Колектив: задачу призупинено"), other.card(0, card("z", TaskStatuses.PAUSED)).map { it.title })
    }

    @Test
    fun oneEventGivesOneBalloonAcrossPollers() {
        val f = BalloonFeed()
        f.taskList(0, listOf(s("a", "running")))
        f.card(0, card("a"))
        // The background poll and then the window polling see the same new question: one balloon only.
        assertEquals(1, f.card(0, card("a", questions = listOf("q1"))).size)
        assertTrue(f.card(0, card("a", questions = listOf("q1"))).isEmpty())
    }

    @Test
    fun taskAddedDuringBaselineAlertsOnItsFirstCard() {
        val f = BalloonFeed()
        f.taskList(0, listOf(s("a", "running")))
        assertEquals(1, f.card(0, card("n", TaskStatuses.PLAN_REVIEW)).size)
        assertTrue(f.isBaselineOpen)
    }

    @Test
    fun newerConnectionResetsAndOlderIsIgnored() {
        val f = BalloonFeed()
        f.taskList(0, listOf(s("a", "running")))
        f.card(0, card("a"))
        assertFalse(f.isBaselineOpen)
        f.taskList(1, listOf(s("a", "running")))
        assertTrue(f.isBaselineOpen)
        assertTrue(f.card(0, card("a", questions = listOf("q1"))).isEmpty())
        assertTrue(f.card(1, card("a", questions = listOf("q1"))).isEmpty())
        assertFalse(f.isBaselineOpen)
    }

    @Test
    fun missingTaskEndsItsBaselineWait() {
        val f = BalloonFeed()
        f.taskList(0, listOf(s("a", "running"), s("b", "running")))
        f.card(0, card("a"))
        f.missing(0, "b")
        assertFalse(f.isBaselineOpen)
    }

    @Test
    fun listStatusOfATrackedTaskThatLeftTheActiveStatusesAlertsOnce() {
        val f = BalloonFeed()
        f.taskList(0, listOf(s("a", "running"), s("b", "running")))
        f.card(0, card("a", questions = listOf("q1")))
        f.card(0, card("b"))
        assertFalse(f.isBaselineOpen)
        // "a" became paused, "b" is still running: only "a" alerts.
        assertEquals(
            listOf("Колектив: задачу призупинено"),
            f.taskList(0, listOf(s("a", "paused"), s("b", "running"))).map { it.title },
        )
        // The same status in the next list or in a card gives no second balloon; the old question stays seen.
        assertTrue(f.taskList(0, listOf(s("a", "paused"), s("b", "running"))).isEmpty())
        assertTrue(f.card(0, card("a", TaskStatuses.PAUSED, listOf("q1"))).isEmpty())
        // A card that saw the change first: the list gives no second balloon.
        assertEquals(1, f.card(0, card("b", TaskStatuses.DONE)).size)
        assertTrue(f.taskList(0, listOf(s("a", "paused"), s("b", "done"))).isEmpty())
    }

    @Test
    fun listStatusOfAnUntrackedTaskGivesNoBalloon() {
        val f = BalloonFeed()
        f.taskList(0, listOf(s("a", "running"), s("z", "paused")))
        f.card(0, card("a"))
        assertTrue(f.taskList(0, listOf(s("a", "running"), s("z", "done"))).isEmpty())
    }

    @Test
    fun taskThatLeftTheActiveStatusesEndsItsBaselineWait() {
        val f = BalloonFeed()
        f.taskList(0, listOf(s("a", "running"), s("b", "running")))
        f.card(0, card("a"))
        f.taskList(0, listOf(s("a", "running"), s("b", "paused")))
        assertFalse(f.isBaselineOpen)
    }
}

class ConnectionBumpTest {
    @Test
    fun bumpMakesTheOldGenerationStaleAtOnce() {
        val g = ConnectionGeneration()
        val old = g.observe("http://a", "t1")
        val new = g.bump()
        assertEquals(old + 1, new)
        assertFalse(g.isCurrent(old))
        // The first read after the bump only records the new token: no second bump.
        assertEquals(new, g.observe("http://a", "t2"))
        assertEquals(new + 1, g.observe("http://a", "t3"))
    }
}
