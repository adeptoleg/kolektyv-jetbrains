package dev.kolektyv.phpstorm

/** Polling budget of the plugin. All values are milliseconds. */
object PollIntervals {
    /** Period of the window polling clock: each tick asks [PollScheduler] which requests are due. */
    const val TICK_MS = 5_000L
    /** Card (`GET /api/v1/tasks/{id}`) and feed (`GET /api/v1/events`) of the selected task. */
    const val SELECTED_MS = 5_000L
    /** Card of each other task in an active status ([TaskStatuses.ACTIVE]). */
    const val ACTIVE_CARDS_MS = 30_000L
    /** Picker list `GET /api/v1/tasks` (the recent done tasks). */
    const val TASK_LIST_MS = 60_000L
    /** `GET /api/v1/status` (the active tasks of the picker): at most once per this interval. */
    const val STATUS_MS = 60_000L
    /** Period of the background poll while the tool window is closed or hidden. */
    const val BACKGROUND_MS = 30_000L
    /** A request is due this much before its interval ends: the clock ticks are not exact. */
    const val DUE_TOLERANCE_MS = 500L
}

/** Who polls: the visible tool window, or the background poll while the tool window is closed or hidden. */
enum class PollMode { WINDOW, BACKGROUND }

/**
 * Requests due at one tick.
 * [taskList]: the picker list (`GET /api/v1/status` for the active tasks and `GET /api/v1/tasks?status=done`).
 * [activeCards]: the cards of the tasks of [PollScheduler.activeCardIds].
 * [selected]: the task whose card and feed are due (window polling only).
 * [roster]: the roster `GET /api/v1/tasks` (no `GET /api/v1/status`) that adds new tasks to the task statuses before
 * the active cards load (background poll only, at each tick where [taskList] is not due).
 */
data class PollPlan(val taskList: Boolean, val activeCards: Boolean, val selected: String?, val roster: Boolean = false) {
    val isEmpty: Boolean get() = !taskList && !activeCards && selected == null && !roster
}

/**
 * Pure scheduling decision of the polling budget (no IDE and no network calls). Each request kind has its own
 * time of the last request; [due] returns the kinds whose interval elapsed and records [now] for them.
 * One instance per project is shared by the window polling and the background poll, so a switch between them
 * does not repeat a request before its interval. Not thread-safe: the caller synchronizes.
 */
class PollScheduler {
    private var listAt: Long? = null
    private var cardsAt: Long? = null
    private var selectedAt: Long? = null
    private var selectedId: String? = null

    /**
     * Requests due at [now] for [mode] and the [selected] task. A part whose executor is busy ([cardThreadFree],
     * [feedThreadFree]) is not due and keeps its time, so it runs at the next tick when the executor is free.
     */
    fun due(
        now: Long,
        mode: PollMode,
        selected: String?,
        cardThreadFree: Boolean = true,
        feedThreadFree: Boolean = true,
    ): PollPlan {
        var list = false
        var cards = false
        var sel: String? = null
        if (cardThreadFree) {
            if (elapsed(listAt, now, maxOf(PollIntervals.TASK_LIST_MS, PollIntervals.STATUS_MS))) {
                list = true
                listAt = now
            }
            val cardsInterval = if (mode == PollMode.WINDOW) PollIntervals.ACTIVE_CARDS_MS else PollIntervals.BACKGROUND_MS
            if (elapsed(cardsAt, now, cardsInterval)) {
                cards = true
                cardsAt = now
            }
        }
        if (mode == PollMode.WINDOW && selected != null && feedThreadFree) {
            if (selected != selectedId || elapsed(selectedAt, now, PollIntervals.SELECTED_MS)) {
                sel = selected
                selectedAt = now
                selectedId = selected
            }
        }
        // A hidden tick refreshes the task statuses each BACKGROUND_MS: a task started after the last task list
        // gets its card at this tick. The roster does not request `GET /api/v1/status` (its limit is STATUS_MS).
        val roster = mode == PollMode.BACKGROUND && cards && !list
        return PollPlan(list, cards, sel, roster)
    }

    /** Makes the selected task due at the next tick (the button «Оновити», an action, the window became visible). */
    fun pollSelectedNow() {
        selectedAt = null
    }

    /** A new connection: every request is due at the next tick. */
    fun reset() {
        listAt = null
        cardsAt = null
        selectedAt = null
        selectedId = null
    }

    private fun elapsed(at: Long?, now: Long, interval: Long): Boolean =
        at == null || now - at >= interval - PollIntervals.DUE_TOLERANCE_MS || now < at

