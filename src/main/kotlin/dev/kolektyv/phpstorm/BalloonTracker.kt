package dev.kolektyv.phpstorm

import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

/** A reason to show a balloon. [title] and [text] are plain user-facing text (Ukrainian). */
sealed class Alert(val taskId: String) {
    abstract val title: String
    abstract val text: String
    /** The title of the task (the name of its tab). */
    abstract val taskTitle: String

    class NewQuestion(val task: TaskCard, val question: Question) : Alert(task.id) {
        override val taskTitle get() = task.title
        override val title get() = I18n.message("alert.question")
        override val text get() = task.title + ": " + question.body
    }

    class StatusChanged(val task: TaskCard) : Alert(task.id) {
        override val taskTitle get() = task.title
        override val title get() = when (task.status) {
            TaskStatuses.PLAN_REVIEW -> I18n.message("alert.plan_review")
            TaskStatuses.DONE -> I18n.message("alert.done")
            TaskStatuses.PAUSED -> I18n.message("alert.paused")
            else -> I18n.message("alert.status", task.status)
        }
        override val text get() = task.title
    }

    class NodeBlocked(val task: TaskCard, val node: NodeInfo) : Alert(task.id) {
        override val taskTitle get() = task.title
        override val title get() = I18n.message("alert.blocked")
        override val text get() = task.title + ": " + node.title
    }
}

/**
 * Decides the balloons from successive task cards.
 *
 * Baseline: during the first poll cycle after the plugin starts (until [baselineDone]) the first card of a task
 * only records the state and gives no balloon. A task first seen after the baseline poll is new and alerts.
 * After that: a new open question, a status change to `plan_review` / `done` / `paused`, and a node that
 * becomes `blocked` since the previous card each give one balloon. A node that stays `blocked` gives no new
 * balloon; a node that leaves `blocked` and becomes `blocked` again gives a new one.
 * The baseline never takes in a question created after the cutoff: the earlier of the server-side task start (the
 * card `created_at`) and [baselineSince] (the start of the polling). That question was opened after the start, so it
 * gives a balloon also on the first card. A question without a time is old.
 * Not thread-safe: use it from one thread (the poll executor).
 */
class BalloonTracker(private val baselineSince: Instant? = null) {
    private data class Snapshot(val status: String, val blockedNodes: Set<String>, val seenQuestions: Set<String>)

    private val snapshots = mutableMapOf<String, Snapshot>()

    /** The ids of the questions of [card] that existed at [cutoff]; all of them when the time is unknown. */
    private fun oldQuestions(card: TaskCard): Set<String> {
        val since = cutoff(card)
        return card.openQuestions.filter { !openedAfter(it, since) }.map { it.id }.toSet()
    }

    /**
     * The baseline cutoff of [card]: the earlier of the server-side task start (`created_at` of the card) and
     * [baselineSince]. A question opened after the task start, also before the polling started, is not old.
     */
    private fun cutoff(card: TaskCard): Instant? {
        val taskStart = parseTime(card.createdAt)
        val since = baselineSince
        return when {
            taskStart == null -> since
            since == null -> taskStart
            else -> minOf(taskStart, since)
        }
    }

    private fun openedAfter(q: Question, since: Instant?): Boolean {
        if (since == null) return false
        val at = parseTime(q.createdAt) ?: return false
        return at.isAfter(since)
    }

    /** True until [baselineDone]: during the baseline poll a task without a snapshot gives no balloon. */
    private var baseline = true

    /**
     * Ends the baseline poll. Call after the first complete poll cycle. After that, a task without a snapshot
     * (it appeared later) is new: its open questions, blocked nodes and a balloon status each give a balloon.
     */
    fun baselineDone() {
        baseline = false
    }

