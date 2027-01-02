package dev.kolektyv.phpstorm

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Component
import java.awt.FlowLayout
import java.awt.KeyboardFocusManager
import java.awt.Point
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JEditorPane
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.event.HyperlinkEvent
import javax.swing.text.DefaultCaret
import javax.swing.text.html.HTML
import javax.swing.text.html.HTMLDocument

/**
 * Content of the tool window «Колектив»: task picker, task header with nodes and decisions, open questions,
 * live feed and the message field.
 *
 * Polling budget: a clock ([clockTick], every [PollIntervals.TICK_MS]) asks the shared [PollScheduler] of the
 * project ([CollectivePoller]) which requests are due. [cardExecutor] runs [cardTick] (task list every 60 s, cards
 * of the other active tasks every 30 s); [selectedExecutor] runs [selectedCardTick] and [feedExecutor] runs [feedTick]
 * (card and feed of the selected task every 5 s), so no slow request delays another kind. A busy executor gets no new
 * work at a tick.
 * Actions run on pooled threads. Swing is changed only in [ui] (invokeLater). The panel polls only while the
 * tool window is visible ([setActive], called by [CollectivePoller]) and stops for good in [dispose].
 *
 * Repaint: each UI part (picker, header, decisions, nodes, questions, feed) changes only when its model differs
 * from the shown model ([CardViews.changed], [ViewChanges]). Components are reused by key, so the typed text, the
 * focus and the feed scroll position stay.
 *
 * Connection generation ([CollectiveConnection]): a change of the server URL or the token drops the whole panel
 * state ([resetConnection]) and every result or queued action made for the previous connection.
 */
class CollectivePanel(private val project: Project) : JPanel(BorderLayout()), Disposable, RoadmapHost, ConsultHost {
    private val poller = CollectivePoller.getInstance(project)
    private val cardExecutor = AppExecutorUtil.createBoundedScheduledExecutorService("Kolektyv poll", 1)
    private val feedExecutor = AppExecutorUtil.createBoundedScheduledExecutorService("Kolektyv feed", 1)
    /** Card of the selected task: its own thread, so a slow feed request never delays the card (and the reverse). */
    private val selectedExecutor = AppExecutorUtil.createBoundedScheduledExecutorService("Kolektyv selected", 1)
    // Written on the clock thread and on the EDT (cancel on hide).
    @Volatile private var clockFuture: ScheduledFuture<*>? = null
    @Volatile private var cardJob: Future<*>? = null
    @Volatile private var feedJob: Future<*>? = null
    @Volatile private var selectedJob: Future<*>? = null

    @Volatile private var disposed = false
    @Volatile private var active = false
    /** Changes on each show / hide; a poll started in an older generation issues no request and applies no result. */
    @Volatile private var visibleGen = 0L
    /**
     * The selected task, its selection generation and the connection generation it was selected in; one object so
     * the poll thread reads all of them consistently. A selection of an older connection is never polled.
     */
    private data class Selection(val taskId: String?, val gen: Long, val conn: Long)

    @Volatile private var selection = Selection(null, 0, 0)
    private val selectedTaskId: String? get() = selection.taskId

    private val connections get() = CollectiveConnection.generations

    /**
     * A new connection generation (Settings → Apply, or a read that sees another URL or token) clears the shown data
     * at once, also while the window is hidden: no poll has to read the new settings first.
     */
    private val removeConnectionListener = connections.addListener { gen -> ui { resetConnection(gen) } }

    // Card-thread state (used only on [cardExecutor]).
    /** Connection generation and start time of the last polling `GET /api/v1/status` (see [awaitStatusBudget]). */
    private var statusStart: Pair<Long, Long>? = null

    // Feed-thread state (used only on [feedExecutor]).
    private var feedConn = 0L
    private var cursor = FeedCursor()
    private var cursorGen = -1L

    // EDT state.
    /** The connection generation the UI shows. */
    private var uiConn = 0L
    /** Feed events that arrived while the window was hidden; the next visible poll delivers them. */
    private val pendingFeed = mutableListOf<FeedEvent>()
    /** Selection generation of [pendingFeed]. */
    private var pendingFeedSel = -1L
    /** Polling status of the card thread, of the selected card thread and of the feed thread; shown in [statusLine]. */
    private var cardsStatus: String? = null
    /** Why the lesson drafts could not be read (shown in the status line; the task list may still work). */
    private var lessonsStatus: String? = null
    private var selectedStatus: String? = null
    private var feedStatus: String? = null
    /** Result of the last user action; separate from the polling status (see [ActionStatus]). */
    private val actionStatus = ActionStatus()
    /** Result ID of the newest started action; an older action's result does not reach [actionStatus]. */
    private var actionSeq = 0L
    private val actionLine = JBLabel()
    private val actionRow = JPanel(BorderLayout(JBUI.scale(4), 0))
    private val pickerModel = DefaultComboBoxModel<TaskSummary>()
    private val picker = ComboBox(pickerModel)
    private var updatingPicker = false
    /** Card summaries accepted after the last task list snapshot; a reopened window applies them. */
    private val pickerOverrides = PickerOverrides()
    private val statusLine = JBLabel()
    /** The Collective project of this IDE project ([ProjectScopes]) and the button to change it. */
    /** Plain text that wraps to the panel width (no HTML: a project name from the server stays text). */
    private val scopeLabel = javax.swing.JTextArea().apply {
        isEditable = false
        isFocusable = false
        lineWrap = true
        wrapStyleWord = true
        isOpaque = false
        border = JBUI.Borders.empty()
        font = JBUI.Fonts.label()
    }
    private val scopeChange = JButton(I18n.message("scope.change"))
    /** The first thing to do ([Setup]): connect, open the settings or add the folder; hidden when nothing is missing. */
    private val setupButton = JButton()
    /** EDT: the link as the last task list saw it ([Setup]); [appFound] — the Kolektyv app runs on this computer. */
    private var link = Link.UNKNOWN
    /** EDT: what the Collective knows about the bound project (null — not asked yet for this connection). */
    private var knowledge: Knowledge? = null
    /** Lesson drafts waiting for the user (EDT). */
    private var lessons: List<Lesson> = emptyList()
    /** EDT: what waits for the user, of the scope shown ([loadPlanning]). */
    private var planning: PlanningState = PlanningState.Unknown
    /** EDT: the scope of [planning]: after another project is chosen the old list is not shown. */
    private var planningScope: Scope? = null
    /** The connection and the scope of the last planning answer that the window showed; written on the EDT. */
    @Volatile private var planningOf: Pair<Long, Scope?>? = null
    /** The agents of the IDE that answer a question now: they stop with the window. */
    private val consultants = CopyOnWriteArrayList<IdeConsultant>()
    /** EDT: the side tabs ([SideTabs]) get the data this panel loads. */
    var onSide: (SideState) -> Unit = {}
    private var appFound = false
    private val newTaskButton = JButton(I18n.message("task.new"))
    private val openTab = JButton(I18n.message("tab.open"))
    private val header = JBLabel()
    private val decisionsPanel = JPanel(com.intellij.util.ui.WrapLayout(FlowLayout.LEFT, JBUI.scale(4), JBUI.scale(2)))
    /** Stands before «Approve» while a plan waits: the panel names only the steps, the whole plan is in the room tab. */
    private val viewPlan = JButton(I18n.message("plan.view")).apply { addActionListener { currentCard?.let(::openPlan) } }
    /** Why «Approve» is off. */
    private val planNote = javax.swing.JTextArea().apply {
        isEditable = false
        isFocusable = false
        lineWrap = true
        wrapStyleWord = true
        isOpaque = false
        isVisible = false
        border = JBUI.Borders.empty()
        font = JBUI.Fonts.label()
        foreground = Tone.WAIT.color
    }
    /** Reasons of decisions that did not go through: the next question starts with them. */
    private val reasonDrafts = mutableMapOf<String, String>()
    private val nodesPanel = JPanel(VerticalLayout(JBUI.scale(2)))
    private val questionsPanel = JPanel(VerticalLayout(JBUI.scale(4)))
    /** Reused components by key: a rebuilt part keeps the typed text, the enabled state and the focus. */
    private val answerFields = mutableMapOf<String, JBTextField>()
    private val answerButtons = mutableMapOf<String, JButton>()
    private val questionPanes = mutableMapOf<String, JEditorPane>()
    /** Decision buttons by "<in-flight key>|<decision>". */
    private val decisionButtons = mutableMapOf<String, JButton>()
    private val feedPane = htmlPane()
    private val feedScroll = JBScrollPane(feedPane)
    private val feedLines = ArrayDeque<String>()
    /** Sequence number of the next feed line; the line ids ([feedLineId]) stay the same when older lines are trimmed. */
    private var feedNextSeq = 0L
    private val messageField = JBTextField()
    private val sendButton = JButton(I18n.message("panel.send"))
    /** Tasks with a message request in flight; the message field is locked only while such a task is selected. */
    private val messagesInFlight = mutableSetOf<String>()
    /** Message drafts of the tasks that are not selected, by task id. */
    private val drafts = mutableMapOf<String, String>()
    /** Decision targets ("task:<id>" / "node:<id>") with a request in flight; their buttons stay disabled. */
    private val decisionsInFlight = mutableSetOf<String>()
    private val answersInFlight = mutableSetOf<String>()
    private var currentCard: TaskCard? = null
    /** The card model that the UI shows; null before the first render. */
    private var shownView: CardView? = null