    companion object {
        /**
         * Tasks whose card the active-cards request loads: the tasks in an active status of [statuses] (task id to
         * status). A task in `draft`, `paused`, `done`, `failed` or `cancelled` is never in the list: its data comes
         * from the picker list. The window polling skips the [selected] task: it has its own 5 s request.
         */
        fun activeCardIds(statuses: Map<String, String>, selected: String?, mode: PollMode): List<String> =
            statuses.filter { (id, status) ->
                status in TaskStatuses.ACTIVE && !(mode == PollMode.WINDOW && id == selected)
            }.keys.toList()
    }
}

/** Shown model of the task header. */
data class HeaderView(val title: String, val status: String, val spend: String)

/** Shown model of one decision button. [key] is the in-flight key ("task:<id>" / "node:<id>"); [why] — why it is off. */
data class DecisionView(val key: String, val decision: String, val enabled: Boolean, val why: String? = null)

/** Shown model of one node row. */
data class NodeView(val id: String, val text: String, val decisions: List<DecisionView>, val tone: Tone? = null)

/** Shown model of one open question with its answer button. */
data class QuestionView(val id: String, val askedBy: String, val body: String, val sendEnabled: Boolean)

/**
 * Shown model of the task card: one field per UI part. A null [header] means "no task selected".
 * The panel compares the new model with the shown model and rebuilds only the changed parts ([CardViews.changed]).
 */
data class CardView(
    val header: HeaderView?,
    val decisions: List<DecisionView>,
    val nodesTitle: String?,
    val nodes: List<NodeView>,
    val questions: List<QuestionView>,
    /** The plan waits for the decision: the way to read it stands beside the buttons. */
    val planWaits: Boolean = false,
)

/** UI parts of the task card that the panel rebuilds separately. */
enum class CardPart { HEADER, DECISIONS, NODES, QUESTIONS }

/** Pure change detection of the task card view (no IDE calls). */
object CardViews {
    val EMPTY = CardView(null, emptyList(), null, emptyList(), emptyList())

    fun taskKey(id: String) = "task:$id"
    fun nodeKey(id: String) = "node:$id"

    /** The model of [card] with the in-flight decisions and answers; [EMPTY] when [card] is null. */
    fun of(card: TaskCard?, decisionsInFlight: Set<String>, answersInFlight: Set<String>): CardView {
        if (card == null) return EMPTY
        val taskKey = taskKey(card.id)
        return CardView(
            header = HeaderView(card.title, card.status, Decisions.spend(card)),
            decisions = Decisions.forTask(card.status).map { d ->
                val why = Decisions.refusal(d, card)
                DecisionView(taskKey, d, taskKey !in decisionsInFlight && why == null, why)
            },
            nodesTitle = if (card.planWaits) I18n.message("card.plan_nodes") else I18n.message("card.nodes"),
            nodes = card.nodes.mapIndexed { i, n ->
                val key = nodeKey(n.id)
                NodeView(
                    n.id,
                    "${i + 1}. ${n.title}" + (if (card.planWaits && n.status == NODE_PENDING) "" else " — " + StatusText.of(n.status, n.attempts)),
                    Decisions.forNode(n.status).map { DecisionView(key, it, key !in decisionsInFlight) },
                    Tone.of(n.status),
                )
            },
            questions = card.openQuestions.map { QuestionView(it.id, it.askedBy, it.body, it.id !in answersInFlight) },
            planWaits = card.planWaits,
        )
    }

    /** The parts of [next] that differ from the [shown] model; every part when nothing is shown yet. */
    fun changed(shown: CardView?, next: CardView): Set<CardPart> {
        if (shown == null) return CardPart.entries.toSet()
        val parts = mutableSetOf<CardPart>()
        if (shown.header != next.header) parts += CardPart.HEADER
        if (shown.decisions != next.decisions || shown.planWaits != next.planWaits) parts += CardPart.DECISIONS
        if (shown.nodesTitle != next.nodesTitle || shown.nodes != next.nodes) parts += CardPart.NODES
        if (shown.questions != next.questions) parts += CardPart.QUESTIONS
        return parts
    }
}

/** Pure rules of the feed and picker views. */
object ViewChanges {
    /** Pixels from the end that still count as "at the bottom". */
    const val BOTTOM_SLACK_PX = 4

    /** True when the scroll bar ([value], [extent], [maximum]) shows the end of the feed. */
    fun atBottom(value: Int, extent: Int, maximum: Int): Boolean = value + extent >= maximum - BOTTOM_SLACK_PX

    /** True when the picker must be rebuilt: the shown entries differ from the new entries. */
    fun pickerChanged(shown: List<TaskSummary>, next: List<TaskSummary>): Boolean = shown != next
}
