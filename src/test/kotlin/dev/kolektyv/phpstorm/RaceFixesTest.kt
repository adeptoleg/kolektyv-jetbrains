package dev.kolektyv.phpstorm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Review 1 of v0.3: the races of the background threads. */
class RaceFixesTest {
    // ---- 1. A new token at the same URL clears the shown data before the first response of the new connection ----

    @Test
    fun bumpNotifiesTheNewGenerationAtOnce() {
        val g = ConnectionGeneration()
        g.observe("http://a", "old")
        val seen = mutableListOf<Long>()
        g.addListener { seen += it }
        val new = g.bump()
        // No read of the new settings happened yet: the listener already has the new generation.
        assertEquals(listOf(new), seen)
    }

    @Test
    fun observeNotifiesOnlyAChangedConnection() {
        val g = ConnectionGeneration()
        val seen = mutableListOf<Long>()
        g.addListener { seen += it }
        g.observe("http://a", "t1")
        g.observe("http://a", "t1")
        assertTrue(seen.isEmpty())
        val next = g.observe("http://a", "t2")
        assertEquals(listOf(next), seen)
    }

    @Test
    fun removedListenerGetsNothing() {
        val g = ConnectionGeneration()
        val seen = mutableListOf<Long>()
        val remove = g.addListener { seen += it }
        remove()
        g.bump()
        assertTrue(seen.isEmpty())
    }

    // ---- 2. A new polling mode starts only after the old one has exited ----

    @Test
    fun drainWaitsForTheRunningRequest() {
        val window = Executors.newSingleThreadExecutor()
        val idle = Executors.newSingleThreadExecutor()
        val waiter = Executors.newSingleThreadExecutor()
        try {
            val release = CountDownLatch(1)
            val running = CountDownLatch(1)
            window.submit(
                Runnable {
                    running.countDown()
                    release.await()
                },
            )
            assertTrue(running.await(5, TimeUnit.SECONDS))
            val drained = CountDownLatch(1)
            waiter.submit(
                Runnable {
                    ExecutorDrain.await(listOf(idle, window))
                    drained.countDown()
                },
            )
            // The window request is still in flight: the next mode must not start.
            assertFalse(drained.await(300, TimeUnit.MILLISECONDS))
            release.countDown()
            assertTrue(drained.await(5, TimeUnit.SECONDS))
        } finally {
            window.shutdownNow()
            idle.shutdownNow()
            waiter.shutdownNow()
        }
    }

    @Test
    fun drainOfAShutDownExecutorDoesNotBlock() {
        val e = Executors.newSingleThreadExecutor()
        e.shutdownNow()
        ExecutorDrain.await(listOf(e))
    }

    // ---- 3. The selected card has a request number; an older response is dropped ----

    @Test
    fun olderSelectedCardDoesNotUndoANewerBatchCard() {
        val order = CardOrder()
        val selected = order.start()
        val batch = order.start()
        // The batch card (node blocked) arrives first and is accepted.
        assertTrue(order.accept("a", batch))
        // The selected card of the same task was requested earlier: it is older and is dropped.
        assertFalse(order.accept("a", selected))
        // Another task is not affected by the order of task "a".
        assertTrue(order.accept("b", selected))
    }

    @Test
    fun newerSelectedCardIsAccepted() {
        val order = CardOrder()
        val batch = order.start()
        assertTrue(order.accept("a", batch))
        val selected = order.start()
        assertTrue(order.accept("a", selected))
        // The same request again (no newer one accepted meanwhile) is still accepted.
        assertTrue(order.accept("a", order.start()))
    }

    @Test
    fun laterRequestIsAcceptedWhenTheEarlierReplyArrivesFirst() {
        val order = CardOrder()
        val batch = order.start()
        val selected = order.start()
        // Reply order: the earlier batch request first, then the later selected request.
        assertTrue(order.accept("a", batch))
        assertTrue(order.accept("a", selected))
        // A third request still older than the accepted one is dropped.
        val newest = order.start()
        assertTrue(order.accept("a", newest))
        assertFalse(order.accept("a", selected))
    }

