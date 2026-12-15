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
}
