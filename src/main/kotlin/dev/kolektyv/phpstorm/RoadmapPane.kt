package dev.kolektyv.phpstorm

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.JBMenuItem
import com.intellij.openapi.ui.JBPopupMenu
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.AncestorListenerAdapter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.Timer
import javax.swing.event.AncestorEvent

/** What the tab needs from the window ([CollectivePanel]): the plan of the bound project, one action with it, and its tasks. EDT. */
interface RoadmapHost {
    /** [done] gets the project id of the answer. */
    fun loadRoadmap(done: (String, RoadmapState) -> Unit)

    /** [done] always comes: the failure, or null. */
    fun changeRoadmap(projectId: String, call: (CollectiveApi, String) -> Unit, done: (String?) -> Unit)

    fun openTask(task: TaskRef)

    fun openStep(task: TaskRef, stepId: String)
}

/**
 * The tab «Development plan»: the plan of the bound project and the draft that waits for the user, with the collection
 * («Synchronize»), the changes of the user and tasks under an item. [onTitle] gets the number of drafts that wait.
 */
class RoadmapPane(private val project: Project, private val panel: RoadmapHost, private val onTitle: (Int) -> Unit) : JPanel(BorderLayout()) {
    private var projectId: String? = null
    private var state = RoadmapState()
    private var picked: RoadmapTarget? = null
    /** An action is on its way: no second one. */
    private var busy = false
    /** Only the newest request is shown. */
    private var asked = 0
    private var ticks = 0

    private val note = JBLabel().apply { putClientProperty("html.disable", true); border = JBUI.Borders.empty(2, 6) }
    private val sync = JButton(I18n.message("roadmap.sync")).apply { addActionListener { syncMenu() } }
    private val approve = JButton(I18n.message("knowledge.promote")).apply { addActionListener { decide("promote") } }
    private val reject = JButton(I18n.message("knowledge.reject")).apply { addActionListener { decide("reject") } }
    private val add = JButton(I18n.message("roadmap.add")).apply { addActionListener { edit(null, RoadmapForm(parent = selected()?.key)) } }
    private val change = JButton(I18n.message("roadmap.edit")).apply { addActionListener { selected()?.let { edit(it, RoadmapForm.of(it)) } } }
    private val mark = JButton().apply { addActionListener { selected()?.let { i -> i.suggest?.let { send(mapOf("op" to "update", "key" to i.key, "status" to it)) } } } }
    private val task = JButton(I18n.message("task.new")).apply { addActionListener { selected()?.let(::createTask) } }
    private val remove = JButton(I18n.message("roadmap.remove")).apply { addActionListener { selected()?.let(::askRemove) } }
    internal val tree = SideTree<RoadmapTarget>("", doubleClick = true, onSelect = { picked = it; buttons() }) {
        when (it) {
            is RoadmapTarget.Item -> StructurePages.open(project, RoadmapRules.page(it.item))
            is RoadmapTarget.Work -> if (it.task.step == null) panel.openTask(it.task) else panel.openStep(it.task, it.task.step)
        }
    }
    /** 10 s while a model collects the plan, else once a minute; only while the tab shows. */
    private val timer = Timer(TICK_MS) { if (state.map?.collecting == true || ++ticks % SLOW_TICKS == 0) load() }

