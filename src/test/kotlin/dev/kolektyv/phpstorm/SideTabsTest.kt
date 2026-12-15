package dev.kolektyv.phpstorm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** The tabs «Уроки» and «Документація»: what they list and how many wait for the user. */
class SideTabsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun doc(id: Long, audience: String, status: String) = KnowledgeDoc(id, audience, 2, status, "text", null)

    @Test
    fun documentsListDraftsFirstThenRulesAndFiles() {
        val k = Knowledge("p", "drafts", listOf(doc(1, "humans", "active")), listOf(doc(2, "models", "draft")), false)
        val rows = SideRules.docs(k, listOf("CLAUDE.md", "README.md", "docs/vision.md"))
        assertEquals(
            listOf("Опис проєкту", "для моделей, v2", "для людей, v2", "Правила", "CLAUDE.md", "Документація", "README.md", "docs/vision.md"),
            rows.map { it.text },
        )
        assertEquals(listOf(0, 3, 5), rows.indices.filter { rows[it].header })
        assertEquals("чернетка, чекає вашого рішення", rows[1].hint)
        assertEquals(DocTarget.About(k.drafts[0]), rows[1].open)
        assertEquals(DocTarget.File("docs/vision.md"), rows[7].open)
    }

    @Test
    fun filesShowWithoutKnowledgeAndNothingIsEmpty() {
        assertEquals(listOf("Документація", "README.md"), SideRules.docs(null, listOf("README.md")).map { it.text })
        assertTrue(SideRules.docs(null, emptyList()).isEmpty())
    }

    @Test
    fun theTitleSaysHowManyWait() {
        val k = Knowledge("p", "drafts", listOf(doc(1, "humans", "active")), listOf(doc(2, "models", "draft"), doc(3, "humans", "draft")), false)
        assertEquals("only drafts wait", 2, SideState(emptyList(), k).docsWaiting)
        assertEquals("Уроки (2)", SideRules.title("Уроки", 2))
        assertEquals("Уроки", SideRules.title("Уроки", 0))
    }

    @Test
    fun scanTakesMarkdownOfTheRootAndDocsOnly() {
        val root = tmp.newFolder("project")
        listOf("README.md", "CLAUDE.md", "notes.txt", "docs/a.md", "docs/deep/b.MD", "docs/.hidden/c.md", "docs/node_modules/d.md", "vendor/x/e.md")
            .forEach { File(root, it).apply { parentFile.mkdirs() }.writeText("x") }
        assertEquals(listOf("CLAUDE.md", "README.md", "docs/a.md", "docs/deep/b.MD"), DocFiles.scan(root.toPath()))
        assertEquals(emptyList<String>(), DocFiles.scan(root.toPath().resolve("absent")))
    }

    @Test
    fun scanNeverLeavesTheProject() {
        val outside = tmp.newFolder("outside")
        File(outside, "secret.md").writeText("x")
        val root = tmp.newFolder("project")
        File(root, "AGENTS.md").writeText("x")
        Files.createSymbolicLink(root.toPath().resolve("CLAUDE.md"), root.toPath().resolve("AGENTS.md"))
        Files.createSymbolicLink(root.toPath().resolve("link.md"), outside.toPath().resolve("secret.md"))
        Files.createSymbolicLink(root.toPath().resolve("docs"), outside.toPath())
        assertEquals("a link inside the project stays", listOf("AGENTS.md", "CLAUDE.md"), DocFiles.scan(root.toPath()))
    }
}
