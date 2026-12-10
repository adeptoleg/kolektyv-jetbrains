package dev.kolektyv.phpstorm

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.ex.ToolWindowManagerListener
import com.intellij.util.concurrency.AppExecutorUtil
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** The server URL and its token, read together off the EDT (PasswordSafe can block). */
class Connection(val url: String, val token: String?, val gen: Long) {
    /** Never prints the token. */
    override fun toString(): String = "Connection($url, gen=$gen)"
}

/**
 * Thrown by [CollectiveConnection.read] when the token cannot be read (PasswordSafe failed). [url] and [conn] are
 * the server URL and the connection generation at the failure: the error is shown only while both are current.
 */
class CredentialReadFailed(val url: String, val conn: Long, cause: Throwable) :
    RuntimeException(cause.javaClass.simpleName, cause, false, false)

/** Thrown on a poll thread when the poll must stop: hidden, disposed, or another connection. */
class PollStopped : RuntimeException(null, null, false, false)

/**
 * The connection generation of the whole IDE: all panels, the background polls and Settings → Apply use it.
 * [read] and [applied] run under one lock, so a read of the old token never gets the generation of a newer Apply.
 */
object CollectiveConnection {
    val generations = ConnectionGeneration()
    private val lock = Any()

    /** Reads the URL and the token and observes them. Call off the EDT (PasswordSafe can block). */
    fun read(): Connection {
        // the desktop app restarted with a new port / token: take them before reading (rate-limited, never throws)
        try {
            DesktopLink.refreshIfDue()
        } catch (_: RuntimeException) {
        }
        return readSettings()
    }

    private fun readSettings(): Connection = synchronized(lock) {
        val url = CollectiveSettings.getInstance().serverUrl
        val token = try {
            CollectiveToken.get(url)
        } catch (e: RuntimeException) {
            throw CredentialReadFailed(url, generations.current, e)
        }
        // the desktop app is not running: no token to whatever listens on its old port now
        val sent = if (CollectiveSettings.getInstance().followApp && DesktopLink.appDown) null else token
        Connection(url, sent, generations.observe(url, sent))
    }

    /**
     * Settings → Apply: publishes [url] and, when the URL or the token changed, starts a new generation at once.
     * A result fetched with the old URL or the old token is then stale also when no poll read the new settings yet.
     * Call after the token write succeeded, off the EDT (the lock waits for a running [read]).
     */
    fun applied(url: String, tokenChanged: Boolean) {
        synchronized(lock) {
            val settings = CollectiveSettings.getInstance()
            val before = settings.serverUrl
            settings.serverUrl = url
            if (tokenChanged || settings.serverUrl != before) generations.bump()
        }
    }
}

/** Pure paged read of the task list that keeps the pages read before a failure. */
object PagedRead {
    /**
     * Reads every page like [TaskPages.all]. When a page request of [fetch] fails (not [PollStopped]), calls
     * [onPartial] with the entries of the pages read before (when there are any), then throws the failure again.
     * A failure of [beforeEach] stops the read without [onPartial].
     */
    fun all(
        beforeEach: () -> Unit,
        fetch: (Int) -> TaskPage,
        onPartial: (List<TaskSummary>) -> Unit,
    ): List<TaskSummary> {
        val read = mutableListOf<TaskSummary>()
        return TaskPages.all(beforeEach) { page ->
            try {
                fetch(page).also { read += it.entries }
            } catch (e: PollStopped) {
                throw e
            } catch (e: RuntimeException) {
                if (read.isNotEmpty()) onPartial(read.toList())
                throw e
            }
        }
    }
}

/** Last task list of a connection generation; the panel shows it at once when it becomes visible. */
class TaskListSnapshot(val gen: Long, val url: String, val entries: List<TaskSummary>, val scope: Scope? = null) {
    /**
     * The snapshot with the title and the status of the accepted [card] of connection [cardGen]: a card is newer than
     * the task list, so a reopened window shows the card data. Returns this snapshot when nothing changes.
     */
    fun withCard(cardGen: Long, card: TaskCard): TaskListSnapshot {
        if (cardGen != gen) return this
        val entry = entries.firstOrNull { it.id == card.id } ?: return this
        if (entry.title == card.title && entry.status == card.status) return this
        return TaskListSnapshot(gen, url, PickerOverrides.patch(entries, card.id, card.title, card.status), scope)
    }
}