    @Test
    fun earlierRequestIsDroppedWhenTheLaterReplyArrivesFirst() {
        val order = CardOrder()
        val batch = order.start()
        val selected = order.start()
        // Reply order: the later selected request first, then the earlier batch request.
        assertTrue(order.accept("a", selected))
        assertFalse(order.accept("a", batch))
        // A request started after both is accepted.
        assertTrue(order.accept("a", order.start()))
    }

    // ---- 4. A failed task list or roster does not cancel the card requests ----

    private val failing503 = { throw CollectiveApiException(503, "unavailable", "Сервіс недоступний") }

    @Test
    fun failedTaskListStillLoadsTheCards() {
        var cards = 0
        val failure = BackgroundSteps.run(PollPlan(true, true, null), failing503, {}, { cards++ })
        assertEquals(1, cards)
        assertEquals(503, (failure as CollectiveApiException).status)
    }

    @Test
    fun failedRosterStillLoadsTheCards() {
        var cards = 0
        BackgroundSteps.run(PollPlan(false, true, null, roster = true), {}, failing503, { cards++ })
        assertEquals(1, cards)
    }

    @Test
    fun stoppedPollLoadsNoCards() {
        var cards = 0
        try {
            BackgroundSteps.run(PollPlan(true, true, null), { throw PollStopped() }, {}, { cards++ })
            fail("PollStopped must stop the tick")
        } catch (_: PollStopped) {
        }
        assertEquals(0, cards)
    }

    @Test
    fun stepsThatAreNotDueDoNotRun() {
        var list = 0
        var cards = 0
        assertNull(BackgroundSteps.run(PollPlan(false, true, null), { list++ }, {}, { cards++ }))
        assertEquals(0, list)
        assertEquals(1, cards)
    }

    // ---- 5. The roster reads every page ----

    @Test
    fun parsesThePageMeta() {
        val p = CollectiveJson.parseTaskPage(
            """{"data":[{"id":"a","title":"A","status":"running"}],"links":{},"meta":{"current_page":1,"last_page":2}}""",
        )
        assertEquals(1, p.page)
        assertEquals(2, p.lastPage)
        assertTrue(p.hasMore)
        assertFalse(CollectiveJson.parseTaskPage("""{"data":[]}""").hasMore)
    }

    @Test
    fun readsEveryPage() {
        val a = TaskSummary("a", "A", TaskStatuses.RUNNING)
        val b = TaskSummary("b", "B", TaskStatuses.RUNNING)
        val requested = mutableListOf<Int>()
        val all = TaskPages.all { page ->
            requested += page
            if (page == 1) TaskPage(listOf(a), 1, 2) else TaskPage(listOf(b), 2, 2)
        }
        assertEquals(listOf(a, b), all)
        assertEquals(listOf(1, 2), requested)
    }

    @Test
    fun readsARosterOfMoreThanFiftyPages() {
        var checks = 0
        val requested = mutableListOf<Int>()
        val all = TaskPages.all({ checks++ }) { page ->
            requested += page
            TaskPage(listOf(TaskSummary("t$page", "T $page", TaskStatuses.RUNNING)), page, 60)
        }
        assertEquals((1..60).toList(), requested)
        assertEquals("t60", all.last().id)
        // The stop check runs before each request.
        assertEquals(60, checks)
    }

    @Test
    fun pagingStopsWhenThePageDoesNotAdvance() {
        var requests = 0
        // A broken server answers page 1 to every request: the read stops after the second request.
        TaskPages.all { _ ->
            requests++
            TaskPage(emptyList(), 1, Int.MAX_VALUE)
        }
        assertEquals(2, requests)
    }

    @Test
    fun stopCheckStopsTheRead() {
        var requests = 0
        try {
            TaskPages.all({ if (requests == 3) throw PollStopped() }) { page ->
                requests++
                TaskPage(emptyList(), page, 100)
            }
            fail("PollStopped must stop the read")
        } catch (_: PollStopped) {
        }
        assertEquals(3, requests)
    }

