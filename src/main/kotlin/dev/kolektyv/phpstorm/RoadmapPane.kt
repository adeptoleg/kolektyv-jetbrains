package dev.kolektyv.phpstorm

import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.JBMenuItem
import com.intellij.openapi.ui.JBPopupMenu
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.AncestorListenerAdapter
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.datatransfer.StringSelection
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.Timer
import javax.swing.event.AncestorEvent
import javax.swing.event.DocumentEvent

/** What the tab needs from the window ([CollectivePanel]): the plan of the bound project, one action with it, and the tasks. EDT. */
interface RoadmapHost {
    /** [done] gets the project id of the answer. */
    fun loadRoadmap(done: (String, RoadmapState) -> Unit)

    /** Looks for [query] in the approved plan; [done] gets the project id of the answer. */
    fun searchRoadmap(query: String, done: (String, RoadmapFound) -> Unit)

    /** [done] always comes: the failure, or null. */
    fun changeRoadmap(projectId: String, call: (CollectiveApi, String) -> Unit, done: (String?) -> Unit)

    fun openTask(task: TaskRef)

    fun openStep(task: TaskRef, stepId: String)

    /** Starts the planning, pauses or resumes a task, after a confirmation. */
    fun decideTask(task: TaskRef, decision: String)

    fun chooseProject(anchor: JComponent)
}

/** The questions of the tab to the user; every one is modal except [page]. EDT. */
interface RoadmapDialogs {
    fun form(was: RoadmapItem?, form: RoadmapForm, parents: List<Pair<Int, RoadmapItem>>): RoadmapForm?

    /** Why the item is removed or the proposal is rejected; null — cancelled. An [optional] answer can be empty. */
    fun reason(text: String, title: String, optional: Boolean): String?

    fun confirm(text: String, title: String): Boolean

    /** [question] under the whole [text], which the user can scroll to its end before the answer. */
    fun approve(question: String, text: String): Boolean

    fun error(text: String)

    fun page(page: Page)

    /** The page of a proposal with its decision above the text. */
    fun offer(page: Page, offer: ProposalPage)
}

private class IdeRoadmapDialogs(private val project: Project) : RoadmapDialogs {
    override fun form(was: RoadmapItem?, form: RoadmapForm, parents: List<Pair<Int, RoadmapItem>>) = RoadmapDialog.ask(project, was, form, parents)

    override fun reason(text: String, title: String, optional: Boolean): String? = Messages.showInputDialog(project, DialogText.plain(text), title, null, "",
        object : com.intellij.openapi.ui.InputValidator {
            override fun checkInput(s: String?) = (s?.trim()?.length ?: 0) in (if (optional) 0..500 else 3..600)
            override fun canClose(s: String?) = checkInput(s)
        })?.trim()

    override fun confirm(text: String, title: String) =
        Messages.showOkCancelDialog(project, DialogText.plain(text), title, Messages.getOkButton(), Messages.getCancelButton(), null) == Messages.OK

    override fun approve(question: String, text: String) = ApproveDialog(project, question, text).showAndGet()

    override fun error(text: String) = Messages.showErrorDialog(project, DialogText.plain(text), I18n.message("product.name"))

    override fun page(page: Page) = StructurePages.open(project, page)

    override fun offer(page: Page, offer: ProposalPage) = StructurePages.open(project, page, offer)
}

/**
 * The tab «Planning»: what waits for the user, the development plan of the bound project (the draft first) with the tasks
 * of its items, and the other tasks. The buttons follow the selected line: the collection («Synchronize»), the changes of
 * the plan, the decision about a draft or a proposal, a new task under an item; start, pause or resume a task. [onTitle]
 * gets how many drafts and proposals wait.
 */