    init {
        picker.renderer = Tone.tasks(I18n.message("panel.no_tasks"))
        picker.addActionListener { if (!updatingPicker) onSelectionChanged() }
        val refresh = JButton(I18n.message("panel.refresh")).apply { addActionListener { pollNow() } }
        val dismiss = JButton(I18n.message("panel.dismiss")).apply {
            toolTipText = I18n.message("panel.dismiss_tip")
            addActionListener {
                actionStatus.dismiss()
                renderAction()
            }
        }
        actionRow.add(actionLine, BorderLayout.CENTER)
        actionRow.add(dismiss, BorderLayout.EAST)
        val lines = JPanel(VerticalLayout(JBUI.scale(2))).apply {
            add(statusLine)
            add(actionRow)
        }
        openTab.toolTipText = I18n.message("tab.open_hint")
        openTab.isVisible = TaskTabs.available()
        openTab.addActionListener { (picker.selectedItem as? TaskSummary)?.let { TaskTabs.open(project, it.id, it.title) } }
        val buttons = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
            add(openTab)
            add(refresh)
        }
        scopeChange.addActionListener { ScopeChooser.show(project, scopeChange) }
        setupButton.addActionListener { onSetup() }
        newTaskButton.addActionListener { newTask() }
        // the text on its own line (it wraps to the panel width), the buttons under it: side by side the text of a
        // narrow tool window was squeezed into a column of single words
        val scopeRow = JPanel(BorderLayout(0, JBUI.scale(2))).apply {
            add(scopeLabel, BorderLayout.NORTH)
            // WrapLayout: in a narrow window the second button goes to the next row and the height counts it
            // (FlowLayout wrapped it but reported one row, so the row was cut off — review of PR #7)
            add(SetupRow.buttons(newTaskButton, setupButton, scopeChange), BorderLayout.CENTER)
            border = JBUI.Borders.emptyBottom(4)
        }
        val top = JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
            add(scopeRow, BorderLayout.NORTH)
            add(picker, BorderLayout.CENTER)
            add(buttons, BorderLayout.EAST)
            add(lines, BorderLayout.SOUTH)
        }
        renderScope()

        val info = JPanel(VerticalLayout(JBUI.scale(6))).apply {
            border = JBUI.Borders.empty(4)
            add(header)
            add(decisionsPanel)
            add(planNote)
            add(nodesPanel)
            add(questionsPanel)
        }

        sendButton.addActionListener { sendMessage() }
        messageField.emptyText.text = I18n.message("panel.message_hint")
        messageField.addActionListener { sendMessage() }
        val messageRow = JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
            add(messageField, BorderLayout.CENTER)
            add(sendButton, BorderLayout.EAST)
        }
        // The text update never moves the view: [renderFeed] keeps the scroll position itself.
        (feedPane.caret as? DefaultCaret)?.updatePolicy = DefaultCaret.NEVER_UPDATE
        val feed = JPanel(BorderLayout()).apply {
            add(feedScroll, BorderLayout.CENTER)
            add(messageRow, BorderLayout.SOUTH)
        }

        val splitter = JBSplitter(true, 0.45f).apply {
            firstComponent = JBScrollPane(info)
            secondComponent = feed
        }
        add(top, BorderLayout.NORTH)
        add(splitter, BorderLayout.CENTER)
        showCard(null)
        renderAction()
    }

    /**
     * Starts the polling when the tool window is visible and stops it when hidden. Call on the EDT, only from
     * [CollectivePoller] (it stops the background poll first, so the two never poll at the same time). [owner] is the
     * ownership generation of the new polling mode; it is also the visibility generation of the polls of this panel.
     */
    fun setActive(visible: Boolean, owner: Long) {
        if (disposed || visible == active) return
        visibleGen = owner
        active = visible
        if (visible) {
            // Settings → Apply can publish a new connection while the window is hidden and no poll read it yet:
            // the card, the feed and the picker of the old connection are dropped before the window shows them.
            resetConnection(connections.current)
            showLastTaskList()
            // a description may be approved on the web page while the window was hidden
            KnowledgeState.getInstance(project).invalidate()
            poller.pollSelectedNow()
            clockFuture = AppExecutorUtil.getAppScheduledExecutorService()
                .scheduleWithFixedDelay(::clockTick, 0, PollIntervals.TICK_MS, TimeUnit.MILLISECONDS)
        } else {
            cancelPolls()
        }
    }

    /** EDT: shows the task list that the background poll (or an earlier visible poll) loaded, before the first tick. */
    private fun showLastTaskList() {
        val s = poller.lastTaskList ?: return
        if (!connections.isCurrent(s.gen) || CollectiveSettings.getInstance().serverUrl != s.url) return
        resetConnection(s.gen)
        if (uiConn != s.gen) return
        setPickerEntries(pickerOverrides.apply(s, s.entries))
        // This list is fresh, so the window does not load its own for up to a minute: without the link the side tabs
        // stay empty for that time.
        setLink(Setup.afterAnswer(link), appFound)
    }

    /** Cancels the clock and the poll jobs. Interrupts the running requests; the visibility generation stops the rest. */
    private fun cancelPolls() {
        clockFuture?.cancel(false)
        clockFuture = null
        cardJob?.cancel(true)
        cardJob = null
        feedJob?.cancel(true)
        feedJob = null
        selectedJob?.cancel(true)
        selectedJob = null
    }

    /** The poll executors of the window polling: [CollectivePoller] waits for them before the background poll starts. */
    fun pollExecutors(): List<ExecutorService> = listOf(cardExecutor, selectedExecutor, feedExecutor)

    override fun dispose() {
        disposed = true
        consultants.forEach(IdeConsultant::stop)
        active = false
        removeConnectionListener()
        cancelPolls()
        cardExecutor.shutdownNow()
        feedExecutor.shutdownNow()
        selectedExecutor.shutdownNow()
    }

    /** EDT: polls the selected task (card and feed) at once; the other requests keep their budget. */
    private fun pollNow() {
        if (disposed || !active) return
        poller.pollSelectedNow()
        AppExecutorUtil.getAppScheduledExecutorService().execute(::clockTick)
    }

    // ---- polling (poll threads) ----

    /** True while the poll of the visibility generation [gen] runs and still owns the shared poll state. */
    private fun isLive(gen: Long): Boolean = !disposed && active && visibleGen == gen && poller.owns(gen)

    /**
     * Clock thread (never blocks): hands a tick to each free executor. Each tick reads and syncs the connection
     * first and asks the scheduler which requests are due only after that, so a new connection never resets a
     * reservation that this tick made (see [cardTick]).
     *
     * The selected task is planned here (the plan does not block): its card ([selectedCardTick]) and its feed
     * ([feedTick]) then run on their own threads, so a slow feed request never delays the card and the reverse.
     * A thread that is still busy skips this slot; when both are busy nothing is reserved.
     */
    private fun clockTick() {
        val gen = visibleGen
        if (!isLive(gen)) return
        val sel = selection
        try {
            if (cardJob?.isDone != false) cardJob = cardExecutor.submit { cardTick(gen) }
            val selectedFree = selectedJob?.isDone != false
            val feedFree = feedJob?.isDone != false
            if (sel.taskId != null && (selectedFree || feedFree) &&
                poller.plan(gen, PollMode.WINDOW, sel.taskId, cardThreadFree = false, feedThreadFree = true).selected != null
            ) {
                if (selectedFree) selectedJob = selectedExecutor.submit { selectedCardTick(gen, sel) }
                if (feedFree) feedJob = feedExecutor.submit { feedTick(gen, sel) }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // Disposed meanwhile.
        }
    }

    /**
     * Card thread: waits until [PollIntervals.STATUS_MS] passed since the previous polling `GET /api/v1/status` of
     * the connection [c] (the scheduler tolerance can make the list due a little early), then records the start.
     */
    private fun awaitStatusBudget(gen: Long, c: Connection) {
        val last = statusStart?.takeIf { it.first == c.gen }?.second
        val wait = StatusGate.waitMs(last, now())
        if (wait > 0) {
            try {
                Thread.sleep(wait)
            } catch (_: InterruptedException) {
                throw PollStopped()
            }
        }
        ensureLive(gen, c)
        statusStart = c.gen to now()
    }

    private fun now(): Long = System.nanoTime() / 1_000_000

    /**
     * Call before each request of a tick: stops the tick when the window was hidden or when the settings no longer
     * give the connection [c] (it re-reads the URL and the token, so a newer connection gets its generation now).
     */
    private fun ensureLive(gen: Long, c: Connection) {
        if (!isLive(gen) || readConnection().gen != c.gen) throw PollStopped()
    }

    /**
     * Poll or action thread: re-reads the URL and the token after a response and before its delivery. A settings
     * change made while the request was in flight (also a token-only change at the same URL) has a newer generation
     * (Settings → Apply bumps it at once), so the EDT drops the old result.
     * A failed token read keeps [c] only while its generation and URL are still the current ones.
     */
    private fun stillCurrent(c: Connection): Boolean = try {
        readConnection().gen == c.gen
    } catch (e: CredentialReadFailed) {
        e.conn == c.gen && e.url == c.url
    }

    /** As [ensureLive], and also stops the feed tick when the user selected another task. */
    private fun ensureFeed(gen: Long, c: Connection, sel: Selection) {
        ensureLive(gen, c)
        if (selection.gen != sel.gen) throw PollStopped()
    }

    /** EDT: true while [c] is the connection of the UI, the newest connection, and still has the URL of the settings. */
    private fun isCurrentConn(c: Connection): Boolean =
        uiConn == c.gen && connections.isCurrent(c.gen) && CollectiveSettings.getInstance().serverUrl == c.url

    /** Applies [block] on the EDT only when the visibility generation [gen] and the connection [c] are current. */
    private fun uiLive(gen: Long, c: Connection, block: () -> Unit) {
        if (!isLive(gen) || !stillCurrent(c)) return
        ui { if (isLive(gen) && isCurrentConn(c)) block() }
    }

    /** As [uiLive], and also only while [sel] is still the selection. */
    private fun uiFeed(gen: Long, c: Connection, sel: Selection, block: () -> Unit) {
        uiLive(gen, c) { if (selection.gen == sel.gen) block() }
    }

    private fun readConnection(): Connection {
        val c = CollectiveConnection.read()
        // Not gated by visibility: the UI of an old connection must be cleared also while the window is hidden.
        if (c.gen > 0) ui { resetConnection(c.gen) }
        return c
    }

    /**
     * Card thread: the task list and the cards of the other active tasks, as the scheduler says. The plan is made
     * after [CollectivePoller.sync], so the reservation belongs to the connection of this tick.
     */
    private fun cardTick(gen: Long) {
        if (!isLive(gen)) return
        var conn: Connection? = null
        try {
            val c = readConnection()
            conn = c
            if (!poller.sync(c.gen)) return
            ensureLive(gen, c)
            val plan = poller.plan(gen, PollMode.WINDOW, null, cardThreadFree = true, feedThreadFree = false)
            // knowledge has its own pace (10 s while collected, at once after a decision): not only with the task list
            if (!plan.taskList && !plan.activeCards) {
                if (!c.token.isNullOrBlank()) {
                    val api = CollectiveApi(c.url, c.token)
                    loadKnowledge(api, c, gen)
                    loadLessons(api, c, gen)
                    // the list of the background poll was fresh when the window opened: do not wait for the next one
                    if (planningOf != c.gen to ProjectScopes.getInstance(project).current(c.gen)) loadPlanning(api, c, gen)
                }
                return
            }
            if (c.token.isNullOrBlank()) {
                val text = if (CollectiveSettings.getInstance().followApp && DesktopLink.appDown) {
                    I18n.message("panel.app_down")
                } else I18n.message("panel.no_token")
                val found = appRunsHere()
                uiLive(gen, c) {
                    setCardsStatus(text)
                    setLink(Link.NO_TOKEN, found)
                }
                return
            }
            val api = CollectiveApi(c.url, c.token)
            val check = { ensureLive(gen, c) }
            val failures = mutableListOf<String>()
            if (plan.taskList) {
                // A failed list does not skip the due cards: they use the last known task statuses of this connection.
                try {
                    awaitStatusBudget(gen, c)
                    val entries = poller.loadTaskList(api, c, gen, check)
                    uiLive(gen, c) {
                        setPickerEntries(entries)
                        setLink(Link.OK, false)
                    }
                    loadPlanning(api, c, gen)
                    loadKnowledge(api, c, gen)
                    loadLessons(api, c, gen)
                } catch (e: PollStopped) {
                    throw e
                } catch (e: CredentialReadFailed) {
                    throw e
                } catch (e: CollectiveApiException) {
                    failures += I18n.message("error.prefix", e.message)
                    // a refused token or no answer: the setup line offers the way to fix it again
                    val status = e.status
                    val refused = status == 401 || status == 403
                    val found = refused && appRunsHere()
                    uiLive(gen, c) { setLink(Setup.afterFailure(status, link), if (refused) found else appFound) }
                } catch (e: RuntimeException) {
                    failures += I18n.message("error.prefix", I18n.message("error.unexpected_with", e.javaClass.simpleName))
                }
            }
            if (plan.activeCards) {
                val ids = poller.activeCardIds(selection.taskId, PollMode.WINDOW)
                poller.loadCards(api, c.gen, gen, ids, check).failureText()?.let { failures += it }
            }
            val failure = failures.joinToString(" · ").ifEmpty { null }
            uiLive(gen, c) { setCardsStatus(failure) }
        } catch (e: PollStopped) {
            // Hidden, disposed or connection changed during the tick: no more requests and no more UI results.
        } catch (e: CredentialReadFailed) {
            // Handled before the connection-scoped check: [conn] can be unknown here (first read failed).
            credentialError(gen, e)
        } catch (e: CollectiveApiException) {
            conn?.let { uiLive(gen, it) { setCardsStatus(I18n.message("error.prefix", e.message)) } }
        } catch (e: RuntimeException) {
            conn?.let { uiLive(gen, it) { setCardsStatus(I18n.message("error.prefix", I18n.message("error.unexpected_with", e.javaClass.simpleName))) } }
        }
    }

    /**
     * Card thread: shows the token read failure for the visible poll [gen]. The EDT drops it after a settings change:
     * another server URL or a newer connection generation than the one at the failure.
     */
    private fun credentialError(gen: Long, e: CredentialReadFailed) {
        if (!isLive(gen)) return
        ui {
            if (isLive(gen) && uiConn == e.conn && connections.isCurrent(e.conn) &&
                CollectiveSettings.getInstance().serverUrl == e.url
            ) {
                setCardsStatus(I18n.message("error.prefix", I18n.message("error.token_read", e.message)))
            }
        }
    }

    /**
     * Selected card thread: the card of the selected task [sel] (planned in [clockTick]). The card reaches the UI as
     * soon as it arrives, independent of the feed request of the same slot ([feedTick]).
     */
    private fun selectedCardTick(gen: Long, sel: Selection) {
        if (!isLive(gen)) return
        var conn: Connection? = null
        try {
            val c = readConnection()
            conn = c
            if (!poller.sync(c.gen)) return
            ensureLive(gen, c)
            val selId = sel.taskId
            // A task selected under an older connection is never sent to the new server.
            if (c.token.isNullOrBlank() || selId == null || sel.conn != c.gen || selection.gen != sel.gen) {
                uiLive(gen, c) { setSelectedStatus(null) }
                return
            }
            ensureFeed(gen, c, sel)
            // The request number: a response older than an accepted card of the same task (a batch) is dropped.
            val started = poller.startCard()
            val card = try {
                CollectiveApi(c.url, c.token).task(selId)
            } catch (e: CollectiveApiException) {
                if (e.status == 404) poller.acceptMissing(c.gen, gen, selId, started)
                throw e
            }
            // The selected card feeds the balloons too: while the window is visible only the window polling does.
            if (!poller.acceptCard(c.gen, gen, card, started)) return
            uiFeed(gen, c, sel) {
                showCard(card)
                updatePickerEntry(card)
                setSelectedStatus(null)
            }
        } catch (e: PollStopped) {
            // Hidden, disposed, another task selected or connection changed during the tick.
        } catch (e: CredentialReadFailed) {
            // The card thread reads the same token and shows the error (see [credentialError]).
        } catch (e: CollectiveApiException) {
            conn?.let { uiFeed(gen, it, sel) { setSelectedStatus(I18n.message("error.card", e.message)) } }
        } catch (e: RuntimeException) {
            conn?.let {
                uiFeed(gen, it, sel) {
                    setSelectedStatus(I18n.message("error.card", I18n.message("error.unexpected_with", e.javaClass.simpleName)))
                }
            }
        }
    }

    /**
     * Feed thread: the feed of the selected task [sel] (planned in [clockTick]), independent of its card
     * ([selectedCardTick]) and of the other cards.
     */
    private fun feedTick(gen: Long, sel: Selection) {
        if (!isLive(gen)) return
        var conn: Connection? = null
        var selected: Selection? = null
        try {
            val c = readConnection()
            conn = c
            if (!poller.sync(c.gen)) return
            if (c.gen != feedConn) {
                cursor = FeedCursor()
                cursorGen = -1L
                feedConn = c.gen
            }
            ensureLive(gen, c)
            val selId = sel.taskId
            // Events kept while hidden are shown before the feed request of this tick can fail.
            uiFeed(gen, c, sel) { drainFeed(sel.gen) }
            // A task selected under an older connection is never sent to the new server.
            if (c.token.isNullOrBlank() || selId == null || sel.conn != c.gen || selection.gen != sel.gen) {
                uiLive(gen, c) { setFeedStatus(null) }
                return
            }
            selected = sel
            val api = CollectiveApi(c.url, c.token)
            if (cursorGen != sel.gen) {
                cursor = FeedCursor()
                cursorGen = sel.gen
            }
            val fresh = mutableListOf<FeedEvent>()
            try {
                var pages = 0
                do {
                    ensureFeed(gen, c, sel)
                    val page = api.events(selId, cursor.after)
                    fresh += cursor.accept(page)
                    pages++
                } while (page.hasMore && pages < MAX_PAGES_PER_TICK)
            } finally {
                // The cursor already moved past the accepted pages: hand them to the EDT even when a later page
                // fails or the window was hidden; the EDT keeps them for the next visible poll.
                val events = fresh.toList()
                if (stillCurrent(c)) ui { onFeed(gen, c, sel.gen, events) }
            }
            uiFeed(gen, c, sel) { setFeedStatus(null) }
        } catch (e: PollStopped) {
            // Hidden, disposed, another task selected or connection changed during the tick.
        } catch (e: CredentialReadFailed) {
            // The card thread reads the same token and shows the error (see [credentialError]).
        } catch (e: CollectiveApiException) {
            feedError(gen, conn, selected, I18n.message("error.feed", e.message))
        } catch (e: RuntimeException) {
            feedError(gen, conn, selected, I18n.message("error.feed", I18n.message("error.unexpected_with", e.javaClass.simpleName)))
        }
    }

    /** Feed thread: shows the feed error [text] only while the connection and the selection of the failed tick are current. */
    private fun feedError(gen: Long, c: Connection?, sel: Selection?, text: String) {
        if (c == null) return
        if (sel == null) uiLive(gen, c) { setFeedStatus(text) } else uiFeed(gen, c, sel) { setFeedStatus(text) }
    }

    // ---- UI (EDT) ----

    private fun ui(block: () -> Unit) {
        ApplicationManager.getApplication().invokeLater { if (!disposed) block() }
    }

    /**
     * A new connection generation: clears the picker, the card, the feed, the drafts, the in-flight locks, the
     * pending events and the statuses. The feed thread resets its cursor itself (see [feedTick]).
     */
    private fun resetConnection(conn: Long) {
        if (conn <= uiConn) return
        uiConn = conn
        link = Link.UNKNOWN
        knowledge = null
        planning = PlanningState.Unknown
        lessons = emptyList()
        lessonsStatus = null
        // the shared buttons may wait for an action of the old connection (it never reports back now)
        setupButton.isEnabled = true
        newTaskButton.isEnabled = true
        updatingPicker = true
        try {
            pickerModel.removeAllElements()
        } finally {
            updatingPicker = false
        }
        selection = Selection(null, selection.gen + 1, conn)
        feedJob?.cancel(true)
        selectedJob?.cancel(true)
        drafts.clear()
        messageField.text = ""
        messagesInFlight.clear()
        decisionsInFlight.clear()
        answersInFlight.clear()
        messageField.isEnabled = true
        sendButton.isEnabled = true
        feedLines.clear()
        renderFeed()
        pendingFeed.clear()
        pendingFeedSel = -1L
        currentCard = null
        showCard(null)
        actionStatus.dismiss()
        renderAction()
        cardsStatus = null
        selectedStatus = null
        feedStatus = null
        renderStatus()
        renderScope()
    }

    /** EDT, visible and current connection only: shows the events kept for the selection [selGen] while hidden. */
    private fun drainFeed(selGen: Long) {
        if (pendingFeedSel != selGen || selGen != selection.gen || pendingFeed.isEmpty()) return
        val shown = pendingFeed.toList()
        pendingFeed.clear()
        appendFeed(shown)
    }

    /** Checks the visibility generation on the EDT; while hidden the events wait for the next visible poll. */
    private fun onFeed(gen: Long, c: Connection, selGen: Long, events: List<FeedEvent>) {
        if (!isCurrentConn(c) || selGen != selection.gen) return
        if (pendingFeedSel != selGen) {
            pendingFeed.clear()
            pendingFeedSel = selGen
        }
        pendingFeed += events
        if (!isLive(gen)) return
        drainFeed(selGen)
    }

    private fun setCardsStatus(text: String?) {
        cardsStatus = text
        renderStatus()
    }

    private fun setSelectedStatus(text: String?) {
        selectedStatus = text
        renderStatus()
    }

    private fun setFeedStatus(text: String?) {
        feedStatus = text
        renderStatus()
    }

    private fun renderStatus() {
        val text = listOfNotNull(cardsStatus, selectedStatus, feedStatus, lessonsStatus).joinToString(" · ")
        if (statusLine.text != text) statusLine.text = text
    }

    /**
     * Card thread: what the Collective knows about the bound project, when [KnowledgeState] says it is due. A failure
     * only waits for the next try: the task list already shows the connection state.
     */
    private fun loadKnowledge(api: CollectiveApi, c: Connection, gen: Long) {
        val scope = ProjectScopes.getInstance(project).current(c.gen) as? Scope.Bound ?: return
        val state = KnowledgeState.getInstance(project)
        val now = System.currentTimeMillis()
        if (!state.due(scope.project.id, c.gen, now)) return
        try {
            val k = api.knowledge(scope.project.id)
            uiLive(gen, c) {
                // only an answer that the window shows counts: a dropped one is asked again at the next tick
                state.loaded(k, c.gen, now)
                knowledge = k
                link = Setup.afterAnswer(link)
                renderScope()
            }
        } catch (e: CollectiveApiException) {
            state.failed(scope.project.id, c.gen, now)
        }
    }

    /**
     * Card thread, with each task list: what waits for the user in the scope of this window. The task list may work
     * while this request fails, so the tab itself says the failure ([PlanningState.Failed]).
     */
    private fun loadPlanning(api: CollectiveApi, c: Connection, gen: Long) {
        val scope = ProjectScopes.getInstance(project).current(c.gen) ?: return
        val answer = if (scope == Scope.Unbound) PlanningState.Unknown
        else PlanningState.of { api.planning((scope as? Scope.Bound)?.project?.id) }
        uiLive(gen, c) {
            // the user may have changed the project while the server answered
            if (ProjectScopes.getInstance(project).current(uiConn) == scope) {
                planning = answer.after(planning.takeIf { planningScope == scope } ?: PlanningState.Unknown)
                planningScope = scope
                planningOf = c.gen to scope
                renderScope()
            }
        }
    }

    /** EDT: asks the structure of the bound project; [done] (EDT) gets the project id of the answer. */
    fun loadStructure(done: (String, StructureState) -> Unit) =
        askProject({ api, id -> StructureState.Known(api.structure(id)) }, { StructureState.Failed(it) }, done)

    /** EDT: asks the development plan of the bound project; [done] (EDT) gets the project id of the answer. */
    override fun loadRoadmap(done: (String, RoadmapState) -> Unit) =
        askProject({ api, id -> RoadmapState(api.roadmap(id)) }, { RoadmapState(error = it) }, done)

    override fun searchRoadmap(query: String, done: (String, RoadmapFound) -> Unit) =
        askProject({ api, id -> RoadmapFound(api.searchRoadmap(id, query)) }, { RoadmapFound(error = it) }, done)

    override fun loadConsult(done: (String, ConsultState) -> Unit) =
        askProject({ api, id -> ConsultState(api.consult(id)) }, { ConsultState(error = it) }, done)

    override fun askConsult(projectId: String, question: String, agent: IdeAgent?, shown: List<ConsultTurn>, done: (String?) -> Unit) =
        changeRoadmap(projectId, { api, id ->
            val asked = api.askConsult(id, question, agent?.id).talk.lastOrNull()
            // an older server does not know agents: the Collective itself answers then. The agent gets what the user typed and
            // the talk that the user saw, never a text that only the answer of the server has
            if (agent != null && asked?.agent == agent.id && asked.question == question) consultAgent(api, id, agent, asked.id, question, shown)
        }, done)

    /** The agent works on a thread of its own; its answer or its failure always goes to the server. */
    private fun consultAgent(api: CollectiveApi, id: String, agent: IdeAgent, asked: Long, question: String, earlier: List<ConsultTurn>) {
        val c = IdeConsultant(agent, Path.of(project.basePath ?: return))
        consultants.add(c)
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                if (disposed) c.stop()
                val (answer, error) = try {
                    c.ask(question, earlier) to null
                } catch (e: Exception) {
                    null to (e.message ?: e.javaClass.simpleName)
                }
                api.answerConsult(id, asked, answer?.text, error, answer?.steps.orEmpty(), c.commit)
            } catch (e: CollectiveApiException) {
                // the server stops waiting after a while and says that there was no answer
                Logger.getInstance(CollectivePanel::class.java).info("the answer of the IDE agent was not accepted: ${e.status}")
            } finally {
                consultants.remove(c)
            }
        }
    }

    override fun consultAgents(projectId: String, done: (List<IdeAgent>) -> Unit) {
        val bound = (ProjectScopes.getInstance(project).current(uiConn) as? Scope.Bound)?.project?.takeIf { it.id == projectId }
        val base = project.basePath
        if (bound == null || base == null) return done(emptyList())
        ApplicationManager.getApplication().executeOnPooledThread {
            val agents = if (!TrustedProjects.isProjectTrusted(project) || ProjectMatch.match(base, listOf(bound)) == null) emptyList() else IdeAgents.find()
            ui { done(agents) }
        }
    }

    private fun <T> askProject(load: (CollectiveApi, String) -> T, failed: (String) -> T, done: (String, T) -> Unit) {
        val scope = ProjectScopes.getInstance(project).current(uiConn) as? Scope.Bound ?: return
        val conn = uiConn
        ApplicationManager.getApplication().executeOnPooledThread {
            val answer = try {
                val c = CollectiveConnection.read()
                if (c.gen != conn) return@executeOnPooledThread
                load(CollectiveApi(c.url, c.token), scope.project.id)
            } catch (e: CollectiveApiException) {
                failed(if (e.status == 404) I18n.message("side.old_server") else e.message)
            } catch (e: CredentialReadFailed) {
                failed(I18n.message("error.token_read", e.message))
            } catch (e: RuntimeException) {
                failed(I18n.message("error.unexpected_with", e.javaClass.simpleName))
            }
            ui { if (uiConn == conn) done(scope.project.id, answer) }
        }
    }

    /**
     * EDT: one action with the development plan of the project [projectId]; [done] (EDT) always comes, with the failure or
     * null. Nothing is sent when the connection or the project of the window changed since the user saw the plan.
     */
    override fun changeRoadmap(projectId: String, call: (CollectiveApi, String) -> Unit, done: (String?) -> Unit) {
        val scope = ProjectScopes.getInstance(project).current(uiConn) as? Scope.Bound
        if (scope?.project?.id != projectId) return done(I18n.message("knowledge.other_server"))
        val conn = uiConn
        ApplicationManager.getApplication().executeOnPooledThread {
            val failure = try {
                val c = CollectiveConnection.read()
                if (c.gen != conn) I18n.message("knowledge.other_server") else {
                    call(CollectiveApi(c.url, c.token), projectId)
                    null
                }
            } catch (e: CollectiveApiException) {
                e.message
            } catch (e: CredentialReadFailed) {
                I18n.message("error.token_read", e.message)
            } catch (e: RuntimeException) {
                I18n.message("error.unexpected_with", e.javaClass.simpleName)
            }
            ui {
                planningOf = null   // a new task under an item belongs to the tab «Planning» too
                done(failure)
            }
        }
    }

    /** EDT: opens [task] in its tab; without the IDE browser — selects it in the list of the tab «Tasks». */
    override fun openTask(task: TaskRef) {
        if (TaskTabs.available()) {
            TaskTabs.open(project, task.id, task.title)
            return
        }
        val i = (0 until pickerModel.size).firstOrNull { pickerModel.getElementAt(it).id == task.id } ?: return
        picker.selectedIndex = i
    }

    /** EDT: opens the read-only page of a step: its goal, check, state and last events. */
    override fun openStep(task: TaskRef, stepId: String) {
        var page: Page? = null
        runAction(uiConn, null, onFinish = { page?.let { StructurePages.open(project, it) } }) { s ->
            val step = s.api.step(task.id, stepId) ?: throw CollectiveApiException(404, "not_found", I18n.message("error.stale_decision"))
            page = StepPage.page(step)
        }
    }

    /** EDT: [decision] for a line of the tab «Planning»; sent only when the server state still allows it. */
    override fun decideTask(task: TaskRef, decision: String) {
        val conn = uiConn
        val text = DialogText.plain(I18n.message("confirm.task", Decisions.label(decision), decision, task.title))
        if (com.intellij.openapi.ui.Messages.showYesNoDialog(project, text, I18n.message("product.name"), com.intellij.openapi.ui.Messages.getQuestionIcon())
            != com.intellij.openapi.ui.Messages.YES) return
        runDecision(conn, CardViews.taskKey(task.id)) { s ->
            if (decision != Decisions.fromTree(s.api.task(task.id).status)) {
                throw CollectiveApiException(409, "stale_decision", I18n.message("error.stale_decision"))
            }
            s.ensure()
            s.api.decideTask(task.id, decision, CollectiveApi.DEFAULT_REASON)
            planningOf = null   // the next tick asks the planning again: the tree shows the new state
        }
    }

    /** Card thread: the lesson drafts waiting for the user, when [LessonState] says it is due; a failure waits a minute. */
    private fun loadLessons(api: CollectiveApi, c: Connection, gen: Long) {
        val state = LessonState.getInstance(project)
        val now = System.currentTimeMillis()
        val bound = (ProjectScopes.getInstance(project).current(c.gen) as? Scope.Bound)?.project?.id
        if (!state.due(c.gen, bound, now)) return
        state.checked(c.gen, bound, now)
        // a refusal or a broken answer is said in the status line (review of PR #9): otherwise «no button» looks
        // like «nothing to review»; the stale list goes away
        val (mine, failure) = try {
            LessonRules.shown(api.lessons(bound), bound)
        } catch (e: CollectiveApiException) {
            emptyList<Lesson>() to I18n.message("lessons.error", e.message)
        } catch (e: PollStopped) {
            throw e
        } catch (e: CredentialReadFailed) {
            throw e
        } catch (e: RuntimeException) {
            emptyList<Lesson>() to I18n.message("lessons.error", I18n.message("error.unexpected_with", e.javaClass.simpleName))
        }
        uiLive(gen, c) {
            lessons = mine
            lessonsStatus = failure
            renderStatus()
            renderScope()
        }
    }

    /** EDT: opens [lesson] with «Схвалити» / «Відхилити» above it. */
    fun openLesson(lesson: Lesson) {
        if (lesson !in lessons) return
        val conn = uiConn
        ApplicationManager.getApplication().executeOnPooledThread {
            val url = try {
                CollectiveConnection.read().takeIf { it.gen == conn }?.url
            } catch (_: RuntimeException) {
                null
            } ?: return@executeOnPooledThread
            ui { if (uiConn == conn) LessonFiles.open(project, url, listOf(lesson)) }
        }
    }

    /** Card thread: does the Kolektyv app run here (its connect file is there)? A file read, never on the EDT. */
    private fun appRunsHere(): Boolean = try {
        DesktopLink.discover() != null
    } catch (_: RuntimeException) {
        false
    }

    private fun setLink(value: Link, found: Boolean) {
        link = value
        appFound = found
        renderScope()
    }

    /**
     * EDT: the line above the task picker — which project the tasks belong to, or the first thing the user must do
     * ([Setup]) with its button: connect to the running app, open the settings, add this folder as a project.
     */
    private fun renderScope() {
        val scope = ProjectScopes.getInstance(project).current(uiConn)
        val known = knowledge?.takeIf { scope is Scope.Bound && it.projectId == scope.project.id }
        val step = Setup.step(link, appFound, scope).let { if (it == SetupStep.NONE && scope is Scope.Bound) KnowledgeRules.step(known) else it }
        val name = (scope as? Scope.Bound)?.project?.name ?: ""
        val text = when {
            step == SetupStep.COLLECT_KNOWLEDGE && known?.failed == true -> I18n.message("knowledge.failed", name)
            step == SetupStep.COLLECT_KNOWLEDGE -> I18n.message("knowledge.none", name)
            step == SetupStep.REVIEW_DRAFTS -> I18n.message("knowledge.drafts", name)
            known?.state == "collecting" -> I18n.message("knowledge.collecting", name)
            link == Link.REJECTED -> I18n.message(if (appFound) "setup.rejected_app" else "setup.rejected")
            link == Link.UNREACHABLE -> I18n.message("setup.unreachable")
            step == SetupStep.CONNECT_APP -> I18n.message("setup.app_found")
            step == SetupStep.OPEN_SETTINGS -> I18n.message("setup.no_app")
            else -> when (scope) {
                null -> ""
                is Scope.Bound -> I18n.message(if (scope.chosen) "scope.chosen" else "scope.bound", scope.project.name)
                Scope.All -> I18n.message("scope.all")
                Scope.Unbound -> I18n.message("scope.unbound")
            }
        }
        scopeLabel.text = text
        scopeLabel.foreground = when (step) {
            SetupStep.CONNECT_APP, SetupStep.OPEN_SETTINGS, SetupStep.ADD_FOLDER -> JBColor.RED
            SetupStep.COLLECT_KNOWLEDGE, SetupStep.REVIEW_DRAFTS -> UIUtil.getLabelForeground()
            else -> UIUtil.getContextHelpForeground()
        }
        setupButton.text = when (step) {
            SetupStep.CONNECT_APP -> I18n.message("app.connect")
            SetupStep.OPEN_SETTINGS -> I18n.message("setup.settings")
            SetupStep.ADD_FOLDER -> I18n.message("scope.add")
            SetupStep.COLLECT_KNOWLEDGE -> I18n.message("knowledge.collect")
            SetupStep.REVIEW_DRAFTS -> I18n.message("knowledge.review")
            SetupStep.OPEN_KNOWLEDGE -> I18n.message("knowledge.open")
            SetupStep.NONE -> ""
        }
        setupButton.isVisible = step != SetupStep.NONE
        setupButton.putClientProperty(SETUP_STEP, step)
        scopeChange.isVisible = Setup.canChooseScope(link, scope)
        newTaskButton.isVisible = link == Link.OK && scope is Scope.Bound
        val idle = link == Link.NO_TOKEN || link == Link.REJECTED || link == Link.UNREACHABLE || scope == Scope.Unbound
        onSide(SideState(if (link == Link.OK) lessons else emptyList(), known.takeIf { link == Link.OK }, link == Link.OK && scope is Scope.Bound,
            planning.takeIf { link == Link.OK && scope == planningScope } ?: PlanningState.Unknown, (scope as? Scope.Bound)?.project?.id?.takeIf { link == Link.OK },
            hint = text.takeIf { idle }, everyProject = link == Link.OK && scope == Scope.All, choose = scopeChange.isVisible && scope !is Scope.Bound))
    }

    /** EDT: «Змінити…» of a side tab. */
    override fun chooseProject(anchor: javax.swing.JComponent) = ScopeChooser.show(project, anchor)

    /**
     * EDT: «Нова задача» in the bound project: reads the schemes, asks the user, creates the draft and, when the user
     * wants it, starts the planner. The task opens in its tab also when only the planning failed (the draft exists).
     */
    fun newTask(type: String = "code", title: String = "", goal: String = "") {
        val bound = ProjectScopes.getInstance(project).current(uiConn) as? Scope.Bound ?: return
        val conn = uiConn
        newTaskButton.isEnabled = false
        ApplicationManager.getApplication().executeOnPooledThread {
            val loaded = try {
                val c = CollectiveConnection.read()
                val schemes = try {
                    CollectiveApi(c.url, c.token).schemes()
                } catch (e: CollectiveApiException) {
                    // a server before the schemes API: the task still gets the scheme of its type
                    if (e.status == 404) WorkSchemes(emptyList(), emptyList()) else throw e
                }
                Result.success(c to schemes)
            } catch (e: CredentialReadFailed) {
                Result.failure(IllegalStateException(I18n.message("error.token_read", e.message)))
            } catch (e: CollectiveApiException) {
                Result.failure(e)
            } catch (e: RuntimeException) {
                Result.failure(IllegalStateException(I18n.message("error.unexpected_with", e.javaClass.simpleName)))
            }
            ui {
                newTaskButton.isEnabled = true
                val (c, schemes) = loaded.getOrElse {
                    actionStatus.error(it.message ?: I18n.message("error.unexpected"))
                    renderAction()
                    return@ui
                }
                if (c.gen != conn || conn != uiConn) return@ui
                val dialog = NewTaskDialog(project, c, schemes, type, title, goal)
                if (dialog.showAndGet()) createTask(conn, bound.project.slug, dialog.result())
            }
        }
    }

    private fun createTask(conn: Long, slug: String, task: NewTask) {
        var created: TaskCard? = null
        newTaskButton.isEnabled = false
        runAction(conn, I18n.message("task.created", task.title.trim()), onFinish = {
            newTaskButton.isEnabled = true
            created?.let { card ->
                val current = (0 until pickerModel.size).map { pickerModel.getElementAt(it) }
                setPickerEntries(listOf(card.summary) + current.filter { it.id != card.id })
                picker.selectedIndex = 0
                TaskTabs.open(project, card.id, card.title)
            }
        }) { s ->
            s.ensure()
            val card = s.api.createTask(slug, task)
            created = card
            if (task.planNow) {
                s.ensure()
                s.api.decideTask(card.id, Decisions.PLAN, CollectiveApi.DEFAULT_REASON)
            }
        }
    }

    /** EDT: «Зібрати знання» — after the user agreed to a model session (it costs money), the documenter starts. */
    fun collectKnowledge() {
        val scope = ProjectScopes.getInstance(project).current(uiConn) as? Scope.Bound ?: return
        val ok = com.intellij.openapi.ui.Messages.showOkCancelDialog(
            project, DialogText.plain(I18n.message("knowledge.collect_confirm", scope.project.name)), I18n.message("knowledge.collect"),
            I18n.message("knowledge.collect"), com.intellij.openapi.ui.Messages.getCancelButton(), null,
        ) == com.intellij.openapi.ui.Messages.OK
        if (!ok) return
        val conn = uiConn
        setupButton.isEnabled = false
        ApplicationManager.getApplication().executeOnPooledThread {
            // every exit gives the button back: a stale connection too (review of PR #8)
            var stale = false
            val failure = try {
                val c = CollectiveConnection.read()
                if (c.gen != conn) {
                    stale = true
                    null
                } else {
                    CollectiveApi(c.url, c.token).collectKnowledge(scope.project.id)
                    null
                }
            } catch (e: CollectiveApiException) {
                e.message
            } catch (e: CredentialReadFailed) {
                I18n.message("error.token_read", e.message)
            } catch (e: RuntimeException) {
                I18n.message("error.unexpected_with", e.javaClass.simpleName)
            }
            KnowledgeState.getInstance(project).invalidate()
            ui {
                setupButton.isEnabled = true
                if (stale) return@ui
                if (failure != null) {
                    actionStatus.error(failure)
                    renderAction()
                } else if (uiConn == conn) {
                    knowledge = knowledge?.copy(state = "collecting", failed = false)
                        ?: Knowledge(scope.project.id, "collecting", emptyList(), emptyList(), false)
                    renderScope()
                }
                pollNow()
            }
        }
    }

    /** EDT: the drafts (to approve) or the approved documents of the bound project, as Markdown files in the editor. */
    private fun openKnowledge(drafts: Boolean) {
        knowledge?.let { openDocuments(if (drafts) it.drafts else it.active) }
    }

    /** EDT: opens one description of the bound project, as it was loaded. */
    fun openDocument(doc: KnowledgeDoc) = openDocuments(listOf(doc))

    private fun openDocuments(docs: List<KnowledgeDoc>) {
        val scope = ProjectScopes.getInstance(project).current(uiConn) as? Scope.Bound ?: return
        val k = knowledge?.takeIf { it.projectId == scope.project.id } ?: return
        val conn = uiConn
        ApplicationManager.getApplication().executeOnPooledThread {
            val url = try {
                CollectiveConnection.read().takeIf { it.gen == conn }?.url
            } catch (_: RuntimeException) {
                null
            } ?: return@executeOnPooledThread
            ui {
                if (uiConn == conn) KnowledgeFiles.open(project, url, k.projectId, scope.project.name, docs)
            }
        }
    }

    private fun onSetup() {
        when (setupButton.getClientProperty(SETUP_STEP) as? SetupStep) {
            SetupStep.CONNECT_APP -> {
                setupButton.isEnabled = false
                ApplicationManager.getApplication().executeOnPooledThread {
                    val failure = try {
                        val found = DesktopLink.discover() ?: throw IllegalStateException(I18n.message("setup.app_gone"))
                        DesktopLink.connect(found)
                        null
                    } catch (e: RuntimeException) {
                        e.message ?: e.javaClass.simpleName
                    }
                    ui {
                        setupButton.isEnabled = true
                        if (failure != null) {
                            actionStatus.error(I18n.message("app.connect_failed", failure))
                            renderAction()
                        }
                        pollNow()
                    }
                }
            }
            SetupStep.OPEN_SETTINGS ->
                com.intellij.openapi.options.ShowSettingsUtil.getInstance().showSettingsDialog(project, CollectiveConfigurable::class.java)
            SetupStep.ADD_FOLDER -> ScopeChooser.addFolder(project)
            SetupStep.COLLECT_KNOWLEDGE -> collectKnowledge()
            SetupStep.REVIEW_DRAFTS -> openKnowledge(drafts = true)
            SetupStep.OPEN_KNOWLEDGE -> openKnowledge(drafts = false)
            else -> {}
        }
    }

    private fun renderAction() {
        val result = actionStatus.current
        actionRow.isVisible = result != null
        actionLine.text = result?.text ?: ""
        actionLine.foreground = if (result?.error == true) JBColor.RED else UIUtil.getLabelForeground()
        actionRow.revalidate()
        actionRow.repaint()
    }

    /** Rebuilds the picker only when the entries changed; keeps the selection and an open popup. */
    private fun setPickerEntries(entries: List<TaskSummary>) {
        val current = (0 until pickerModel.size).map { pickerModel.getElementAt(it) }
        if (!ViewChanges.pickerChanged(current, entries)) return
        val keep = selectedTaskId
        val popup = picker.isPopupVisible
        updatingPicker = true
        try {
            pickerModel.removeAllElements()
            entries.forEach(pickerModel::addElement)
            val idx = entries.indexOfFirst { it.id == keep }
            picker.selectedIndex = if (idx >= 0) idx else if (entries.isNotEmpty()) 0 else -1
        } finally {
            updatingPicker = false
        }
        if (popup && picker.isShowing && !picker.isPopupVisible) picker.showPopup()
        onSelectionChanged()
    }

    /**
     * The selected card is newer than the task list: its picker entry takes the title and the status of the card.
     * The summary is kept for the shared task list snapshot too, so a reopened window shows it ([showLastTaskList]).
     */
    private fun updatePickerEntry(card: TaskCard) {
        pickerOverrides.record(poller.lastTaskList, card.id, card.title, card.status)
        val current = (0 until pickerModel.size).map { pickerModel.getElementAt(it) }
        setPickerEntries(PickerOverrides.patch(current, card.id, card.title, card.status))
    }

    private fun onSelectionChanged() {
        val id = (picker.selectedItem as? TaskSummary)?.id
        val previous = selectedTaskId
        if (id == previous) return
        // The message draft belongs to its task: store it and show the draft of the new task.
        val draft = messageField.text
        if (previous != null && draft.isNotEmpty()) drafts[previous] = draft else if (previous != null) drafts -= previous
        messageField.text = id?.let { drafts.remove(it) } ?: ""
        val locked = id != null && id in messagesInFlight
        messageField.isEnabled = !locked
        sendButton.isEnabled = !locked
        // A new generation resets the feed cursor once and drops poll results of earlier selections.
        selection = Selection(id, selection.gen + 1, uiConn)
        feedLines.clear()
        renderFeed()
        showCard(null)
        // The card and feed work of the previous selection is cancelled, so the new one starts at once.
        feedJob?.cancel(true)
        selectedJob?.cancel(true)
        pollNow()
    }

    /**
     * Shows [card]: compares its model with the shown model and rebuilds only the changed parts. The focused
     * component gets the focus back when its part was rebuilt (the component itself is reused).
     */
    private fun showCard(card: TaskCard?) {
        currentCard = card
        val next = CardViews.of(card, decisionsInFlight, answersInFlight)
        val parts = CardViews.changed(shownView, next)
        if (parts.isEmpty()) return
        shownView = next
        val focus = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
        if (next.header == null) {
            answerFields.clear()
            answerButtons.clear()
            questionPanes.clear()
            decisionButtons.clear()
        }
        if (CardPart.HEADER in parts) renderHeader(next.header)
        if (CardPart.DECISIONS in parts) renderDecisions(next)
        if (CardPart.NODES in parts) renderNodes(next)
        if (CardPart.QUESTIONS in parts) renderQuestions(next)
        decisionButtons.keys.retainAll((next.decisions + next.nodes.flatMap { it.decisions }).map(::buttonKey).toSet())
        restoreFocus(focus)
    }

    private fun renderHeader(h: HeaderView?) {
        header.text = if (h == null) I18n.message("panel.pick_task") else "<html><b>" + PathLinks.escape(h.title) + "</b><br>" +
            I18n.message("panel.header", colored(h.status), PathLinks.escape(h.spend)) + "</html>"
    }

    private fun colored(status: String): String = PathLinks.escape(StatusText.of(status)).let { s ->
        Tone.of(status)?.let { "<font color=\"#${com.intellij.ui.ColorUtil.toHex(it.color)}\">$s</font>" } ?: s
    }

    private fun renderDecisions(view: CardView) {
        decisionsPanel.removeAll()
        if (view.planWaits) decisionsPanel.add(viewPlan)
        view.decisions.forEach { decisionsPanel.add(decisionButton(it)) }
        planNote.text = view.decisions.firstNotNullOfOrNull { it.why } ?: ""
        planNote.isVisible = planNote.text.isNotEmpty()
        refresh(decisionsPanel)
    }

    private fun renderNodes(view: CardView) {
        nodesPanel.removeAll()
        if (view.header != null) {
            nodesPanel.add(JBLabel(view.nodesTitle ?: ""))
            for (node in view.nodes) {
                val row = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0))
                row.add(JBLabel(node.text).apply { node.tone?.let { foreground = it.color } })
                node.decisions.forEach { row.add(decisionButton(it)) }
                nodesPanel.add(row)
            }
        }
        refresh(nodesPanel)
    }

    private fun renderQuestions(view: CardView) {
        questionsPanel.removeAll()
        val openIds = view.questions.map { it.id }.toSet()
        answerFields.keys.retainAll(openIds)
        answerButtons.keys.retainAll(openIds)
        questionPanes.keys.retainAll(openIds)
        if (view.questions.isNotEmpty()) questionsPanel.add(JBLabel(I18n.message("panel.questions", view.questions.size)))
        for (q in view.questions) {
            val html = "<html><body><i>" + PathLinks.escape(q.askedBy) + ":</i> " +
                PathLinks.toHtml(q.body, ::projectFileExists) + "</body></html>"
            val text = questionPanes.getOrPut(q.id) { htmlPane() }
            if (text.getClientProperty(HTML_KEY) != html) {
                text.text = html
                text.putClientProperty(HTML_KEY, html)
            }
            val field = answerFields.getOrPut(q.id) { JBTextField().apply { emptyText.text = I18n.message("panel.answer_hint") } }
            val send = answerButtons.getOrPut(q.id) {
                JButton(I18n.message("panel.answer")).apply {
                    addActionListener { currentCard?.openQuestions?.firstOrNull { it.id == q.id }?.let { answer(it, field) } }
                }
            }
            send.isEnabled = q.sendEnabled
            val row = JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
                add(field, BorderLayout.CENTER)
                add(send, BorderLayout.EAST)
            }
            questionsPanel.add(text)
            questionsPanel.add(row)
        }
        refresh(questionsPanel)
    }

    private fun buttonKey(d: DecisionView) = d.key + "|" + d.decision

    /** The reused button of [d]; the click reads the current card, so a reused button never acts on old data. */
    private fun decisionButton(d: DecisionView): JButton {
        val b = decisionButtons.getOrPut(buttonKey(d)) {
            JButton(Decisions.label(d.decision)).apply { addActionListener { onDecisionClick(d.key, d.decision) } }
        }
        b.isEnabled = d.enabled
        b.toolTipText = d.why?.let(DialogText::plain)
        return b
    }

    private fun onDecisionClick(key: String, decision: String) {
        val card = currentCard ?: return
        if (key == taskKey(card.id)) {
            decideTask(card, decision)
        } else {
            card.nodes.firstOrNull { nodeKey(it.id) == key }?.let { decideNode(card.id, it, decision) }
        }
    }

    private fun refresh(p: JPanel) {
        p.revalidate()
        p.repaint()
    }

    /** Gives the focus back to [focus] when a rebuild of its part removed it and added it again. */
    private fun restoreFocus(focus: Component?) {
        if (focus == null || !SwingUtilities.isDescendingFrom(focus, this)) return
        if (focus.isShowing && !focus.hasFocus()) focus.requestFocusInWindow()
    }

    private fun appendFeed(events: List<FeedEvent>) {
        if (events.isEmpty()) return
        events.forEach {
            feedLines.addLast(FeedFormat.lineHtml(it, exists = ::projectFileExists))
            feedNextSeq++
        }
        while (feedLines.size > MAX_FEED_LINES) feedLines.removeFirst()
        renderFeed()
    }

    private fun feedLineId(seq: Long) = "kolektyv-feed-$seq"

    /**
     * Newest event at the bottom. The view stays at the bottom only when it was at the bottom before the update.
     * Otherwise the event at the top of the view keeps its place: the trim of older lines does not move it. When that
     * event was trimmed, the view keeps its pixel offset.
     */
    private fun renderFeed() {
        val bar = feedScroll.verticalScrollBar
        val stick = ViewChanges.atBottom(bar.value, bar.visibleAmount, bar.maximum)
        val keep = bar.value
        val anchor = if (stick) null else topFeedLine(keep)
        val firstSeq = feedNextSeq - feedLines.size
        feedPane.text = "<html><body>" + feedLines.withIndex().joinToString("") { (i, line) ->
            "<div id=\"" + feedLineId(firstSeq + i) + "\">" + line + "</div>"
        } + "</body></html>"
        // The layout of the new text completes later: set the position after it.
        SwingUtilities.invokeLater {
            bar.value = if (stick) bar.maximum else anchor?.let { (id, delta) -> feedLineY(id)?.plus(delta) } ?: keep
        }
    }

    /** The id of the feed line at the view position [y] and the distance of [y] from the top of that line. */
    private fun topFeedLine(y: Int): Pair<String, Int>? {
        val doc = feedPane.document as? HTMLDocument ?: return null
        val pos = feedPane.viewToModel2D(Point(0, y))
        if (pos < 0) return null
        var e = doc.getCharacterElement(pos)
        while (e != null) {
            val id = e.attributes.getAttribute(HTML.Attribute.ID) as? String
            if (id != null) {
                val top = feedLineY(id) ?: return null
                return id to (y - top)
            }
            e = e.parentElement
        }
        return null
    }

    /** The view position of the top of the feed line [id]; null when the feed has no such line. */
    private fun feedLineY(id: String): Int? {
        val doc = feedPane.document as? HTMLDocument ?: return null
        val element = doc.getElement(id) ?: return null
        return feedPane.modelToView2D(element.startOffset)?.y?.toInt()
    }

    private fun htmlPane(): JEditorPane = JEditorPane().apply {
        contentType = "text/html"
        isEditable = false
        isOpaque = false
        putClientProperty(JEditorPane.HONOR_DISPLAY_PROPERTIES, true)
        font = UIUtil.getLabelFont()
        addHyperlinkListener { e ->
            if (e.eventType == HyperlinkEvent.EventType.ACTIVATED) {
                PathLinks.parseHref(e.description)?.let { (path, line) -> openFile(path, line) }
            }
        }
    }

    /** Opens a project-relative path at [line]; does nothing visible except a status text when the file is absent. */
    private fun openFile(relative: String, line: Int?) {
        if (!ProjectFiles.open(project, relative, line)) statusLine.text = I18n.message("panel.no_file", relative)
    }

    /** For [PathLinks.find]: true when [relative] is an existing file of the project (root-level file links). */
    private fun projectFileExists(relative: String): Boolean = ProjectFiles.exists(project, relative)

    // ---- actions ----

    /** The plan to read before the decision: the tab of the task, or a page where the IDE has no such tab. */
    private fun openPlan(card: TaskCard) =
        if (TaskTabs.available()) TaskTabs.open(project, card.id, card.title) else StructurePages.open(project, PlanPage.page(card))

    private fun taskKey(id: String) = CardViews.taskKey(id)
    private fun nodeKey(id: String) = CardViews.nodeKey(id)

    /** The decision is no longer valid for the current server state (another client decided meanwhile). */
    private fun staleDecision(): Nothing =
        throw CollectiveApiException(409, "stale_decision", I18n.message("error.stale_decision"))

    /** After Yes, reloads the task card and sends [decision] only when the task status still allows it. */
    private fun decideTask(card: TaskCard, decision: String) {
        val key = taskKey(card.id)
        if (key in decisionsInFlight) return
        // The decision belongs to the connection of the click, also through the dialog, the check and the POST.
        val conn = uiConn
        Decisions.refusal(decision, card)?.let {
            actionStatus.error(it)
            return renderAction()
        }
        val reason = DecisionDialog.ask(project, decision, Decisions.taskQuestion(decision, card), reasonDrafts, key) ?: return
        runDecision(conn, key) { s ->
            val now = s.api.task(card.id)
            if (decision !in Decisions.forTask(now.status)) staleDecision()
            Decisions.refusal(decision, now)?.let { throw CollectiveApiException(409, "plan_critic_pending", it) }
            s.ensure()
            // the plan of the card that the user read, not of the one read just now: the server compares
            s.api.decideTask(card.id, decision, reason, card.planRev)
        }
    }

    /** After Yes, reloads the task card and sends [decision] only when the node status still allows it. */
    private fun decideNode(taskId: String, node: NodeInfo, decision: String) {
        val key = nodeKey(node.id)
        if (key in decisionsInFlight) return
        val conn = uiConn
        val reason = DecisionDialog.ask(project, decision, Decisions.nodeQuestion(decision, node), reasonDrafts, key) ?: return
        runDecision(conn, key) { s ->
            val fresh = s.api.task(taskId).nodes.firstOrNull { it.id == node.id } ?: staleDecision()
            if (decision !in Decisions.forNode(fresh.status)) staleDecision()
            s.ensure()
            // the node of the card that the user read, not `fresh`: the server compares
            s.api.decideNode(node, decision, reason)
        }
    }

    /**
     * Locks the decision buttons of [key] until the request completes, also after an error. Does nothing when the
     * connection changed since the click ([conn]): the card of the click belongs to the old connection.
     */
    private fun runDecision(conn: Long, key: String, call: (ActionScope) -> Unit) {
        if (conn != uiConn || !connections.isCurrent(conn)) return
        if (!decisionsInFlight.add(key)) return
        rerenderCard()
        runAction(conn, I18n.message("done.decision"), onSuccess = { reasonDrafts -= key }, onFinish = {
            decisionsInFlight -= key
            rerenderCard()
        }, call = call)
    }

    /** Renders the same card again, so the button states follow the in-flight sets (only changed parts). */
    private fun rerenderCard() {
        showCard(currentCard)
    }

    /** Ignores clicks while the answer to [q] is in flight; the field and the button stay disabled until the result. */
    private fun answer(q: Question, field: JBTextField) {
        if (q.id in answersInFlight) return
        val text = field.text.trim()
        if (text.isEmpty()) return
        val conn = uiConn
        answersInFlight += q.id
        field.isEnabled = false
        answerButtons[q.id]?.isEnabled = false
        runAction(
            conn,
            I18n.message("done.answer"),
            onSuccess = { field.text = "" },
            onFinish = {
                answersInFlight -= q.id
                field.isEnabled = true
                answerButtons[q.id]?.isEnabled = true
            },
        ) { it.api.answer(q.id, text) }
    }

    /**
     * Sends the draft of the selected task. Ignores clicks and Enter while a message of that task is in flight; the
     * field and the button stay disabled for that task until the result. The result changes only the draft of the
     * task that started the request, also when another task is selected meanwhile.
     */
    private fun sendMessage() {
        val taskId = selectedTaskId ?: return
        if (taskId in messagesInFlight) return
        val draft = messageField.text
        val text = draft.trim()
        if (text.isEmpty()) return
        val conn = uiConn
        messagesInFlight += taskId
        messageField.isEnabled = false
        sendButton.isEnabled = false
        runAction(
            conn,
            I18n.message("done.message"),
            onSuccess = {
                if (selectedTaskId == taskId) messageField.text = "" else if (drafts[taskId] == draft) drafts -= taskId
            },
            onFinish = {
                messagesInFlight -= taskId
                if (selectedTaskId == taskId) {
                    messageField.isEnabled = true
                    sendButton.isEnabled = true
                }
            },
        ) { it.api.sendMessage(taskId, text) }
    }

    /** Marker of an action that was dropped because the connection changed after the action started. */
    private object StaleConnection

    /** Thrown by [ActionScope.ensure] on an action thread when the connection changed since the click. */
    private class ConnectionChanged : RuntimeException(null, null, false, false)

    /** API of one action, bound to the connection generation [conn] of the click. */
    private inner class ActionScope(val api: CollectiveApi, private val conn: Long) {
        /** Call before each further request of the action (for example the POST after a check GET). */
        fun ensure() {
            if (readConnection().gen != conn) throw ConnectionChanged()
        }
    }

    /**
     * Runs [call] off the EDT, then shows the result in the action line (not in the polling status) and polls the
     * selected task at once. [onFinish] runs on the EDT after the result, on success and on error. The action
     * belongs to the connection generation [conn] of the click: when the URL or the token changed meanwhile, no
     * further request is sent and the result (with [onFinish]) is dropped — [resetConnection] already cleared the
     * in-flight locks.
     */
    private fun runAction(
        conn: Long,
        /** Said after a success; null — the result speaks for itself (a page opens). */
        done: String?,
        onSuccess: () -> Unit = {},
        onFinish: () -> Unit = {},
        call: (ActionScope) -> Unit,
    ) {
        // Result ID of this action: only the newest started action publishes to the action line.
        val resultId = ++actionSeq
        actionStatus.start()
        renderAction()
        ApplicationManager.getApplication().executeOnPooledThread {
            // The server URL of the action's connection; the EDT drops the result when the settings URL changed.
            var url: String? = null
            val outcome: Any? = try {
                val c = readConnection()
                url = c.url
                if (c.gen != conn) {
                    StaleConnection
                } else {
                    val failure = try {
                        call(ActionScope(CollectiveApi(c.url, c.token), conn))
                        null
                    } catch (e: CollectiveApiException) {
                        e.message
                    }
                    // A settings change while the request was in flight drops the result (see [stillCurrent]).
                    if (stillCurrent(c)) failure else StaleConnection
                }
            } catch (e: ConnectionChanged) {
                StaleConnection
            } catch (e: CollectiveApiException) {
                e.message
            } catch (e: RuntimeException) {
                I18n.message("error.unexpected")
            }
            ui {
                if (outcome === StaleConnection || conn != uiConn || !connections.isCurrent(conn)) return@ui
                if (url != null && CollectiveSettings.getInstance().serverUrl != url) return@ui
                // Cleanup of each completed action of the current connection, also of an older action.
                onFinish()
                if (outcome == null) onSuccess()
                if (resultId == actionSeq) {
                    if (outcome != null) actionStatus.error(outcome.toString()) else if (done != null) actionStatus.success(done)
                    renderAction()
                }
                pollNow()
            }
        }
    }

    companion object {
        const val NOTIFICATION_GROUP = "Kolektyv"
        private const val MAX_PAGES_PER_TICK = 10
        private const val MAX_FEED_LINES = 1000
        private const val HTML_KEY = "kolektyv.html"
        private const val SETUP_STEP = "kolektyv.setup"
    }
}