    init {
        add(JPanel(BorderLayout()).apply {
            add(SetupRow.buttons(sync, approve, reject, add, change, mark, task, remove), BorderLayout.CENTER)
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

    /** EDT: the Collective project of this window; null — none, or no connection. */
    fun bind(id: String?) {
        if (id == projectId) return
        projectId = id
        state = RoadmapState()
        busy = false
        asked++
        render()
        load()
    }

    /** The selected item of the approved plan: a draft is only read. */
    private fun selected(): RoadmapItem? = (picked as? RoadmapTarget.Item)?.takeIf { !it.draft }?.item

    private fun load(then: () -> Unit = {}) {
        val id = projectId ?: return
        val turn = ++asked
        panel.loadRoadmap { of, answer ->
            if (of == id && projectId == id && turn == asked) {
                state = answer.after(state)
                render()
                then()
            }
        }
    }

    private fun render() {
        val m = state.map
        tree.empty(if (m != null && m.active == null && m.draft == null) I18n.message("roadmap.none") else "")
        tree.show(RoadmapRules.tree(state))
        note.text = if (m?.collecting == true) I18n.message("roadmap.collecting", m.round) else ""
        note.isVisible = note.text.isNotEmpty()
        onTitle(if (m?.draft != null) 1 else 0)
        buttons()
    }

    /** The buttons that the user sees now. */
    internal fun shownButtons(): List<String> = listOf(sync, approve, reject, add, change, mark, task, remove).filter { it.isVisible && it.isEnabled }.map { it.text }

    private fun buttons() {
        val m = state.map
        val i = selected()
        sync.isVisible = m != null && RoadmapRules.modes(m).isNotEmpty()
        approve.isVisible = m?.draft != null && !m.collecting
        reject.isVisible = approve.isVisible
        add.isVisible = m != null
        change.isVisible = i != null
        mark.isVisible = i?.suggest != null
        i?.suggest?.let { mark.text = I18n.message("roadmap.mark", RoadmapRules.status(it)) }
        task.isVisible = i != null && RoadmapRules.canHaveTask(i)
        remove.isVisible = i != null && i.items.isEmpty() && i.tasks.isEmpty()
        listOf(sync, approve, reject, add, change, mark, task, remove).forEach { it.isEnabled = !busy }
    }

    private fun syncMenu() {
        val m = state.map ?: return
        val menu = JBPopupMenu()
        RoadmapRules.modes(m).forEach { mode ->
            val text = when (mode) {
                "partial" -> I18n.message("roadmap.sync_new", (m.active?.collectedAt ?: "").take(10))
                "older" -> I18n.message("roadmap.sync_older", m.unread)
                else -> I18n.message("roadmap.sync_full")
            }
            menu.add(JBMenuItem(text).apply { addActionListener { collect(mode, text) } })
        }
        menu.show(sync, 0, sync.height)
    }

    private fun collect(mode: String, title: String) {
        if (ask(I18n.message("roadmap.sync_confirm"), title)) act({ api, id -> api.collectRoadmap(id, mode) })
    }

    private fun decide(decision: String) {
        val d = state.map?.draft ?: return
        val text = I18n.message(if (decision == "promote") "roadmap.confirm_approve" else "roadmap.confirm_reject", d.version)
        if (ask(text, I18n.message("roadmap.draft", d.version))) act({ api, id -> api.decideRoadmap(id, d.id, decision) })
    }

    private fun createTask(i: RoadmapItem) {
        if (!ask(I18n.message("roadmap.confirm_task", i.title), I18n.message("task.new"))) return
        var made: TaskRef? = null
        act({ api, id -> made = api.createRoadmapTask(id, i.key) }) { failure -> if (failure == null) made?.let(panel::openTask) }
    }

    private fun askRemove(i: RoadmapItem) {
        val why = Messages.showInputDialog(project, DialogText.plain(I18n.message("roadmap.remove_reason", i.title)), I18n.message("roadmap.remove"), null, "",
            object : com.intellij.openapi.ui.InputValidator {
                override fun checkInput(s: String?) = (s?.trim()?.length ?: 0) >= 3
                override fun canClose(s: String?) = checkInput(s)
            }) ?: return
        send(mapOf("op" to "remove", "key" to i.key, "note" to why.trim()))
    }

    internal fun send(change: Map<String, Any>) {
        val version = state.map?.active?.version ?: 0
        act({ api, id -> api.editRoadmap(id, version, listOf(change)) })
    }

    /** A refusal (somebody changed the plan meanwhile) gives the form back with what the user typed. */
    private fun edit(was: RoadmapItem?, form: RoadmapForm) {
        val id = projectId
        val version = state.map?.active
        val typed = RoadmapDialog.ask(project, was, form, RoadmapRules.parents(version, was?.key)) ?: return
        val change = RoadmapRules.change(was, typed) ?: return
        if (id != projectId) return
        act({ api, p -> api.editRoadmap(p, version?.version ?: 0, listOf(change)) }) { failure ->
            if (failure == null) return@act
            val now = was?.let { state.map?.active?.item(it.key) }
            if (was == null) edit(null, typed) else if (now != null) edit(now, RoadmapRules.rebase(was, typed, now))
        }
    }

    private fun ask(text: String, title: String): Boolean = Messages.showOkCancelDialog(project, DialogText.plain(text), title, Messages.getOkButton(), Messages.getCancelButton(), null) == Messages.OK

    /** Sends one action, says its failure, reads the plan again and then calls [then] with the failure (null — done). */
    private fun act(call: (CollectiveApi, String) -> Unit, then: (String?) -> Unit = {}) {
        val id = projectId ?: return
        if (busy) return
        busy = true
        buttons()
        panel.changeRoadmap(id, call) { failure ->
            if (projectId != id) return@changeRoadmap
            busy = false
            buttons()
            if (failure != null) Messages.showErrorDialog(project, DialogText.plain(failure), I18n.message("product.name"))
            load { then(failure) }
        }
    }

    private companion object {
        const val TICK_MS = 10_000
        const val SLOW_TICKS = 6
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