class RoadmapPane(
    project: Project,
    private val panel: RoadmapHost,
    private val dialogs: RoadmapDialogs = IdeRoadmapDialogs(project),
    private val onTitle: (Int) -> Unit,
) : JPanel(BorderLayout()) {
    /** The plan that the user looked at before a dialog: a change goes only to it. */
    private class Seen(val turn: Int, val projectId: String, val version: Int)

    /** What the user typed about [was] (null — a new item). */
    private class Typed(val was: RoadmapItem?, val form: RoadmapForm)

    /** Grows with each [bind]: an answer or a dialog of an earlier binding does nothing here. */
    private var turn = 0
    /** A refused change: the form comes back with the next answer about the plan, whichever request brings it. */
    private var refused: Typed? = null
    /** The action is done and the plan is being read again: the next answer ends [busy]. */
    private var settling = false
    private var projectId: String? = null
    private var state = RoadmapState()
    private var side = SideState(emptyList(), null)
    private var picked: RoadmapTarget? = null
    /** An action is on its way: no second one. */
    private var busy = false
    /** Proposals whose decision is on its way, from the tab or from a page: the other place sends nothing until the answer. */
    private val deciding = mutableSetOf<String>()
    /** Only the newest request is shown. */
    private var asked = 0
    private var ticks = 0
    /** A chosen filter or another project: the next plan that shows opens the way to the items that fit. */
    private var reveal = true

    private val note = JBLabel().apply { putClientProperty("html.disable", true); border = JBUI.Borders.empty(2, 6) }
    private val sync = JButton(I18n.message("roadmap.sync")).apply { addActionListener { syncMenu() } }
    private val approve = JButton(I18n.message("knowledge.promote")).apply { addActionListener { decide("promote") } }
    private val reject = JButton(I18n.message("knowledge.reject")).apply { addActionListener { decide("reject") } }
    /** The way to the proposals while none is selected: the decision stands above the page that it opens. */
    private val offers = JButton(I18n.message("roadmap.proposals")).apply { addActionListener { offersMenu() } }
    private val add = JButton(I18n.message("roadmap.add")).apply { addActionListener { edit(null, RoadmapForm(parent = selected()?.key)) } }
    private val change = JButton(I18n.message("roadmap.edit")).apply { addActionListener { selected()?.let { edit(it, RoadmapForm.of(it)) } } }
    private val mark = JButton().apply { addActionListener { selected()?.let { i -> i.suggest?.let { send(mapOf("op" to "update", "key" to i.key, "status" to it)) } } } }
    private val task = JButton(I18n.message("task.new")).apply { addActionListener { selected()?.let(::createTask) } }
    private val remove = JButton(I18n.message("roadmap.remove")).apply { addActionListener { selected()?.let(::askRemove) } }
    /** Start the planning, pause or resume the task of the selected line. */
    private val control = JButton().apply { addActionListener { work()?.let { t -> Decisions.fromTree(t.status)?.let { panel.decideTask(t, it) } } } }
    private val room = JButton(I18n.message("tab.open")).apply { addActionListener { work()?.let(panel::openTask) } }
    private val choose = JButton(I18n.message("scope.change")).apply { addActionListener { panel.chooseProject(this) } }
    internal val filter = ComboBox(RoadmapFilter.entries.toTypedArray()).apply {
        renderer = textListCellRenderer { it?.let { f -> I18n.message("roadmap.filter_${f.id}") } ?: "" }
        selectedItem = CollectiveSettings.getInstance().planFilter
        addActionListener {
            CollectiveSettings.getInstance().planFilter = shown()
            reveal = true
            render()
        }
    }
    /** The order and the filters by what the server knows about the items; an older server does not tell it. */
    internal val order = FactChoice(PlanOrder.entries, CollectiveSettings.getInstance().planOrder) { CollectiveSettings.getInstance().planOrder = it }
    internal val benefit = FactChoice(PlanBenefit.entries, CollectiveSettings.getInstance().planBenefit) { CollectiveSettings.getInstance().planBenefit = it }
    internal val period = FactChoice(PlanPeriod.entries, CollectiveSettings.getInstance().planPeriod) { CollectiveSettings.getInstance().planPeriod = it }
    private val reset = JButton(I18n.message("roadmap.filter_reset")).apply { addActionListener { resetFilters() } }
    /** Typing asks the server a moment after the last key. */
    internal val query = SearchTextField(false).apply {
        textEditor.emptyText.text = I18n.message("roadmap.find")
        textEditor.columns = 16
        addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                searched++   // an answer on its way is about the text that was
                typing.restart()
            }
        })
    }
    private val typing = Timer(TYPING_MS) { search() }.apply { isRepeats = false }
    private var found = RoadmapFound()
    /** Only the answer to the newest search is shown. */
    private var searched = 0
    private val link = JButton(I18n.message("roadmap.copy_link")).apply { addActionListener { copyLink() } }
    private val all = listOf(reset, choose, offers, sync, approve, reject, add, change, mark, task, remove, link, control, room)
    internal val tree = SideTree<RoadmapTarget>("", doubleClick = true, onSelect = { picked = it; buttons() }) {
        when (it) {
            is RoadmapTarget.Item -> dialogs.page(RoadmapRules.page(it.item))
            is RoadmapTarget.Now -> dialogs.page(PlanNowRules.page(it.work))
            is RoadmapTarget.Offer -> openOffer(it.proposal)
            is RoadmapTarget.Work -> if (it.task.step == null) panel.openTask(it.task) else panel.openStep(it.task, it.task.step)
        }
    }
    /** 10 s while a model collects the plan, else once a minute; only while the tab shows. */
    private val timer = Timer(TICK_MS) { if (state.map?.collecting == true || ++ticks % SLOW_TICKS == 0) load() }

    init {
        add(JPanel(BorderLayout()).apply {
            add(SetupRow.buttons(query, filter, benefit, period, order, *all.toTypedArray()), BorderLayout.CENTER)
            add(note, BorderLayout.SOUTH)
        }, BorderLayout.NORTH)
        add(tree, BorderLayout.CENTER)
        addAncestorListener(object : AncestorListenerAdapter() {
            override fun ancestorAdded(event: AncestorEvent) {
                timer.start()
                load()
            }

            override fun ancestorRemoved(event: AncestorEvent) = timer.stop()
        })
        render()
    }

    /** EDT: what the window knows now. Changed tasks can stand under the items of the plan too: it is read again. */
    fun update(s: SideState) {
        val tasksChanged = s.planning != side.planning
        side = s
        if (s.projectId != projectId) return bind(s.projectId)
        render()
        if (tasksChanged && isShowing) load()
    }

    /** EDT: the Collective project of this window; null — none, or no connection. */
    fun bind(id: String?) {
        if (id == projectId) return
        val lost = refused
        refused = null
        settling = false
        projectId = id
        turn++
        state = RoadmapState()
        query.text = ""
        typing.stop()
        searched++
        found = RoadmapFound()
        reveal = true
        busy = false
        asked++
        render()
        load()
        lost?.let(::rescue)
    }

    private fun shown(): RoadmapFilter = filter.selectedItem as? RoadmapFilter ?: RoadmapFilter.ALL

    private fun view() = RoadmapView(shown(), found.keys, state.map?.now.orEmpty(), order.value, benefit.value, period.value)

    /** The order stays: it hides nothing. */
    internal fun resetFilters() {
        filter.selectedItem = RoadmapFilter.ALL
        benefit.selectedItem = PlanBenefit.ANY
        period.selectedItem = PlanPeriod.ANY
    }

    /** The same line after the tree was built another way. */
    private fun same(a: RoadmapTarget, b: RoadmapTarget): Boolean = when {
        a is RoadmapTarget.Item && b is RoadmapTarget.Item -> a.item.key == b.item.key && a.draft == b.draft
        a is RoadmapTarget.Work && b is RoadmapTarget.Work -> a.task.id == b.task.id && a.task.step == b.task.step
        else -> false
    }

    /** Asks for what the field has now; an empty field shows the plan again. After a failure the plan shows without a search. */
    internal fun search() {
        val id = projectId ?: return
        val text = query.text.trim().take(MAX_QUERY)
        val request = ++searched
        fun show(f: RoadmapFound) {
            found = f
            reveal = true
            render()
        }
        if (text.isEmpty()) return show(RoadmapFound())
        panel.searchRoadmap(text) { of, answer ->
            if (of == id && projectId == id && request == searched) show(answer)
        }
    }

    private fun copyLink() {
        val id = projectId ?: return
        val t = picked as? RoadmapTarget.Item ?: return
        val draft = if (t.draft) state.map?.draft?.version else null
        CopyPasteManager.getInstance().setContents(StringSelection(RoadmapRules.link(CollectiveSettings.getInstance().serverUrl, id, t.item.key, draft)))
    }

    private fun offer(): PlanProposal? = (picked as? RoadmapTarget.Offer)?.proposal

    private fun work(): TaskRef? = (picked as? RoadmapTarget.Work)?.task

    /** The selected item of the approved plan: a draft is only read. */
    private fun selected(): RoadmapItem? = (picked as? RoadmapTarget.Item)?.takeIf { !it.draft }?.item

    internal fun load() {
        val id = projectId ?: return
        val request = ++asked
        panel.loadRoadmap { of, answer ->
            if (of != id || projectId != id || request != asked) return@loadRoadmap
            val seen = state.map?.active?.version
            val now = state.map?.now
            state = answer.after(state)
            if (shown() == RoadmapFilter.NOW && now != state.map?.now) reveal = true   // another item is in work: open the way to it
            // also while an answer is awaited: it is about the plan that was
            if (query.text.isNotBlank() && seen != state.map?.active?.version) search()
            if (settling) {
                settling = false
                busy = false
            }
            render()
            refused?.let {
                refused = null
                restore(it)
            }
        }
    }

    private fun render() {
        val m = state.map
        // «nothing waits» only after the server said so, not while the answer is awaited
        tree.empty(side.hint ?: if (side.planning is PlanningState.Known) I18n.message("planning.empty") else "")
        val facts = m?.active?.facts ?: true
        val searching = found.keys != null   // a search goes through the whole plan, in the chosen order
        order.allow(facts)
        benefit.allow(facts, !searching)
        period.allow(facts, !searching)
        filter.isEnabled = !searching
        listOf(filter, query, order, benefit, period).forEach { it.isVisible = m?.active != null }
        val selected = picked
        tree.show(RoadmapRules.planning(state, side.planning, side.everyProject, view()))
        // the line has another place now: another order, or its item moved
        if (picked == null && selected != null) tree.select { same(it, selected) }
        if (reveal && m?.active != null) {
            reveal = false
            view().let { v -> if (!v.everything || v.flat) tree.reveal { it is RoadmapTarget.Item && !it.draft && v.fits(it.item) } }
        }
        note.text = if (m?.collecting == true) I18n.message("roadmap.collecting", m.round) else found.error ?: if (facts) "" else I18n.message("roadmap.facts_old")
        note.isVisible = note.text.isNotEmpty()
        onTitle((if (m?.draft != null) 1 else 0) + (m?.proposals?.size ?: 0))
        buttons()
    }

    /** The buttons that the user sees now. */
    internal fun shownButtons(): List<String> = all.filter { it.isVisible && it.isEnabled }.map { it.text }

    private fun buttons() {
        val m = state.map
        val i = selected()
        reset.isVisible = m?.active != null && view().filters.isNotEmpty()
        sync.isVisible = m != null && RoadmapRules.modes(m).isNotEmpty()
        // the buttons are about the selected proposal, else about the draft
        val p = offer()
        reject.isVisible = p != null || (m?.draft != null && !m.collecting)
        approve.isVisible = reject.isVisible && p?.error == null
        offers.isVisible = p == null && !m?.proposals.isNullOrEmpty()
        add.isVisible = m != null
        change.isVisible = i != null
        mark.isVisible = i?.suggest != null
        i?.suggest?.let { mark.text = I18n.message("roadmap.mark", RoadmapRules.status(it)) }
        task.isVisible = i != null && RoadmapRules.canHaveTask(i)
        link.isVisible = picked is RoadmapTarget.Item
        remove.isVisible = i != null && i.items.isEmpty() && i.tasks.isEmpty()
        val decision = Decisions.fromTree(work()?.status)
        control.isVisible = decision != null
        decision?.let { control.text = Decisions.label(it) }
        room.isVisible = work() != null
        choose.isVisible = side.choose
        (all - setOf(reset, control, room, choose, link, offers)).forEach { it.isEnabled = !busy }
        if (p != null && p.id in deciding) listOf(approve, reject).forEach { it.isEnabled = false }
    }

    private fun syncMenu() {
        val m = state.map ?: return
        val menu = JBPopupMenu()
        RoadmapRules.modes(m).forEach { mode ->
            val text = when (mode) {
                "partial" -> I18n.message("roadmap.sync_new", (m.active?.collectedAt ?: "").take(10))
                "older" -> I18n.message("roadmap.sync_older") + if (m.unread > 0) " (${m.unread})" else ""
                else -> I18n.message("roadmap.sync_full")
            }
            menu.add(JBMenuItem(text).apply { addActionListener { collect(mode, text) } })
        }
        menu.show(sync, 0, sync.height)
    }

    private fun offersMenu() {
        state.map?.proposals?.singleOrNull()?.let { return openOffer(it) }
        offersChoice().show(offers, 0, offers.height)
    }

    /** Agents wrote these lines: Swing must not read one as HTML, so the property comes before the text. */
    internal fun offersChoice(): JBPopupMenu = JBPopupMenu().apply {
        state.map?.proposals.orEmpty().forEach { p ->
            add(JBMenuItem("").apply {
                putClientProperty("html.disable", true)
                text = PlanNowRules.headline(p)
                addActionListener { openOffer(p) }
            })
        }
    }

    /** The page lives longer than the selection, even longer than the project of this window: it keeps its own project and server. */
    private fun openOffer(p: PlanProposal) {
        val id = projectId ?: return
        val server = ServerOrigin.of(CollectiveSettings.getInstance().serverUrl)
        dialogs.offer(PlanNowRules.page(p), ProposalPage(p) { approved, done -> decidePage(id, server, p, approved, done) })
    }

    /** The user has the whole text on the page: an approval asks nothing more. It does not wait for another action of the tab. */
    private fun decidePage(id: String, server: String?, p: PlanProposal, approved: Boolean, done: () -> Unit) {
        if (p.id in deciding) return
        val note = if (approved) "" else rejection(p) ?: return
        if (id != projectId || server != ServerOrigin.of(CollectiveSettings.getInstance().serverUrl)) return dialogs.error(I18n.message("knowledge.other_server"))
        if (!deciding.add(p.id)) return
        buttons()
        panel.changeRoadmap(id, { api, of -> api.decideProposal(of, p.id, if (approved) "approve" else "reject", p.version, note) }) { failure ->
            deciding -= p.id
            if (failure == null) done() else dialogs.error(failure)
            load()
        }
    }

    /** What the user wrote about a rejection, maybe nothing; null — cancelled. */
    private fun rejection(p: PlanProposal): String? =
        dialogs.reason(I18n.message("roadmap.reject_proposal", PlanNowRules.headline(p)), I18n.message("roadmap.proposals"), true)

    private fun seen(): Seen? = projectId?.let { Seen(turn, it, state.map?.active?.version ?: 0) }

    internal fun collect(mode: String, title: String) {
        val from = seen() ?: return
        if (dialogs.confirm(I18n.message("roadmap.sync_confirm"), title)) act(from, { api, id -> api.collectRoadmap(id, mode) })
    }

    private fun decide(decision: String) {
        offer()?.let { return decide(it, decision == "promote") }
        val from = seen() ?: return
        val d = state.map?.draft ?: return
        val text = I18n.message(if (decision == "promote") "roadmap.confirm_approve" else "roadmap.confirm_reject", d.version)
        if (dialogs.confirm(text, I18n.message("roadmap.draft", d.version))) act(from, { api, id -> api.decideRoadmap(id, d.id, decision) })
    }

    /** An approval changes the plan at once: the question stands with the whole proposal. */
    private fun decide(p: PlanProposal, approved: Boolean) {
        val from = seen() ?: return
        if (p.id in deciding) return
        val note = if (approved) {
            if (!dialogs.approve(I18n.message("roadmap.confirm_proposal", PlanNowRules.headline(p)), PlanNowRules.text(p))) return
            ""
        } else {
            rejection(p) ?: return
        }
        // the page could decide while the question was open
        if (from.turn != turn || busy || !deciding.add(p.id)) return
        act(from, { api, id -> api.decideProposal(id, p.id, if (approved) "approve" else "reject", p.version, note) }, answered = { deciding -= p.id })
    }

    internal fun createTask(i: RoadmapItem) {
        val from = seen() ?: return
        if (!dialogs.confirm(I18n.message("roadmap.confirm_task", i.title), I18n.message("task.new"))) return
        var made: TaskRef? = null
        act(from, { api, id -> made = api.createRoadmapTask(id, i.key) }) { made?.let(panel::openTask) }
    }

    internal fun askRemove(i: RoadmapItem) {
        val from = seen() ?: return
        val why = dialogs.reason(I18n.message("roadmap.remove_reason", i.title), I18n.message("roadmap.remove"), false) ?: return
        change(from, mapOf("op" to "remove", "key" to i.key, "note" to why))
    }

    internal fun send(change: Map<String, Any>) {
        change(seen() ?: return, change)
    }

    private fun change(from: Seen, change: Map<String, Any>, typed: Typed? = null) =
        act(from, { api, id -> api.editRoadmap(id, from.version, listOf(change)) }, typed)

    internal fun edit(was: RoadmapItem?, form: RoadmapForm) {
        val from = seen() ?: return
        val typed = dialogs.form(was, form, RoadmapRules.parents(state.map?.active, was?.key)) ?: return
        change(from, RoadmapRules.change(was, typed) ?: return, Typed(was, typed))
    }

    /** The form again, with what the user typed over the plan as it is now. */
    private fun restore(t: Typed) {
        val now = t.was?.let { state.map?.active?.item(it.key) }
        when {
            t.was == null -> edit(null, t.form)
            now != null -> edit(now, RoadmapRules.rebase(t.was, t.form, now))
            else -> rescue(t)
        }
    }

    /** The item or the project of the form is gone: the text opens as a page to copy from. */
    private fun rescue(t: Typed) {
        dialogs.page(RoadmapRules.typed(t.form))
        dialogs.error(I18n.message("roadmap.not_saved"))
    }

    /**
     * Sends one action for the plan [from] that the user saw, says its failure and reads the plan again. [typed] is never
     * lost: after a failure the form comes back ([restore]), or the text opens as a page ([rescue]). [answered] runs after
     * every answer, also when the project of the window changed meanwhile.
     */
    private fun act(from: Seen, call: (CollectiveApi, String) -> Unit, typed: Typed? = null, answered: () -> Unit = {}, done: () -> Unit = {}) {
        if (from.turn != turn || busy) {
            typed?.let(::rescue)
            return
        }
        busy = true
        buttons()
        panel.changeRoadmap(from.projectId, call) { failure ->
            answered()
            // the dialog is modal, but the window lives on: the project may change while it is open
            if (failure != null && (from.turn == turn || typed != null)) dialogs.error(failure)
            if (from.turn != turn) {
                if (failure != null) typed?.let(::rescue)
                return@changeRoadmap
            }
            if (failure == null) done() else refused = typed
            settling = true
            load()
        }
    }

    /**
     * A list of choices, the first of which changes nothing. Where the server does not tell the facts, the list stands
     * closed on that first one and says why; what the user chose comes back with a newer server.
     */
    internal inner class FactChoice<T : PlanChoice>(private val choices: List<T>, start: T, keep: (T) -> Unit) : ComboBox<T>(DefaultComboBoxModel(java.util.Vector(choices))) {
        private var chosen = start
        private var allowed = true
        val value: T get() = if (allowed) chosen else choices.first()

        init {
            renderer = textListCellRenderer { it?.label ?: "" }
            selectedItem = start
            addActionListener {
                val now = choices.firstOrNull { it == selectedItem } ?: return@addActionListener
                if (now == value) return@addActionListener
                chosen = now
                keep(now)
                reveal = true
                render()
            }
        }

        fun allow(facts: Boolean, enabled: Boolean = true) {
            allowed = facts
            if (selectedItem != value) selectedItem = value
            isEnabled = facts && enabled
            toolTipText = if (facts) null else I18n.message("roadmap.facts_old")
        }
    }

    private companion object {
        const val TICK_MS = 10_000
        const val SLOW_TICKS = 6
        const val TYPING_MS = 300
        /** The server takes no longer one. */
        const val MAX_QUERY = 300
    }
}