/**
 * Poll hub of one project (light project service, disposed when the project closes).
 *
 * Owns the shared state of the window polling ([CollectivePanel]) and of the background poll: the polling budget
 * ([PollScheduler]), the task statuses, the last task list and the balloon state ([BalloonFeed]). So the budget and
 * the balloons stay the same across a switch between the two.
 *
 * Visibility ([setWindowVisible], EDT): while the tool window is visible only the panel polls; while it is closed or
 * hidden only the background poll runs (every [PollIntervals.BACKGROUND_MS]: the task list and the cards of the
 * active tasks, no feed). [dispose] stops the background poll.
 */
@Service(Service.Level.PROJECT)
class CollectivePoller(private val project: Project) : Disposable {
    private val scheduler = PollScheduler()
    private var schedulerConn: Long? = null
    private val statuses = ConcurrentHashMap<String, String>()
    private val balloons = BalloonFeed()
    // Shared status gate (under the lock of this object): connection and start of the last automatic status request.
    private var statusGateConn: Long? = null
    private var statusGateAt = 0L
    // The selected task of the window polling (under the lock).
    private var windowSelected: String? = null
    /** Order of the card responses of both polling modes, the selected card included. */
    private val cardOrder = CardOrder()

    @Volatile var lastTaskList: TaskListSnapshot? = null
        private set

    // EDT state.
    private var panel: CollectivePanel? = null
    private var windowVisible = false
    /** The polling mode that owns the shared state; null before the first visibility report. */
    private var mode: PollMode? = null
    private var backgroundFuture: ScheduledFuture<*>? = null
    /** The ownership generation whose window polling has started (after the background drain); 0 while none. */
    private var windowOwner = 0L

    @Volatile private var disposed = false
    /**
     * Ownership generation: changes (under the lock of this object) on each switch of the polling mode and on
     * [dispose]. Polling work of an older owner issues no request and changes no shared state.
     */
    @Volatile private var owner = 0L
    private val backgroundExecutor = AppExecutorUtil.createBoundedScheduledExecutorService("Kolektyv background", 1)

    /** True while [token] is the ownership generation of the current polling mode. */
    fun owns(token: Long): Boolean = !disposed && owner == token

    // ---- shared poll state (any thread) ----

    /** Returns false for an older connection generation; a newer one resets the budget, the statuses and the list. */
    @Synchronized
    fun sync(gen: Long): Boolean {
        val current = schedulerConn
        if (current != null && gen < current) return false
        if (current == null || gen > current) {
            schedulerConn = gen
            scheduler.reset()
            statuses.clear()
            lastTaskList = null
            // Every poll calls [sync] before its first request: the balloon cutoff of [gen] is set now.
            balloons.start(gen)
        }
        return true
    }

    /** The requests due for the polling work of [owner]; nothing is due (and nothing is reserved) for an old owner. */
    @Synchronized
    fun plan(
        owner: Long,
        mode: PollMode,
        selected: String?,
        cardThreadFree: Boolean = true,
        feedThreadFree: Boolean = true,
    ): PollPlan {
        if (!owns(owner)) return PollPlan(false, false, null)
        // The selected-card plan (card thread busy) runs before each selected card request: record the selection.
        if (mode == PollMode.WINDOW && !cardThreadFree && selected != null) windowSelected = selected
        return scheduler.due(now(), mode, selected, cardThreadFree, feedThreadFree)
    }

    @Synchronized
    fun pollSelectedNow() = scheduler.pollSelectedNow()

    @Synchronized
    fun activeCardIds(selected: String?, mode: PollMode): List<String> {
        if (mode == PollMode.WINDOW) windowSelected = selected
        return PollScheduler.activeCardIds(HashMap(statuses), selected, mode)
    }