    fun update(card: TaskCard): List<Alert> {
        val blocked = card.nodes.filter { it.status == NODE_BLOCKED }.map { it.id }.toSet()
        val questions = card.openQuestions.map { it.id }.toSet()
        val prev = snapshots[card.id] ?: if (baseline) {
            snapshots[card.id] = Snapshot(card.status, blocked, questions)
            val old = oldQuestions(card)
            return card.openQuestions.filter { it.id !in old }.map { Alert.NewQuestion(card, it) }
        } else {
            Snapshot("", emptySet(), emptySet())
        }
        val alerts = mutableListOf<Alert>()
        if (card.status != prev.status && card.status in BALLOON_STATUSES) alerts += Alert.StatusChanged(card)
        card.nodes.filter { it.id in blocked && it.id !in prev.blockedNodes }.forEach { alerts += Alert.NodeBlocked(card, it) }
        card.openQuestions.filter { it.id !in prev.seenQuestions }.forEach { alerts += Alert.NewQuestion(card, it) }
        snapshots[card.id] = Snapshot(card.status, blocked, prev.seenQuestions + questions)
        return alerts
    }

    /**
     * Task ids to poll for balloons: the active tasks of the picker plus the tasks seen earlier with a
     * non-terminal status (a task that left the active list must be polled once more to see `done`).
     */
    fun idsToPoll(activeIds: List<String>): List<String> =
        (activeIds + snapshots.filterValues { it.status !in TaskStatuses.TERMINAL }.keys).distinct()

    /** Stops tracking a task (for example, the server returned 404 for it). */
    fun forget(taskId: String) {
        snapshots.remove(taskId)
    }

    /** True when the tracker has a snapshot of the task. */
    fun knows(taskId: String): Boolean = taskId in snapshots

    /**
     * A task list entry of a tracked task that is not in an active status any more (its card is not polled now).
     * A new status updates the snapshot and keeps its blocked nodes and seen questions; a balloon status gives one
     * balloon. A later card or list entry with the same status gives no second balloon. An unknown task or an entry
     * in an active status changes nothing: the card polling covers those.
     */
    fun listStatus(entry: TaskSummary): List<Alert> {
        val prev = snapshots[entry.id] ?: return emptyList()
        if (entry.status in TaskStatuses.ACTIVE || entry.status == prev.status) return emptyList()
        snapshots[entry.id] = prev.copy(status = entry.status)
        if (entry.status !in BALLOON_STATUSES) return emptyList()
        return listOf(Alert.StatusChanged(TaskCard(entry.id, entry.title, entry.status, 0.0, null, emptyList(), emptyList())))
    }

    /**
     * Records the state of [card] without a balloon (a known state that was not seen as a card yet). A question
     * created after [baselineSince] is not recorded: the next [update] gives its balloon.
     */
    fun record(card: TaskCard) {
        snapshots[card.id] = Snapshot(
            card.status,
            card.nodes.filter { it.status == NODE_BLOCKED }.map { it.id }.toSet(),
            oldQuestions(card),
        )
    }

    companion object {
        val BALLOON_STATUSES = setOf(TaskStatuses.PLAN_REVIEW, TaskStatuses.DONE, TaskStatuses.PAUSED)

        /** Parses an ISO-8601 time of the API (`...Z` or with an offset); null when absent or invalid. */
        fun parseTime(s: String?): Instant? {
            if (s.isNullOrBlank()) return null
            return try {
                Instant.parse(s)
            } catch (_: DateTimeParseException) {
                try {
                    OffsetDateTime.parse(s).toInstant()
                } catch (_: DateTimeParseException) {
                    null
                }
            }
        }
    }
}

/**
 * Balloon state of one project for the current connection generation. The window polling and the background poll
 * feed the same instance, so one event gives one balloon also across a switch between them. Thread-safe.
 *
 * Baseline: the first cards of the tasks of the first task list only record the state ([BalloonTracker]). The
 * baseline ends when every task of the first list in an active status was checked once (card or 404) or left the
 * active statuses. A task in another status (`draft`, `paused`, done) is not polled: its first card later (resumed or
 * selected) records the status of the first list, so only a real status change, question or block alerts.
 * A task added after the first list alerts on its first card, also while the baseline is still open.
 * A newer connection generation resets the state; a card of an older generation is ignored.
 * [clock] gives the start of the polling of a connection: a question created after it is never part of the baseline.
 */