/** The whole proposal, which scrolls, and the decision about it. */
internal class ApproveDialog(project: Project, private val question: String, private val text: String) : DialogWrapper(project, true) {
    init {
        title = I18n.message("roadmap.proposals")
        setOKButtonText(I18n.message("knowledge.promote"))
        init()
    }

    public override fun createCenterPanel(): JComponent = JPanel(BorderLayout(0, JBUI.scale(8))).apply {
        // no wrap, one width for every letter: the text has its own rows, each with the mark of a quote
        add(JBScrollPane(JBTextArea(text).apply {
            isEditable = false
            lineWrap = false
            font = com.intellij.util.ui.JBFont.create(java.awt.Font(java.awt.Font.MONOSPACED, java.awt.Font.PLAIN, font.size))
            caretPosition = 0
        }), BorderLayout.CENTER)
        add(JBTextArea(question).apply {
            isEditable = false
            isOpaque = false
            lineWrap = true
            wrapStyleWord = true
        }, BorderLayout.SOUTH)
        preferredSize = JBUI.size(820, 560)
    }
}

/** The form of an item: a new one ([was] is null) or a change. */
class RoadmapDialog private constructor(project: Project, was: RoadmapItem?, form: RoadmapForm, parents: List<Pair<Int, RoadmapItem>>) : DialogWrapper(project, true) {
    private class Place(val key: String?, val text: String)