    /**
     * Loads the task list (`GET /api/v1/status` for the active tasks, `GET /api/v1/tasks?status=done` for the recent
     * done tasks) and records it for [owner]. [check] runs before each request; its exception stops the load.
     * An old [owner] records nothing: the load stops with [PollStopped].
     */
    fun loadTaskList(api: CollectiveApi, c: Connection, owner: Long, check: () -> Unit): List<TaskSummary> {
        check()
        // The tasks of this IDE project only ([ProjectScopes]): the active tasks by their project, the done ones by
        // the query. A folder that is no Collective project shows no task until the user chooses.
        val scope = ProjectScopes.getInstance(project).resolve(api, c)
        check()
        val active: List<TaskSummary>
        val done: List<TaskSummary>
        if (scope == Scope.Unbound) {
            active = emptyList()
            done = emptyList()
        } else {
            awaitStatusGate(c.gen, owner, check)
            active = api.status().activeTasks.filter { scope.admits(it.project) }
            check()
            // Every page of the done tasks: a tracked task that finished can be on a later page. When a later page
            // fails, the balloons still get the done tasks of the pages read before (then the failure goes on).
            done = PagedRead.all(check, { api.listTasksPage(TaskStatuses.DONE, it, scope.query) }) { partial ->
                deliverPartialList(c, owner, check, partial)
            }
        }
        val entries = TaskPicker.entries(active, done)
        // The statuses and the balloons get the whole response, not the trimmed picker entries.
        val all = TaskPicker.all(active, done)
        val alerts = synchronized(this) {
            if (!owns(owner)) throw PollStopped()
            if (!sync(c.gen)) return entries
            statuses.clear()
            all.forEach { statuses[it.id] = it.status }
            lastTaskList = TaskListSnapshot(c.gen, c.url, entries, scope)
            balloons.taskList(c.gen, all)
        }
        notifyAlerts(c.gen, alerts)
        return entries
    }

    /**
     * Gives the balloons the [entries] of the done pages read before a failed page. Only while [owner] owns the
     * polling and [c] is the current connection ([check]); the statuses, the picker list and the baseline stay.
     */
    private fun deliverPartialList(c: Connection, owner: Long, check: () -> Unit, entries: List<TaskSummary>) {
        try {
            check()
        } catch (_: RuntimeException) {
            return
        }
        val alerts = synchronized(this) {
            if (!owns(owner) || !sync(c.gen)) return
            balloons.listEntries(c.gen, entries)
        }
        notifyAlerts(c.gen, alerts)
    }

    /**
     * Background poll between two task lists: loads the roster `GET /api/v1/tasks?status=<s>` for each active status
     * (no `GET /api/v1/status`, so its 60 s limit stays). The filtered lists hold only the active tasks, so a resumed
     * or new task is in the roster also when the unfiltered list has more than one page; it gets its card at this tick.
     *
     * The roster records only active statuses. A tracked task that left the active statuses (paused, done) is not in
     * the roster and keeps its last active status: its card is requested at this tick and [acceptCard] gives the
     * status change to the shared balloon state, with the same deduplication as the card and task list responses.
     * The picker list and the snapshot stay unchanged: the next task list gives them.
     * Each status list is read to its last page, so a task of a later page is in the roster too.
     */
    fun loadRoster(api: CollectiveApi, c: Connection, owner: Long, check: () -> Unit) {
        val scope = ProjectScopes.getInstance(project).resolve(api, c)
        if (scope == Scope.Unbound) return
        val roster = ROSTER_STATUSES.flatMap { status ->
            api.listAllTasks(status, check, scope.query).filter { it.status in TaskStatuses.ACTIVE }
        }
        synchronized(this) {
            if (!owns(owner)) throw PollStopped()
            if (!sync(c.gen)) return
            roster.forEach { statuses[it.id] = it.status }
        }
    }

    /**
     * Shared lower bound of the automatic `GET /api/v1/status` of both polling modes: waits until
     * [PollIntervals.STATUS_MS] passed since the previous start for connection [gen], then records the new start.
     * The wait runs in slices and stops with [PollStopped] when [owner] loses the ownership (thread interrupt too).
     */
    private fun awaitStatusGate(gen: Long, owner: Long, check: () -> Unit) {
        while (true) {
            val wait = synchronized(this) {
                if (!owns(owner)) throw PollStopped()
                val last = if (statusGateConn == gen) statusGateAt else null
                val w = StatusGate.waitMs(last, now())
                if (w == 0L) {
                    statusGateConn = gen
                    statusGateAt = now()
                }
                w
            }
            if (wait == 0L) return
            try {
                Thread.sleep(minOf(wait, STATUS_GATE_SLICE_MS))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw PollStopped()
            }
            check()
        }
    }

    /**
     * Loads the card of each id; each card feeds the balloons as it arrives. A failing card fails only its task.
     *
     * Before each request the batch re-reads the shared state: it skips a task that the window polling now selects
     * (its card has its own worker) and a task whose known status is no longer active. A card whose request started
     * before a newer card of the same task was accepted is dropped, so an old card never undoes a newer state.
     */
    fun loadCards(api: CollectiveApi, gen: Long, owner: Long, ids: List<String>, check: () -> Unit): CardBatchResult {
        val cards = LinkedHashMap<String, TaskCard>()
        val missing = LinkedHashSet<String>()
        val failed = LinkedHashMap<String, String>()
        for (id in ids) {
            check()
            val started = synchronized(this) {
                val active = statuses[id]?.let { it in TaskStatuses.ACTIVE } == true
                if (id == windowSelected || !active) null else cardOrder.start()
            } ?: continue
            val one = CardBatch.load(listOf(id)) { api.task(it).also { card -> acceptCard(gen, owner, card, started) } }
            cards.putAll(one.cards)
            failed.putAll(one.failed)
            one.missing.forEach { if (acceptMissing(gen, owner, it, started)) missing += it }
        }
        return CardBatchResult(cards, missing, failed)
    }