/** Pure lower bound of the polling `GET /api/v1/status`: at most once per [PollIntervals.STATUS_MS]. */
object StatusGate {
    /**
     * Milliseconds to wait at [now] before the next status request; [lastAt] is the start of the previous one
     * (null: none yet for this connection). A clock that went back ([now] < [lastAt]) gives no wait.
     */
    fun waitMs(lastAt: Long?, now: Long): Long {
        if (lastAt == null || now < lastAt) return 0
        return maxOf(0L, PollIntervals.STATUS_MS - (now - lastAt))
    }
}

/**
 * Pure store of the card summaries (title and status) that the panel accepted after the task list snapshot
 * [source]. A newer snapshot (another object) drops them: its entries are newer than the old cards.
 */
class PickerOverrides {
    private var source: Any? = null
    private val byId = LinkedHashMap<String, Pair<String, String>>()

    /** Records the summary of the card [id] for the snapshot [source]. */
    fun record(source: Any?, id: String, title: String, status: String) {
        if (source !== this.source) {
            byId.clear()
            this.source = source
        }
        byId[id] = title to status
    }

    /** Returns [entries] of the snapshot [source] with the recorded summaries; another snapshot gets no change. */
    fun apply(source: Any?, entries: List<TaskSummary>): List<TaskSummary> {
        if (source !== this.source) {
            byId.clear()
            this.source = source
            return entries
        }
        var next = entries
        for ((id, s) in byId) next = patch(next, id, s.first, s.second)
        return next
    }

    companion object {
        /** [entries] with the title and the status of the entry [id] replaced. */
        fun patch(entries: List<TaskSummary>, id: String, title: String, status: String): List<TaskSummary> =
            entries.map { if (it.id == id) it.copy(title = title, status = status) else it }
    }
}
