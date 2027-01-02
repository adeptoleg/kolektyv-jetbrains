package dev.kolektyv.phpstorm

import com.intellij.icons.AllIcons
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.treeStructure.Tree
import java.awt.BorderLayout
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.KeyStroke
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath
import javax.swing.tree.TreeSelectionModel

/**
 * A line of a side tree: a group or a folder with [children], or an entry that [open]s something. [key] names the line
 * among its neighbours: the tree keeps it expanded and selected when the rest changes.
 */
data class SideNode<T>(
    val text: String,
    val hint: String? = null,
    val open: T? = null,
    val children: List<SideNode<T>> = emptyList(),
    val kind: Kind = Kind.PLAIN,
    val key: String = text,
    /** The meaning of the [hint]: its color; null — gray. */
    val tone: Tone? = null,
    /** Who works on this line now, after the hint. */
    val badge: String? = null,
) {
    enum class Kind { GROUP, FOLDER, FILE, PLAIN }
}

/** Pure: a tree of folders from paths with «/». */
object PathTree {
    /** Folders first, then files, both by name — as the project view of the IDE shows them. */
    fun <T> build(paths: List<String>, open: (String) -> T): List<SideNode<T>> = level(paths.map { it to it.split('/') }, 0, open)

    private fun <T> level(items: List<Pair<String, List<String>>>, depth: Int, open: (String) -> T): List<SideNode<T>> {
        val (files, nested) = items.partition { it.second.size == depth + 1 }
        val byName = String.CASE_INSENSITIVE_ORDER
        return nested.groupBy { it.second[depth] }.toSortedMap(byName.thenComparing(Comparator.naturalOrder()))
            .map { (name, inside) -> SideNode(name, children = level(inside, depth + 1, open), kind = SideNode.Kind.FOLDER, key = "$name/") } +
            files.sortedWith(compareBy(byName) { it.second.last() })
                .map { (path, parts) -> SideNode(parts.last(), open = open(path), kind = SideNode.Kind.FILE) }
    }
}

/**
 * A tree of [SideNode]s: a click or Enter opens an entry, and opens or closes a folder. With [doubleClick] one click only
 * selects an entry (for the buttons that follow the selection), and a double click opens it.
 */