    /**
     * Records [card] of connection [gen] (its status and its balloons) and shows the balloons. The polling work of an
     * old [owner] records nothing: its response can be older than the state of the current polling mode.
     * [started] is the number of the request ([startCard]); a response older than an accepted one is dropped.
     * Returns false when the card was dropped: the caller must not show it.
     */
    fun acceptCard(gen: Long, owner: Long, card: TaskCard, started: Long): Boolean {
        val alerts = synchronized(this) {
            if (!owns(owner) || !sync(gen)) return false
            if (!cardOrder.accept(card.id, started)) return false
            if (statuses.containsKey(card.id)) statuses[card.id] = card.status
            lastTaskList = lastTaskList?.withCard(gen, card)
            balloons.card(gen, card)
        }
        notifyAlerts(gen, alerts)
        return true
    }

    /** The number of a card request (see [CardOrder]); call just before the request of the selected card. */
    fun startCard(): Long = cardOrder.start()

    /** Records that the task [id] is missing; returns false when the response was dropped (old owner or older card). */
    fun acceptMissing(gen: Long, owner: Long, id: String, started: Long): Boolean {
        synchronized(this) {
            if (!owns(owner) || !sync(gen)) return false
            if (!cardOrder.accept(id, started)) return false
            statuses.remove(id)
            balloons.missing(gen, id)
            return true
        }
    }

    /** Shows the balloons on the EDT while [gen] is still the current connection generation. */
    private fun notifyAlerts(gen: Long, alerts: List<Alert>) {
        if (alerts.isEmpty()) return
        ApplicationManager.getApplication().invokeLater {
            if (disposed || project.isDisposed || !CollectiveConnection.generations.isCurrent(gen)) return@invokeLater
            alerts.forEach { alert ->
                val n = NotificationGroupManager.getInstance().getNotificationGroup(CollectivePanel.NOTIFICATION_GROUP)
                    .createNotification(PathLinks.escape(alert.title), PathLinks.escape(alert.text), NotificationType.INFORMATION)
                if (TaskTabs.available()) {
                    n.addAction(NotificationAction.createSimpleExpiring(I18n.message("tab.open")) {
                        TaskTabs.open(project, alert.taskId, alert.taskTitle)
                    })
                }
                n.notify(project)
            }
        }
    }

    // ---- visibility (EDT) ----

    /** EDT: the panel of the tool window content; it polls while the tool window is visible. */
    fun attach(p: CollectivePanel) {
        if (disposed) return
        panel = p
        Disposer.register(p) { if (panel === p) panel = null }
        // While the old background tick still runs, the panel waits: [setWindowVisible] starts it after the drain.
        p.setActive(windowVisible && windowOwner == owner, owner)
    }

    /**
     * EDT: switches between the window polling and the background poll; never both at the same time. A switch first
     * takes the ownership from the old mode (see [owner]), so a response of the old mode that is still in flight
     * changes no shared state; then it stops the old mode and starts the new one.
     *
     * Background → window: the window polling starts only after the background tick that is still running has
     * exited (waited for off the EDT, see [afterBackgroundIdle]), so no window request runs beside a background one.
     * Window → background: the background poll starts only after the poll executors of the panel
     * ([CollectivePanel.pollExecutors]) finished their requests in flight, so no background request runs beside them.
     */
    fun setWindowVisible(visible: Boolean) {
        if (disposed) return
        windowVisible = visible
        val next = if (visible) PollMode.WINDOW else PollMode.BACKGROUND
        if (mode == next) return
        mode = next
        val token = synchronized(this) {
            // The background poll has no selected task: it polls the cards of all active tasks.
            if (!visible) windowSelected = null
            ++owner
        }
        if (visible) {
            stopBackground()
            afterBackgroundIdle {
                // A later switch or dispose took the ownership meanwhile: that switch decides the mode.
                if (!owns(token) || !windowVisible) return@afterBackgroundIdle
                windowOwner = token
                panel?.setActive(true, token)
            }
        } else {
            windowOwner = 0L
            val p = panel
            p?.setActive(false, token)
            // Window → background: the background poll starts only after the window requests in flight have exited.
            afterIdle(p?.pollExecutors() ?: emptyList()) {
                if (!owns(token) || windowVisible) return@afterIdle
                startBackground(token)
            }
        }
    }