    @Test
    fun trackedCompletionOnTheSecondDonePageAlerts() {
        val f = BalloonFeed()
        val tracked = TaskSummary("x", "X", TaskStatuses.RUNNING)
        f.taskList(0, listOf(tracked))
        f.card(0, TaskCard("x", "X", TaskStatuses.RUNNING, 0.0, null, emptyList(), emptyList()))
        assertFalse(f.isBaselineOpen)
        val page1 = (1..5).map { TaskSummary("d$it", "D $it", TaskStatuses.DONE) }
        val page2 = listOf(TaskSummary("d6", "D 6", TaskStatuses.DONE), tracked.copy(status = TaskStatuses.DONE))
        // The same read as CollectivePoller.loadTaskList: every page of the done tasks.
        val done = TaskPages.all { page -> if (page == 1) TaskPage(page1, 1, 2) else TaskPage(page2, 2, 2) }
        // The picker keeps five done tasks; the balloons get the tracked task from page 2.
        assertEquals(page1, TaskPicker.entries(emptyList(), done))
        val alerts = f.taskList(0, TaskPicker.all(emptyList(), done))
        assertEquals(listOf("x"), alerts.map { it.taskId })
    }

    // ---- 6. Finished tasks come from the whole list, not from the trimmed picker ----

    @Test
    fun sixFinishedTasksGiveSixBalloons() {
        val ids = (1..6).map { "t$it" }
        val f = BalloonFeed()
        f.taskList(0, ids.map { TaskSummary(it, "T $it", TaskStatuses.RUNNING) })
        ids.forEach { f.card(0, TaskCard(it, "T $it", TaskStatuses.RUNNING, 0.0, null, emptyList(), emptyList())) }
        assertFalse(f.isBaselineOpen)
        val done = ids.map { TaskSummary(it, "T $it", TaskStatuses.DONE) }
        // The picker shows five done tasks only; the balloons get all of them.
        assertEquals(TaskPicker.RECENT_DONE, TaskPicker.entries(emptyList(), done).size)
        val all = TaskPicker.all(emptyList(), done)
        assertEquals(6, all.size)
        assertEquals(ids, f.taskList(0, all).map { it.taskId })
    }

    @Test
    fun fullListKeepsActiveFirstWithoutDuplicates() {
        val a = TaskSummary("a", "A", TaskStatuses.RUNNING)
        val d = TaskSummary("d", "D", TaskStatuses.DONE)
        assertEquals(listOf(a, d), TaskPicker.all(listOf(a), listOf(a.copy(status = TaskStatuses.DONE), d)))
    }

    // ---- 7. The baseline does not take in a question opened after the start ----

    private val start = Instant.parse("2026-12-06T10:00:00Z")

    private fun q(id: String, at: String?) = Question(id, null, "worker", "Питання $id", "open", at)

    @Test
    fun questionOpenedAfterTheStartAlertsOnTheFirstCard() {
        val f = BalloonFeed { start }
        f.taskList(0, listOf(TaskSummary("a", "A", TaskStatuses.RUNNING)))
        val card = TaskCard(
            "a", "A", TaskStatuses.RUNNING, 0.0, null, emptyList(),
            listOf(q("old", "2026-12-06T09:59:00Z"), q("new", "2026-12-06T10:00:05.000000Z"), q("unknown", null)),
        )
        val alerts = f.card(0, card)
        assertEquals(listOf("new"), alerts.map { (it as Alert.NewQuestion).question.id })
        // The same card again: no second balloon.
        assertTrue(f.card(0, card).isEmpty())
    }

    @Test
    fun questionOfAResumedTaskOpenedAfterTheStartAlerts() {
        val f = BalloonFeed { start }
        f.taskList(0, listOf(TaskSummary("a", "A", TaskStatuses.RUNNING), TaskSummary("z", "Z", TaskStatuses.PAUSED)))
        f.card(0, TaskCard("a", "A", TaskStatuses.RUNNING, 0.0, null, emptyList(), emptyList()))
        val resumed = TaskCard(
            "z", "Z", TaskStatuses.RUNNING, 0.0, null, emptyList(),
            listOf(q("old", "2026-12-06T09:00:00Z"), q("new", "2026-12-06T10:01:00+00:00")),
        )
        assertEquals(listOf("new"), f.card(0, resumed).map { (it as Alert.NewQuestion).question.id })
    }