class SideTree<T : Any>(
    empty: String,
    /** The entry of the selected line, null without one; called again after the tree changed. */
    private val onSelect: (T?) -> Unit = {},
    private val doubleClick: Boolean = false,
    private val onOpen: (T) -> Unit,
) : JPanel(BorderLayout()) {
    private val top = DefaultMutableTreeNode()
    private val model = DefaultTreeModel(top)
    internal val tree = Tree(model)
    private var shown: List<SideNode<T>> = emptyList()
    /** Groups and folders seen before: a new group starts open, one that the user closed stays closed. */
    private val known = mutableSetOf<List<String>>()

    init {
        tree.isRootVisible = false
        tree.showsRootHandles = true
        tree.toggleClickCount = 0   // a click on a folder toggles it below; the handle works as always
        tree.selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
        tree.emptyText.text = empty
        tree.cellRenderer = object : ColoredTreeCellRenderer() {
            // append() shows plain text: a name from the server or the disk is never read as HTML
            override fun customizeCellRenderer(t: JTree, value: Any?, sel: Boolean, expanded: Boolean, leaf: Boolean, row: Int, focus: Boolean) {
                val n = nodeOf(value) ?: return
                icon = when (n.kind) {
                    SideNode.Kind.FOLDER -> AllIcons.Nodes.Folder
                    SideNode.Kind.FILE -> FileTypeManager.getInstance().getFileTypeByFileName(n.text).icon
                    else -> null
                }
                append(n.text, if (n.kind == SideNode.Kind.GROUP) SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES)
                n.hint?.let { append("  $it", n.tone?.let { t -> SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, t.color) } ?: SimpleTextAttributes.GRAYED_ATTRIBUTES) }
                n.badge?.let { append("  $it", SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, Tone.BUSY.color)) }
            }
        }
        tree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                // only the text of the line: a click on the handle is already handled by the tree
                if (e.button == MouseEvent.BUTTON1) tree.getPathForLocation(e.x, e.y)?.let { clicked(it, e.clickCount) }
            }
        })
        tree.addTreeSelectionListener { onSelect(nodeOf(tree.selectionPath?.lastPathComponent)?.open) }
        tree.registerKeyboardAction({ tree.selectionPath?.let(::activate) }, KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), WHEN_FOCUSED)
        add(JBScrollPane(tree), BorderLayout.CENTER)
    }

    @Suppress("UNCHECKED_CAST")
    private fun nodeOf(value: Any?): SideNode<T>? = (value as? DefaultMutableTreeNode)?.userObject as? SideNode<T>

    private fun keys(path: TreePath): List<String> = path.path.drop(1).mapNotNull { nodeOf(it)?.key }

    /** Swing sends 1, then 2 for a double click: the entry opens once. */
    internal fun clicked(path: TreePath, clickCount: Int) {
        if (doubleClick && nodeOf(path.lastPathComponent)?.open != null && clickCount != 2) return
        activate(path)
    }

    internal fun activate(path: TreePath) {
        val n = nodeOf(path.lastPathComponent) ?: return
        when {
            n.open != null -> onOpen(n.open)
            tree.isExpanded(path) -> tree.collapsePath(path)
            else -> tree.expandPath(path)
        }
    }

    /** EDT: the [text] shown instead of an empty tree. */
    fun empty(text: String) {
        if (tree.emptyText.text != text) tree.emptyText.text = text
    }

    /** EDT: opens the way to every entry that [fits]. */
    fun reveal(fits: (T) -> Boolean) {
        top.depthFirstEnumeration().asSequence().filterIsInstance<DefaultMutableTreeNode>().toList()
            .filter { n -> nodeOf(n)?.open?.let(fits) == true }
            .forEach { n -> (n.parent as? DefaultMutableTreeNode)?.takeIf { it !== top }?.let { tree.expandPath(TreePath(it.path)) } }
    }

    /** EDT: selects the first entry that [fits]; a closed way to it is opened, and the line comes into view. */
    fun select(fits: (T) -> Boolean) {
        val n = top.preorderEnumeration().asSequence().filterIsInstance<DefaultMutableTreeNode>().firstOrNull { nodeOf(it)?.open?.let(fits) == true } ?: return
        val path = TreePath(n.path)
        val closed = !tree.isVisible(path)
        if (closed) tree.expandPath(path.parentPath)
        tree.selectionPath = path
        if (closed) tree.scrollPathToVisible(path)
    }

    /** EDT: rebuilds the tree only when it changed; what the user opened, closed or selected stays so. */
    fun show(nodes: List<SideNode<T>>) {
        if (nodes == shown) return
        val open = (0 until tree.rowCount).mapNotNull { tree.getPathForRow(it) }.filter { tree.isExpanded(it) }.map(::keys).toSet()
        val selected = tree.selectionPath?.let(::keys)
        shown = nodes
        top.removeAllChildren()
        fun add(parent: DefaultMutableTreeNode, list: List<SideNode<T>>) {
            list.forEach { n -> parent.add(DefaultMutableTreeNode(n).also { add(it, n.children) }) }
        }
        add(top, nodes)
        model.reload()
        fun restore(parent: TreePath) {
            (parent.lastPathComponent as DefaultMutableTreeNode).children().asSequence().forEach { child ->
                val path = parent.pathByAddingChild(child)
                val id = keys(path)
                val group = nodeOf(child)?.kind == SideNode.Kind.GROUP
                if (id in open || (group && id !in known)) tree.expandPath(path)
                known += id
                if (id == selected) tree.selectionPath = path
                if (tree.isExpanded(path)) restore(path)
            }
        }
        restore(TreePath(top))
        onSelect(nodeOf(tree.selectionPath?.lastPathComponent)?.open)
    }
}