    /** Runs [action] on the EDT after the background executor finished its running tick (see [afterIdle]). */
    private fun afterBackgroundIdle(action: () -> Unit) = afterIdle(listOf(backgroundExecutor), action)

    /**
     * Runs [action] on the EDT after each executor of [executors] finished its running work ([ExecutorDrain]). Each
     * executor has one thread, so a no-op submitted after the cancel runs only when the old work has exited. The
     * wait runs on a pooled thread, never on the EDT.
     */
    private fun afterIdle(executors: List<java.util.concurrent.ExecutorService>, action: () -> Unit) {
        val app = ApplicationManager.getApplication()
        app.executeOnPooledThread(Runnable {
            try {
                ExecutorDrain.await(executors)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return@Runnable
            }
            app.invokeLater({ if (!disposed) action() }, project.disposed)
        })
    }

    private fun startBackground(token: Long) {
        if (backgroundFuture != null) return
        backgroundFuture = backgroundExecutor.scheduleWithFixedDelay(
            { backgroundTick(token) }, 0, PollIntervals.BACKGROUND_MS, TimeUnit.MILLISECONDS,
        )
    }

    private fun stopBackground() {
        val f = backgroundFuture ?: return
        f.cancel(true)
        backgroundFuture = null
    }

    /** Background thread: the task list and the cards of the active tasks; no feed, no UI except the balloons. */
    private fun backgroundTick(token: Long) {
        if (!owns(token)) return
        try {
            val c = CollectiveConnection.read()
            if (!sync(c.gen) || c.token.isNullOrBlank()) return
            val plan = plan(token, PollMode.BACKGROUND, null)
            if (plan.isEmpty) return
            val api = CollectiveApi(c.url, c.token)
            val check = { if (!owns(token) || CollectiveConnection.read().gen != c.gen) throw PollStopped() }
            // A failed task list or roster (for example HTTP 503) does not cancel the due cards.
            BackgroundSteps.run(
                plan,
                taskList = { loadTaskList(api, c, token, check) },
                roster = { loadRoster(api, c, token, check) },
                cards = { loadCards(api, c.gen, token, activeCardIds(null, PollMode.BACKGROUND), check) },
            )
        } catch (_: PollStopped) {
            // The window became visible, the project closed or the connection changed.
        } catch (_: RuntimeException) {
            // Background errors are silent: the panel shows the polling status when the window is visible.
        }
    }

    override fun dispose() {
        disposed = true
        synchronized(this) { owner++ }
        stopBackground()
        backgroundExecutor.shutdownNow()
        panel = null
    }

    private fun now(): Long = System.nanoTime() / 1_000_000

    companion object {
        /** The statuses of the background roster: the active statuses, in a fixed order. */
        private val ROSTER_STATUSES = listOf(TaskStatuses.PLANNING, TaskStatuses.PLAN_REVIEW, TaskStatuses.RUNNING)

        /** Slice of the status gate wait: the waiting thread re-checks its ownership at least this often. */
        private const val STATUS_GATE_SLICE_MS = 1_000L

        fun getInstance(project: Project): CollectivePoller = project.getService(CollectivePoller::class.java)
    }
}

/**
 * Project listener (plugin.xml): follows the visibility of the tool window «Колектив» also before its content
 * exists, so the background poll starts when the project opens with the tool window closed.
 */
class CollectiveWindowListener(private val project: Project) : ToolWindowManagerListener {
    override fun toolWindowsRegistered(ids: List<String>, toolWindowManager: ToolWindowManager) {
        if (CollectiveToolWindowFactory.ID in ids) update(toolWindowManager)
    }

    override fun stateChanged(toolWindowManager: ToolWindowManager) = update(toolWindowManager)

    private fun update(manager: ToolWindowManager) {
        val app = ApplicationManager.getApplication()
        val apply = {
            if (!project.isDisposed) {
                manager.getToolWindow(CollectiveToolWindowFactory.ID)?.let {
                    CollectivePoller.getInstance(project).setWindowVisible(it.isVisible)
                }
            }
        }
        if (app.isDispatchThread) apply() else app.invokeLater({ apply() }, project.disposed)
    }
}