    @Test
    fun questionCreatedWhileTheFirstListOfANewTokenIsInFlightAlerts() {
        var now = start
        val f = BalloonFeed { now }
        f.taskList(0, listOf(TaskSummary("a", "A", TaskStatuses.RUNNING)))
        f.card(0, TaskCard("a", "A", TaskStatuses.RUNNING, 0.0, null, emptyList(), emptyList()))
        // A new token: the polling of generation 1 starts at 10:01, before its first request.
        now = Instant.parse("2026-12-06T10:01:00Z")
        f.start(1)
        // The first task list arrives seconds later; a question was created meanwhile.
        now = Instant.parse("2026-12-06T10:01:10Z")
        f.taskList(1, listOf(TaskSummary("a", "A", TaskStatuses.RUNNING)))
        val card = TaskCard(
            "a", "A", TaskStatuses.RUNNING, 0.0, null, emptyList(),
            listOf(q("old", "2026-12-06T10:00:30Z"), q("inflight", "2026-12-06T10:01:05Z")),
        )
        assertEquals(listOf("inflight"), f.card(1, card).map { (it as Alert.NewQuestion).question.id })
    }

    @Test
    fun startOfAnOlderGenerationChangesNothing() {
        var now = start
        val f = BalloonFeed { now }
        f.start(2)
        now = Instant.parse("2026-12-06T10:05:00Z")
        f.start(1)
        f.start(2)
        f.taskList(2, listOf(TaskSummary("a", "A", TaskStatuses.RUNNING)))
        val card = TaskCard("a", "A", TaskStatuses.RUNNING, 0.0, null, emptyList(), listOf(q("n", "2026-12-06T10:01:00Z")))
        // The cutoff stays at the first start of generation 2.
        assertEquals(listOf("n"), f.card(2, card).map { (it as Alert.NewQuestion).question.id })
    }

    @Test
    fun parsesApiTimes() {
        assertEquals(Instant.parse("2026-12-06T10:00:05Z"), BalloonTracker.parseTime("2026-12-06T10:00:05.000000Z"))
        assertEquals(Instant.parse("2026-12-06T08:00:00Z"), BalloonTracker.parseTime("2026-12-06T10:00:00+02:00"))
        assertNull(BalloonTracker.parseTime("not a time"))
        assertNull(BalloonTracker.parseTime(null))
    }

    @Test
    fun parsesTheQuestionTime() {
        val json = """{"data":{"id":"t1","title":"T","status":"running","nodes":[],"open_questions":[{"id":"q1",
            "node_id":null,"asked_by":"worker","body":"?","status":"open","created_at":"2026-12-06T10:00:05Z"}]}}"""
        assertEquals("2026-12-06T10:00:05Z", CollectiveJson.parseTaskCard(json).openQuestions.single().createdAt)
    }

    // ---- Review round 2, 2.1. The first card uses the server-side task start as the cutoff ----

    @Test
    fun questionOpenedAfterTheTaskStartBeforeThePollingAlertsOnTheFirstCard() {
        // The IDE starts polling at 10:00; the task started on the server at 09:50.
        val f = BalloonFeed { start }
        f.taskList(0, listOf(TaskSummary("a", "A", TaskStatuses.RUNNING), TaskSummary("b", "B", TaskStatuses.RUNNING)))
        val card = TaskCard(
            "a", "A", TaskStatuses.RUNNING, 0.0, null, emptyList(),
            listOf(q("before-task", "2026-12-06T09:40:00Z"), q("between", "2026-12-06T09:55:00Z")),
            createdAt = "2026-12-06T09:50:00Z",
        )
        assertEquals(listOf("between"), f.card(0, card).map { (it as Alert.NewQuestion).question.id })
        assertTrue(f.card(0, card).isEmpty())
        // A card without a task start keeps the polling start as the cutoff.
        val other = TaskCard("b", "B", TaskStatuses.RUNNING, 0.0, null, emptyList(), listOf(q("old", "2026-12-06T09:55:00Z")))
        assertTrue(f.card(0, other).isEmpty())
    }

    @Test
    fun parsesTheTaskStart() {
        val json = """{"data":{"id":"t1","title":"T","status":"running","nodes":[],"open_questions":[],
            "created_at":"2026-12-06T09:50:00Z"}}"""
        assertEquals("2026-12-06T09:50:00Z", CollectiveJson.parseTaskCard(json).createdAt)
    }

