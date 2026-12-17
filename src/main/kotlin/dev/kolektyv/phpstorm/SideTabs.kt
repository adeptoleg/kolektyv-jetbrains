package dev.kolektyv.phpstorm

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.wm.ToolWindow
import com.intellij.ui.AncestorListenerAdapter
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.content.ContentFactory
import java.awt.BorderLayout
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.ListSelectionModel
import javax.swing.event.AncestorEvent

/** What the tabs beside the tasks show; [bound] — the IDE project is a Collective project (it can get a task). [CollectivePanel] loads it and reports every change (EDT). */
data class SideState(
    val lessons: List<Lesson>,
    val knowledge: Knowledge?,
    val bound: Boolean = false,
    val planning: PlanningState = PlanningState.Unknown,
    /** The Collective project of this folder: its structure belongs to it only. */
    val projectId: String? = null,
    /** Why the tabs of a project are empty: no connection, or the folder is no Collective project. */
    val hint: String? = null,
    /** The window shows every project: what belongs to one project waits for a choice. */
    val everyProject: Boolean = false,
    /** The user can choose the project now. */
    val choose: Boolean = false,
) {
    /** Drafts of the project description that wait for the user. */
    val docsWaiting: Int get() = knowledge?.drafts?.size ?: 0
}

/** One line of a side tab: a section [header], or an entry that [open]s something. */
data class SideRow<T>(val text: String, val hint: String? = null, val open: T? = null) {
    val header: Boolean get() = open == null
}

/** The last answer about the planning: nothing yet, a server without it, the lists, or a failure with the [Failed.last] lists. */
sealed class PlanningState {
    data object Unknown : PlanningState()
    data object OldServer : PlanningState()
    data class Known(val planning: Planning) : PlanningState()
    data class Failed(val message: String, val last: Planning?) : PlanningState()

    /** The lists to show: after a failure the last ones, marked as not refreshed. */
    val lists: Planning? get() = when (this) {
        is Known -> planning
        is Failed -> last
        else -> null
    }

    /** The same answer without the tasks [shown] somewhere else; what waits for the user stays. */
    fun without(shown: Set<String>): PlanningState {
        fun Planning.rest() = copy(tasks = tasks.filter { it.id !in shown }, active = active.filter { it.id !in shown }, done = done.filter { it.id !in shown })
        return when (this) {
            is Known -> Known(planning.rest())
            is Failed -> copy(last = last?.rest())
            else -> this
        }
    }

    /** This answer after [previous], the state of the same scope before it: a failure keeps the last lists. */
    fun after(previous: PlanningState): PlanningState = if (this is Failed) copy(last = previous.lists) else this

    companion object {
        /** One request. A failure is said, never shown as an empty list; a stopped poll and an unreadable token go on to the caller. */
        fun of(load: () -> Planning): PlanningState = try {
            Known(load())
        } catch (e: CollectiveApiException) {
            if (e.status == 404) OldServer else Failed(e.message, null)
        } catch (e: PollStopped) {
            throw e
        } catch (e: CredentialReadFailed) {
            throw e
        } catch (e: RuntimeException) {
            Failed(I18n.message("error.unexpected_with", e.javaClass.simpleName), null)
        }
    }
}

/** The last answer about the structure of the bound project. */
sealed class StructureState {
    data object Unknown : StructureState()
    data class Failed(val message: String) : StructureState()
    data class Known(val structure: Structure) : StructureState()
}

/** What a line of the tab «Knowledge» opens: a description kept by the Collective, or a page about the structure. */
sealed class KnowledgeTarget {
    data class About(val doc: KnowledgeDoc) : KnowledgeTarget()
    data class Show(val page: Page) : KnowledgeTarget()
}

/** Pure rules of the side tabs. */
object SideRules {
    val RULE_FILES = setOf("CLAUDE.md", "AGENTS.md", "GEMINI.md")

