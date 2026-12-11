package dev.kolektyv.phpstorm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Knowledge of a project in the panel: the server answer, the steps, the Markdown files, «already exists». */
class KnowledgeTest {
    private val json = """
        {"data":{"state":"drafts",
          "active":{"humans":{"id":3,"audience":"humans","version":1,"status":"active","body":"# Old","diagram":null},"models":null},
          "drafts":[{"id":7,"audience":"humans","version":2,"status":"draft","body":"# Що це\nДемо","diagram":"flowchart LR\n a-->b"},
                    {"id":8,"audience":"models","version":2,"status":"draft","body":"Purpose: demo.","diagram":""}],
          "session":{"status":"failed","model":"haiku"}}}
    """.trimIndent()

    @Test
    fun parsesTheKnowledgeOfAProject() {
        val k = KnowledgeJson.parse("p1", json)
        assertEquals("drafts", k.state)
        assertEquals(listOf(3L), k.active.map { it.id })
        assertEquals(listOf(7L, 8L), k.drafts.map { it.id })
        assertNull("an empty diagram is none", k.drafts[1].diagram)
        assertTrue(k.failed)
        // no data / unknown shape: nothing known, never a crash
        val empty = KnowledgeJson.parse("p1", "{}")
        assertEquals("none", empty.state)
        assertTrue(empty.active.isEmpty() && empty.drafts.isEmpty() && !empty.failed)
    }

    @Test
    fun stepsFollowTheStateOfKnowledge() {
        fun k(state: String) = Knowledge("p", state, emptyList(), emptyList(), false)
        assertEquals(SetupStep.COLLECT_KNOWLEDGE, KnowledgeRules.step(k("none")))
        assertEquals(SetupStep.REVIEW_DRAFTS, KnowledgeRules.step(k("drafts")))
        assertEquals(SetupStep.OPEN_KNOWLEDGE, KnowledgeRules.step(k("ready")))
        assertEquals(SetupStep.NONE, KnowledgeRules.step(k("collecting")))
        assertEquals(SetupStep.NONE, KnowledgeRules.step(null))
        // asked often while it is collected, rarely once approved
        assertTrue(KnowledgeRules.pollMs("collecting") < KnowledgeRules.pollMs("drafts"))
        assertTrue(KnowledgeRules.pollMs("drafts") < KnowledgeRules.pollMs("ready"))
    }

    @Test
    fun knowledgeStateAsksAgainWhenDueOrForAnotherProject() {
        val s = KnowledgeState()
        assertTrue(s.due("p", 1, 0))
        s.loaded(Knowledge("p", "ready", emptyList(), emptyList(), false), 1, 1_000)
        assertFalse(s.due("p", 1, 2_000))
        assertTrue("another project at once", s.due("q", 1, 2_000))
        // review of PR #8: a new connection (another server, the same project id) asks at once, not in 5 minutes
        assertTrue("another connection at once", s.due("p", 2, 2_000))
        assertTrue(s.due("p", 1, 1_000 + KnowledgeRules.pollMs("ready")))
        s.invalidate()
        assertTrue("after a decision at once", s.due("p", 1, 2_000))
    }

    @Test
    fun aDocumentOpensAsMarkdownWithItsDiagram() {
        val k = KnowledgeJson.parse("p1", json)
        assertEquals("# Що це\nДемо\n\n```mermaid\nflowchart LR\n a-->b\n```\n", KnowledgeFiles.text(k.drafts[0]))
        assertEquals("```text\nPurpose: demo.\n```\n", KnowledgeFiles.text(k.drafts[1]))   // for models: verbatim
        val name = KnowledgeFiles.name("a/b:c<script>", k.drafts[0])
        assertTrue(name, name.endsWith(".md"))
        assertFalse("no path separators from the server name: $name", name.contains('/') || name.contains('\\') || name.contains(':'))
    }

    @Test
    fun aProjectOfTheSameNameIsFound() {
        val projects = listOf(
            KolektyvProject("1", "calculacore", "calculacore", "/home/u/Projects/calculacore-collective"),
            KolektyvProject("2", "kredenc", "Kredenc", "/w/kredenc"),
        )
        assertEquals("calculacore", ScopeRules.sameName(projects, "calculacore")?.slug)
        assertEquals("kredenc", ScopeRules.sameName(projects, " kredenc ")?.slug)
        assertEquals("calculacore", ScopeRules.sameName(projects, "CalculaCore")?.slug)
        assertNull(ScopeRules.sameName(projects, "calculacore 2"))
        assertEquals("my-shop-2", ScopeRules.slugOf(" My Shop 2 "))
    }
}