    private val titleField = JBTextField(form.title)
    private val summary = area(form.summary, 3)
    private val details = area(form.details, 12)
    private val status = ComboBox(RoadmapRules.STATUSES.toTypedArray()).apply {
        renderer = textListCellRenderer { it?.let(RoadmapRules::status) ?: "" }
        selectedItem = form.status
    }
    private val places = listOf(Place(null, I18n.message("roadmap.top"))) + parents.map { (depth, i) -> Place(i.key, "    ".repeat(depth) + i.title.take(80)) }
    private val parent = ComboBox(places.toTypedArray()).apply {
        renderer = textListCellRenderer { it?.text ?: "" }
        selectedIndex = places.indexOfFirst { it.key == form.parent }.coerceAtLeast(0)
    }
    private val note = JBTextField(form.note)

    init {
        title = I18n.message(if (was == null) "roadmap.add" else "roadmap.edit")
        init()
    }

    private fun area(text: String, rows: Int) = JBTextArea(text, rows, 60).apply { lineWrap = true; wrapStyleWord = true }

    override fun createCenterPanel(): JComponent = FormBuilder.createFormBuilder()
        .addLabeledComponent(I18n.message("task.title"), titleField)
        .addLabeledComponent(I18n.message("roadmap.summary"), JBScrollPane(summary))
        .addLabeledComponentFillVertically(I18n.message("roadmap.details"), JBScrollPane(details))
        .addLabeledComponent(I18n.message("roadmap.status"), status)
        .addLabeledComponent(I18n.message("roadmap.parent"), parent)
        .addLabeledComponent(I18n.message("roadmap.note"), note)
        .panel.apply { preferredSize = JBUI.size(680, 520) }

    override fun getPreferredFocusedComponent(): JComponent = titleField

    override fun doValidate(): ValidationInfo? = when {
        titleField.text.trim().length !in 3..200 -> ValidationInfo(I18n.message("roadmap.title_length"), titleField)
        note.text.isNotBlank() && note.text.trim().length !in 3..600 -> ValidationInfo(I18n.message("roadmap.note_length"), note)
        else -> null
    }

    private fun result() = RoadmapForm(titleField.text, summary.text, details.text, status.selectedItem as String, (parent.selectedItem as Place).key, note.text)

    companion object {
        /** EDT, modal: null — cancelled. */
        fun ask(project: Project, was: RoadmapItem?, form: RoadmapForm, parents: List<Pair<Int, RoadmapItem>>): RoadmapForm? =
            RoadmapDialog(project, was, form, parents).let { if (it.showAndGet()) it.result() else null }
    }
}