    fun title(name: String, waiting: Int): String = if (waiting > 0) "$name ($waiting)" else name

    /** «Planning (2)» with the [drafts] of the plan; after a failure «Planning (2?)» — the number may be old — or «Planning (?)». */
    fun planningTitle(name: String, state: PlanningState, drafts: Int = 0): String {
        val waiting = (state.lists?.waiting?.size ?: 0) + drafts
        return if (state is PlanningState.Failed) "$name (${if (waiting > 0) waiting else ""}?)" else title(name, waiting)
    }

    /** The rules of the project, then its documents as folders and files. */
    fun docs(files: List<String>): List<SideNode<String>> {
        val (rules, docs) = files.partition { it in RULE_FILES }
        val group = if (rules.isEmpty()) emptyList() else listOf(
            SideNode(I18n.message("docs.rules"), children = rules.map { SideNode(it, open = it, kind = SideNode.Kind.FILE) }, kind = SideNode.Kind.GROUP, key = "rules"),
        )
        return group + PathTree.build(docs) { it }
    }

    /** The descriptions (drafts first: they wait for a decision), then the facts from the code: map, diagram, modules, models. */
    fun knowledge(k: Knowledge?, s: StructureState): List<SideNode<KnowledgeTarget>> = buildList {
        val about = (k?.drafts ?: emptyList()) + (k?.active ?: emptyList())
        if (about.isNotEmpty()) {
            add(SideNode(I18n.message("docs.about"), kind = SideNode.Kind.GROUP, key = "about", children = about.map {
                val who = I18n.message(if (it.audience == "models") "knowledge.for_models" else "knowledge.for_humans")
                SideNode("$who, v${it.version}", if (it.status == "draft") I18n.message("docs.draft") else null, KnowledgeTarget.About(it), key = "doc:${it.id}")
            }))
        }
        when (s) {
            StructureState.Unknown -> {}
            is StructureState.Failed -> add(SideNode(s.message, key = "failed"))
            is StructureState.Known -> addAll(structure(s.structure))
        }
    }

    private fun structure(s: Structure): List<SideNode<KnowledgeTarget>> = buildList {
        if (s.map.isNotBlank()) add(SideNode(I18n.message("structure.map"), open = KnowledgeTarget.Show(StructurePages.map(s)), key = "map"))
        StructurePages.diagram(s)?.let { add(SideNode(I18n.message("structure.diagram"), open = KnowledgeTarget.Show(it), key = "diagram")) }
        if (s.modules.isNotEmpty()) {
            val out = s.links.groupBy { it.from }
            val into = s.links.groupBy { it.to }
            add(SideNode(I18n.message("structure.modules"), s.modules.size.toString(), kind = SideNode.Kind.GROUP, key = "modules", children = s.modules.map { m ->
                SideNode(m.path, m.files.toString(), kind = SideNode.Kind.FOLDER, children =
                    out[m.path].orEmpty().sortedByDescending { it.count }.map { SideNode<KnowledgeTarget>("→ ${it.to}", it.count.toString()) } +
                        into[m.path].orEmpty().sortedByDescending { it.count }.map { SideNode("← ${it.from}", it.count.toString()) })
            }))
        }
        if (s.models.isNotEmpty()) {
            add(SideNode(I18n.message("structure.models"), s.models.size.toString(), kind = SideNode.Kind.GROUP, key = "models", children = s.models.map {
                SideNode(it.name.removePrefix("App\\Models\\"), it.table, KnowledgeTarget.Show(StructurePages.model(it)), key = it.name)
            }))
        }
    }

