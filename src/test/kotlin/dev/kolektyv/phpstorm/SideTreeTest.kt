package dev.kolektyv.phpstorm

import com.intellij.testFramework.fixtures.BasePlatformTestCase

/** The tree of a side tab: a refresh of the data keeps what the user opened and closed. */
class SideTreeTest : BasePlatformTestCase() {
    private val opened = mutableListOf<String>()
    private val side by lazy { SideTree<String>("порожньо") { opened += it } }

    private fun rows() = (0 until side.tree.rowCount).map { side.tree.getPathForRow(it).lastPathComponent.toString().substringAfter("text=").substringBefore(",") }

    private fun click(text: String) = side.activate(side.tree.getPathForRow(rows().indexOf(text)))

    private fun docs(vararg paths: String) = SideRules.docs(paths.toList())

    fun testFoldersStartClosedGroupsOpenAndARefreshKeepsTheChoice() {
        side.show(docs("CLAUDE.md", "docs/a.md", "docs/deep/b.md", "README.md"))
        assertEquals(listOf("Правила", "CLAUDE.md", "docs", "README.md"), rows())
        click("docs")
        click("deep")
        assertEquals(listOf("Правила", "CLAUDE.md", "docs", "deep", "b.md", "a.md", "README.md"), rows())
        click("Правила")
        side.show(docs("CLAUDE.md", "docs/a.md", "docs/deep/b.md", "docs/new.md", "README.md"))
        assertEquals(listOf("Правила", "docs", "deep", "b.md", "a.md", "new.md", "README.md"), rows())
        click("b.md")
        assertEquals(listOf("docs/deep/b.md"), opened)
    }

    /** Review of #19: one click selects the line for the buttons, a double click (1, then 2) opens it once. */
    fun testWithDoubleClickOneClickOnlySelects() {
        val selected = mutableListOf<String?>()
        val tree = SideTree<String>("", onSelect = { selected += it }, doubleClick = true) { opened += it }
        tree.show(listOf(SideNode("Група", kind = SideNode.Kind.GROUP, children = listOf(SideNode("Крок", open = "n1")))))
        val (group, step) = listOf(0, 1).map { tree.tree.getPathForRow(it) }
        tree.tree.selectionPath = step
        tree.clicked(step, 1)
        assertEquals("n1", selected.last())
        assertTrue("one click does not open", opened.isEmpty())
        tree.clicked(step, 2)
        tree.clicked(step, 3)
        assertEquals(listOf("n1"), opened)
        tree.activate(step)   // Enter
        assertEquals(listOf("n1", "n1"), opened)
        tree.clicked(group, 1)
        assertEquals("a group still folds with one click", 1, tree.tree.rowCount)
    }

    fun testOtherTabsOpenWithOneClick() {
        side.show(docs("README.md"))
        side.clicked(side.tree.getPathForRow(0), 1)
        assertEquals(listOf("README.md"), opened)
    }
}