class BalloonFeed(private val clock: () -> Instant = Instant::now) {
    private var conn: Long? = null
    private var tracker = BalloonTracker(clock())
    private var baselineOpen = true
    /** All task ids of the first task list; null until it arrives. */
    private var initial: Set<String>? = null
    /** Active tasks of the first task list that were not checked yet. */
    private val pending = mutableSetOf<String>()
    /** Tasks checked before the first task list arrived. */
    private val checkedEarly = mutableSetOf<String>()
    /** Tasks of the first task list that were not carded yet, with their status in that list. */
    private val listStatus = mutableMapOf<String, String>()
    /** Tasks added after the first task list whose first card was already alerted during the baseline. */
    private val lateSeen = mutableSetOf<String>()

    val isBaselineOpen: Boolean
        @Synchronized get() = baselineOpen

    /**
     * The polling of connection [gen] starts: call before its first request. A newer generation resets the state
     * here, so its baseline cutoff is the start of the polling and not the arrival of the first task list.
     * A question created while the first task list is in flight then gives a balloon on its first card.
     */
    @Synchronized
    fun start(gen: Long) {
        sync(gen)
    }

    /**
     * A new task list of connection [gen]; returns the balloons of the status changes of tracked tasks that left the
     * active statuses (their cards are not polled any more, see [BalloonTracker.listStatus]).
     */
    @Synchronized
    fun taskList(gen: Long, entries: List<TaskSummary>): List<Alert> {
        if (!sync(gen)) return emptyList()
        val alerts = entries.flatMap { tracker.listStatus(it) }
        if (baselineOpen) baselineList(entries)
        return alerts
    }

    /**
     * Entries of connection [gen] from the pages of a task list that failed on a later page. Returns the balloons of
     * the status changes of tracked tasks only ([BalloonTracker.listStatus]); the baseline does not change.
     */
    @Synchronized
    fun listEntries(gen: Long, entries: List<TaskSummary>): List<Alert> {
        if (!sync(gen)) return emptyList()
        return entries.flatMap { tracker.listStatus(it) }
    }

    private fun baselineList(entries: List<TaskSummary>) {
        val active = entries.filter { it.status in TaskStatuses.ACTIVE }.map { it.id }.toSet()
        if (initial == null) {
            initial = entries.map { it.id }.toSet()
            pending += active - checkedEarly
            entries.filter { it.status !in TaskStatuses.ACTIVE && !tracker.knows(it.id) }
                .forEach { listStatus[it.id] = it.status }
        } else {
            // A task that left the active statuses is not polled any more: it no longer holds the baseline open.
            pending.retainAll(active)
        }
        checkBaseline()
    }

    /** A card of connection [gen]; returns the balloons it gives. */
    @Synchronized
    fun card(gen: Long, card: TaskCard): List<Alert> {
        if (!sync(gen)) return emptyList()
        val id = card.id
        listStatus.remove(id)?.let { status -> if (!tracker.knows(id)) tracker.record(card.copy(status = status)) }
        val first = initial
        val tracked = tracker.update(card)
        val alerts = if (baselineOpen && first != null && id !in first && lateSeen.add(id)) {
            BalloonTracker().apply { baselineDone() }.update(card)
        } else {
            tracked
        }
        if (baselineOpen) {
            if (first == null) checkedEarly += id
            pending -= id
            checkBaseline()
        }
        return alerts
    }

    /** The server has no task [id] any more (HTTP 404). */
    @Synchronized
    fun missing(gen: Long, id: String) {
        if (!sync(gen)) return
        tracker.forget(id)
        lateSeen -= id
        listStatus -= id
        if (baselineOpen) {
            if (initial == null) checkedEarly += id
            pending -= id
            checkBaseline()
        }
    }

    private fun checkBaseline() {
        if (baselineOpen && initial != null && pending.isEmpty()) {
            tracker.baselineDone()
            baselineOpen = false
            checkedEarly.clear()
            lateSeen.clear()
        }
    }

    /** True when [gen] is the current generation; a newer one resets the state. */
    private fun sync(gen: Long): Boolean {
        val current = conn
        if (current != null && gen < current) return false
        if (current == null || gen > current) {
            conn = gen
            // The first connection keeps the tracker of the construction (the start of the polling); a newer
            // connection starts its polling now.
            if (current != null) tracker = BalloonTracker(clock())
            baselineOpen = true
            initial = null
            pending.clear()
            checkedEarly.clear()
            listStatus.clear()
            lateSeen.clear()
        }
        return true
    }
}