    /** What waits for the user first, then the tasks that do not run yet; [everywhere] — name the project of each line. */
    fun planning(state: PlanningState, everywhere: Boolean): List<SideNode<TaskRef>> {
        if (state == PlanningState.OldServer) return listOf(SideNode(I18n.message("side.old_server"), key = "old"))
        val failure = (state as? PlanningState.Failed)?.let { SideNode<TaskRef>(I18n.message("error.prefix", it.message), key = "failed") }
        val p = state.lists ?: return listOfNotNull(failure)
        fun where(project: String?) = project?.takeIf { everywhere && it.isNotBlank() }
        return buildList {
            failure?.let(::add)
            if (p.waiting.isNotEmpty()) {
                add(SideNode(I18n.message("planning.waiting"), p.waiting.size.toString(), kind = SideNode.Kind.GROUP, key = "waiting", tone = Tone.WAIT, children = p.waiting.mapIndexed { i, w ->
                    val kind = when (w.kind) {
                        "question" -> I18n.message("planning.question")
                        "plan" -> I18n.message("planning.plan")
                        "blocked" -> I18n.message("planning.blocked")
                        else -> w.kind
                    }
                    SideNode("$kind: ${w.text}", listOfNotNull(w.task.takeIf { it != w.text }, where(w.project)).joinToString(" · ").ifEmpty { null },
                        TaskRef(w.taskId, w.task), key = "${w.kind}:${w.taskId}:$i")
                }))
            }
            if (p.tasks.isNotEmpty()) {
                add(SideNode(I18n.message("planning.tasks"), p.tasks.size.toString(), kind = SideNode.Kind.GROUP, key = "tasks", children = p.tasks.map { task(it, everywhere) }))
            }
            if (p.active.isNotEmpty()) {
                add(SideNode(I18n.message("planning.active"), p.active.size.toString(), kind = SideNode.Kind.GROUP, key = "active", children = p.active.map { task(it, everywhere) }))
            }
            if (p.done.isNotEmpty()) {
                add(SideNode(I18n.message("planning.done"), p.done.size.toString(), kind = SideNode.Kind.GROUP, key = "done", children = p.done.map { task(it, everywhere) }))
            }
            if (p.truncated) add(SideNode(I18n.message("planning.older"), key = "older"))
        }
    }

    /** A task, its steps (a split step holds its parts), then the tasks that followed its review. */
    internal fun task(t: PlanningTask, everywhere: Boolean): SideNode<TaskRef> {
        fun step(s: PlanningStep): SideNode<TaskRef> = SideNode(
            s.title, if (s.attempts > 1) "${s.status} · ${s.attempts}" else s.status, TaskRef(t.id, t.title, t.status, s.id), s.steps.map(::step), key = s.id,
            tone = Tone.of(s.status),
        )
        val hint = listOfNotNull(t.status, t.project?.takeIf { everywhere && it.isNotBlank() }).joinToString(" · ")
        return SideNode(t.title, hint, TaskRef(t.id, t.title, t.status), t.steps.map(::step) + t.iterations.map { task(it, false) }, key = t.id, tone = Tone.of(t.status))
    }

    fun lessons(all: List<Lesson>): List<SideRow<Lesson>> =
        all.map { SideRow(it.title.ifBlank { it.name }, it.projectName ?: it.scope, it) }
}

/** Markdown documents of the IDE project: the root folder and `docs/`. Reads the disk: never on the EDT. */
object DocFiles {
    const val MAX_FILES = 500
    private const val MAX_DEPTH = 8

