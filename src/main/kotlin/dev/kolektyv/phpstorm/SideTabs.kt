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
data class SideState(val lessons: List<Lesson>, val knowledge: Knowledge?, val bound: Boolean = false) {
    /** Drafts of the project description that wait for the user. */
    val docsWaiting: Int get() = knowledge?.drafts?.size ?: 0
}

/** One line of a side tab: a section [header], or an entry that [open]s something. */
data class SideRow<T>(val text: String, val hint: String? = null, val open: T? = null) {
    val header: Boolean get() = open == null
}

/** What a line of the tab «Documentation» opens: a description kept by the Collective, or a file of the IDE project. */
sealed class DocTarget {
    data class About(val doc: KnowledgeDoc) : DocTarget()
    data class File(val path: String) : DocTarget()
}

/** Pure rules of the side tabs. */
object SideRules {
    val RULE_FILES = setOf("CLAUDE.md", "AGENTS.md", "GEMINI.md")

    fun title(name: String, waiting: Int): String = if (waiting > 0) "$name ($waiting)" else name

    /** Drafts first (they wait for a decision), then the approved descriptions, the rules and the documents. */
    fun docs(k: Knowledge?, files: List<String>): List<SideRow<DocTarget>> = buildList {
        val about = (k?.drafts ?: emptyList()) + (k?.active ?: emptyList())
        if (about.isNotEmpty()) add(SideRow(I18n.message("docs.about")))
        about.forEach {
            val who = I18n.message(if (it.audience == "models") "knowledge.for_models" else "knowledge.for_humans")
            add(SideRow("$who, v${it.version}", if (it.status == "draft") I18n.message("docs.draft") else null, DocTarget.About(it)))
        }
        val (rules, docs) = files.partition { it in RULE_FILES }
        if (rules.isNotEmpty()) add(SideRow(I18n.message("docs.rules")))
        rules.forEach { add(SideRow(it, open = DocTarget.File(it))) }
        if (docs.isNotEmpty()) add(SideRow(I18n.message("tab.docs")))
        docs.forEach { add(SideRow(it, open = DocTarget.File(it))) }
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

/** The tabs of the tool window: «Tasks» ([CollectivePanel]), «Lessons», «Documentation»; a number — how many wait for the user. */
object SideTabs {
    fun install(project: Project, toolWindow: ToolWindow, panel: CollectivePanel) {
        val lessons = SideList<Lesson>(I18n.message("lessons.empty")) { panel.openLesson(it) }
        val docs = SideList<DocTarget>(I18n.message("docs.empty")) {
            when (it) {
                is DocTarget.About -> panel.openDocument(it.doc)
                is DocTarget.File -> if (!ProjectFiles.open(project, it.path, null)) {
                    Messages.showErrorDialog(project, I18n.message("panel.no_file", it.path), I18n.message("product.name"))
                }
            }
        }
        val describe = JButton(I18n.message("docs.describe")).apply { addActionListener { panel.collectKnowledge() } }
        val update = JButton(I18n.message("docs.update")).apply {
            addActionListener { panel.newTask("docs", I18n.message("docs.update"), I18n.message("docs.update_goal")) }
        }
        val docsPane = JPanel(BorderLayout()).apply {
            add(SetupRow.buttons(update, describe), BorderLayout.NORTH)
            add(docs, BorderLayout.CENTER)
        }
        val factory = ContentFactory.getInstance()
        val tasksTab = factory.createContent(panel, I18n.message("tab.tasks"), false)
        // The content is disposed with the tool window, so the panel stops polling when the project closes.
        tasksTab.setDisposer(panel)
        val lessonsTab = factory.createContent(lessons, I18n.message("tab.lessons"), false)
        val docsTab = factory.createContent(docsPane, I18n.message("tab.docs"), false)
        listOf(tasksTab, lessonsTab, docsTab).forEach {
            it.isCloseable = false
            toolWindow.contentManager.addContent(it)
        }

        var state = SideState(emptyList(), null)
        var files = emptyList<String>()
        fun render() {
            lessons.show(SideRules.lessons(state.lessons))
            update.isVisible = state.bound
            // one collection at a time: the server refuses a second one while the documenter works
            describe.isVisible = state.bound && state.knowledge != null && state.knowledge?.state != "collecting"
            docs.show(SideRules.docs(state.knowledge, files))
            lessonsTab.displayName = SideRules.title(I18n.message("tab.lessons"), state.lessons.size)
            docsTab.displayName = SideRules.title(I18n.message("tab.docs"), state.docsWaiting)
        }
        render()
        panel.onSide = {
            state = it
            render()
        }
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