    // ---- Review round 2, 2.2. A failed later page still gives the done tasks of the pages before ----

    @Test
    fun trackedCompletionOnPageOneAlertsWhenPageTwoFails() {
        val f = BalloonFeed()
        f.taskList(0, listOf(TaskSummary("x", "X", TaskStatuses.RUNNING), TaskSummary("y", "Y", TaskStatuses.RUNNING)))
        f.card(0, TaskCard("x", "X", TaskStatuses.PAUSED, 0.0, null, emptyList(), emptyList()))
        f.card(0, TaskCard("y", "Y", TaskStatuses.RUNNING, 0.0, null, emptyList(), emptyList()))
        assertFalse(f.isBaselineOpen)
        val page1 = listOf(TaskSummary("x", "X", TaskStatuses.DONE), TaskSummary("u", "U", TaskStatuses.DONE))
        var alerts: List<Alert> = emptyList()
        try {
            PagedRead.all({}, { page ->
                if (page == 1) TaskPage(page1, 1, 2) else throw IllegalStateException("HTTP 503")
            }) { partial -> alerts = f.listEntries(0, partial) }
            fail("the failure of page 2 must go on")
        } catch (e: IllegalStateException) {
            assertEquals("HTTP 503", e.message)
        }
        // The tracked task "x" alerts; the unknown task "u" does not.
        assertEquals(listOf("x"), alerts.map { it.taskId })
        // The next full task list gives no second balloon.
        assertTrue(f.taskList(0, page1).isEmpty())
    }

    @Test
    fun partialPagesOfAnOlderConnectionGiveNoBalloon() {
        val f = BalloonFeed()
        f.taskList(1, listOf(TaskSummary("x", "X", TaskStatuses.RUNNING)))
        f.card(1, TaskCard("x", "X", TaskStatuses.PAUSED, 0.0, null, emptyList(), emptyList()))
        assertTrue(f.listEntries(0, listOf(TaskSummary("x", "X", TaskStatuses.DONE))).isEmpty())
        assertEquals(listOf("x"), f.listEntries(1, listOf(TaskSummary("x", "X", TaskStatuses.DONE))).map { it.taskId })
    }

    @Test
    fun pollStoppedOrAFailedFirstPageGivesNoPartialEntries() {
        var partialCalls = 0
        try {
            PagedRead.all({}, { throw IllegalStateException("HTTP 503") }) { partialCalls++ }
            fail("the failure must go on")
        } catch (_: IllegalStateException) {
        }
        try {
            PagedRead.all({}, { page ->
                if (page == 1) TaskPage(listOf(TaskSummary("d", "D", TaskStatuses.DONE)), 1, 2) else throw PollStopped()
            }) { partialCalls++ }
            fail("PollStopped must go on")
        } catch (_: PollStopped) {
        }
        assertEquals(0, partialCalls)
        // A read without a failure returns every page and gives no partial entries.
        val all = PagedRead.all({}, { page -> TaskPage(listOf(TaskSummary("d$page", "D", TaskStatuses.DONE)), page, 2) }) {
            partialCalls++
        }
        assertEquals(listOf("d1", "d2"), all.map { it.id })
        assertEquals(0, partialCalls)
    }

    // ---- 8 (P2). A reopened window shows the newest card data of the task list ----

    @Test
    fun snapshotTakesTheTitleAndStatusOfAnAcceptedCard() {
        val a = TaskSummary("a", "Old A", TaskStatuses.RUNNING)
        val b = TaskSummary("b", "B", TaskStatuses.PLANNING)
        val s = TaskListSnapshot(3, "http://a", listOf(a, b))
        val card = TaskCard("a", "New A", TaskStatuses.PAUSED, 0.0, null, emptyList(), emptyList())
        val next = s.withCard(3, card)
        assertEquals(listOf(TaskSummary("a", "New A", TaskStatuses.PAUSED), b), next.entries)
        // The same data, an unknown task or another connection: the snapshot stays the same object.
        assertSame(next, next.withCard(3, card))
        assertSame(s, s.withCard(3, card.copy(id = "x")))
        assertSame(s, s.withCard(2, card))
    }
}