    /** Paths relative to [base] with «/», the root first. A link to a file outside [base] is left out. */
    fun scan(base: Path): List<String> {
        val real = try {
            base.toRealPath()
        } catch (_: IOException) {
            return emptyList()
        }
        val out = mutableListOf<String>()
        fun take(file: Path) {
            if (out.size >= MAX_FILES || !file.fileName.toString().endsWith(".md", ignoreCase = true)) return
            val inside = try {
                Files.isRegularFile(file) && file.toRealPath().startsWith(real)
            } catch (_: IOException) {
                false
            }
            if (inside) out.add(real.relativize(file).joinToString("/"))
        }
        try {
            Files.newDirectoryStream(real).use { s -> s.sortedBy { it.fileName.toString() }.forEach(::take) }
        } catch (_: IOException) {
            // an unreadable folder has no documents to show
        }
        val docs = real.resolve("docs")
        if (Files.isDirectory(docs) && !Files.isSymbolicLink(docs)) {
            val found = mutableListOf<Path>()
            Files.walkFileTree(docs, emptySet(), MAX_DEPTH, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult =
                    if (dir.fileName.toString().startsWith(".") || dir.fileName.toString() == "node_modules") FileVisitResult.SKIP_SUBTREE
                    else FileVisitResult.CONTINUE

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    found.add(file)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = FileVisitResult.CONTINUE

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult = FileVisitResult.CONTINUE
            })
            found.sortedBy { it.toString() }.forEach(::take)
        }
        return out
    }
}

/** A list of [SideRow]s: a click or Enter opens the entry, section headers do nothing. */
class SideList<T : Any>(empty: String, private val onOpen: (T) -> Unit) : JPanel(BorderLayout()) {
    private val model = DefaultListModel<SideRow<T>>()
    private val list = JBList(model)

    init {
        list.selectionMode = ListSelectionModel.SINGLE_SELECTION
        list.emptyText.text = empty
        list.cellRenderer = object : ColoredListCellRenderer<SideRow<T>>() {
            // append() shows plain text: a title from the server is never read as HTML
            override fun customizeCellRenderer(l: JList<out SideRow<T>>, v: SideRow<T>, i: Int, selected: Boolean, focus: Boolean) {
                append(v.text, if (v.header) SimpleTextAttributes.GRAYED_BOLD_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES)
                v.hint?.let { append("  $it", SimpleTextAttributes.GRAYED_ATTRIBUTES) }
            }
        }
        list.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                val i = list.locationToIndex(e.point)
                if (e.button == MouseEvent.BUTTON1 && i >= 0 && list.getCellBounds(i, i).contains(e.point)) open(i)
            }
        })
        list.registerKeyboardAction({ open(list.selectedIndex) }, KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)
        add(JBScrollPane(list), BorderLayout.CENTER)
    }

    private fun open(i: Int) {
        if (i in 0 until model.size) model.getElementAt(i).open?.let(onOpen)
    }

    /** EDT: rebuilds the list only when it changed (the selection and the scroll position stay). */
    fun show(rows: List<SideRow<T>>) {
        if (rows == (0 until model.size).map { model.getElementAt(it) }) return
        val keep = list.selectedIndex
        model.clear()
        rows.forEach(model::addElement)
        if (keep in rows.indices) list.selectedIndex = keep
    }
}

/**
 * The tabs of the tool window: «Tasks» ([CollectivePanel]), «Planning» ([RoadmapPane]), «Consultant» ([ConsultPane]), «Lessons», «Documentation» (the files of the IDE
 * project) and «Knowledge» (what the Collective knows about it); a number — how many wait for the user.
 */
object SideTabs {
    fun install(project: Project, toolWindow: ToolWindow, panel: CollectivePanel) {
        val lessons = SideList<Lesson>(I18n.message("lessons.empty")) { panel.openLesson(it) }
        val docs = SideTree<String>(I18n.message("docs.empty")) {
            if (!ProjectFiles.open(project, it, null)) {
                Messages.showErrorDialog(project, DialogText.plain(I18n.message("panel.no_file", it)), I18n.message("product.name"))
            }
        }
        val knowledge = SideTree<KnowledgeTarget>(I18n.message("docs.empty")) {
            when (it) {
                is KnowledgeTarget.About -> panel.openDocument(it.doc)
                is KnowledgeTarget.Show -> StructurePages.open(project, it.page)
            }
        }
        val choose = JButton(I18n.message("scope.change")).apply {
            isVisible = false
            addActionListener { panel.chooseProject(this) }
        }
        val describe = JButton(I18n.message("docs.describe")).apply { addActionListener { panel.collectKnowledge() } }
        val update = JButton(I18n.message("docs.update")).apply {
            addActionListener { panel.newTask("docs", I18n.message("docs.update"), I18n.message("docs.update_goal")) }
        }
        fun pane(content: JPanel, vararg buttons: JButton) = JPanel(BorderLayout()).apply {
            add(SetupRow.buttons(*buttons), BorderLayout.NORTH)
            add(content, BorderLayout.CENTER)
        }
        val factory = ContentFactory.getInstance()
        val tasksTab = factory.createContent(panel, I18n.message("tab.tasks"), false)
        // The content is disposed with the tool window, so the panel stops polling when the project closes.
        tasksTab.setDisposer(panel)
        var state = SideState(emptyList(), null)
        lateinit var planningTab: com.intellij.ui.content.Content
        var drafts = 0
        fun planningTitle() = SideRules.planningTitle(I18n.message("tab.planning"), state.planning, drafts)
        val planning = RoadmapPane(project, panel) {
            if (it != drafts) {
                drafts = it
                planningTab.displayName = planningTitle()
            }
        }
        planningTab = factory.createContent(planning, planningTitle(), false)
        val lessonsTab = factory.createContent(lessons, I18n.message("tab.lessons"), false)
        val docsTab = factory.createContent(pane(docs, update), I18n.message("tab.docs"), false)
        val knowledgeTab = factory.createContent(pane(knowledge, choose, describe), I18n.message("knowledge.open"), false)
        val consult = ConsultPane(panel)
        val consultTab = factory.createContent(consult, I18n.message("tab.consult"), false)
        listOf(tasksTab, planningTab, consultTab, lessonsTab, docsTab, knowledgeTab).forEach {
            it.isCloseable = false
            toolWindow.contentManager.addContent(it)
        }

        var files = emptyList<String>()
        var structure: StructureState = StructureState.Unknown
        var structureOf: String? = null
        fun render() {
            lessons.show(SideRules.lessons(state.lessons))
            update.isVisible = state.bound
            // one collection at a time: the server refuses a second one while the documenter works
            describe.isVisible = state.bound && state.knowledge != null && state.knowledge?.state != "collecting"
            docs.show(SideRules.docs(files))
            choose.isVisible = state.choose
            knowledge.empty(state.hint ?: I18n.message(if (state.everyProject) "scope.one_project" else "docs.empty"))
            knowledge.show(SideRules.knowledge(state.knowledge, structure))
            planningTab.displayName = planningTitle()
            lessonsTab.displayName = SideRules.title(I18n.message("tab.lessons"), state.lessons.size)
            knowledgeTab.displayName = SideRules.title(I18n.message("knowledge.open"), state.docsWaiting)
        }
        fun loadStructure() {
            val id = state.projectId ?: return
            panel.loadStructure { of, answer ->
                // an answer about another project (the user changed it meanwhile) is not shown
                if (of == id && state.projectId == id) {
                    structure = answer
                    render()
                }
            }
        }
        render()
        panel.onSide = {
            state = it
            planning.update(it)
            consult.update(it)
            if (it.projectId != structureOf) {
                structureOf = it.projectId
                structure = StructureState.Unknown
                if (knowledge.isShowing) loadStructure()
            }
            render()
        }
        knowledge.addAncestorListener(object : AncestorListenerAdapter() {
            override fun ancestorAdded(event: AncestorEvent) = loadStructure()
        })
        // the files are read again each time the tab shows: documents come and go with the branch
        docs.addAncestorListener(object : AncestorListenerAdapter() {
            override fun ancestorAdded(event: AncestorEvent) {
                val base = project.basePath?.let { Path.of(it) } ?: return
                val app = ApplicationManager.getApplication()
                app.executeOnPooledThread {
                    val found = DocFiles.scan(base)
                    app.invokeLater({
                        files = found
                        render()
                    }, project.disposed)
                }
            }
        })
    }
}
