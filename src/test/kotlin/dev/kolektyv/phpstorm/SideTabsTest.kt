package dev.kolektyv.phpstorm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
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

    /** «folder/ > child» lines of a tree, to compare it at a glance. */
    private fun <T> lines(nodes: List<SideNode<T>>, indent: String = ""): List<String> =
        nodes.flatMap { listOf(indent + it.text) + lines(it.children, "$indent  ") }

    @Test
    fun documentsAreFoldersAndFiles() {
        val tree = SideRules.docs(listOf("CLAUDE.md", "README.md", "docs/vision.md", "docs/legacy/README.md", "docs/Api.md"))
        assertEquals(
            listOf("Правила", "  CLAUDE.md", "docs", "  legacy", "    README.md", "  Api.md", "  vision.md", "README.md"),
            lines(tree),
        )
        assertEquals("a file opens by its whole path", "docs/legacy/README.md", tree[1].children[0].children[0].open)
        assertEquals("a folder opens nothing", null, tree[1].open)
        assertTrue(SideRules.docs(emptyList()).isEmpty())
    }

    private val structure = StructureJson.parse(
        """{"data":{"map":"Top-level directories: app/","diagram":"flowchart LR\n  a --> b","modules":[{"path":"app/Services","files":3},{"path":"app/Models","files":2}],
        "links":[{"from":"app/Services","to":"app/Models","count":5}],
        "models":[{"class":"App\\Models\\Shop\\Order","table":"orders","columns":[{"name":"id","type":"integer","pk":true},{"name":"note","type":"text","null":true}],
        "relations":[{"name":"user","type":"BelongsTo","related":"App\\Models\\User"}]}]}}""",
    )

    @Test
    fun knowledgeListsDraftsFirstThenTheStructure() {
        val k = Knowledge("p", "drafts", listOf(doc(1, "humans", "active")), listOf(doc(2, "models", "draft")), false)
        val tree = SideRules.knowledge(k, StructureState.Known(structure))
        assertEquals(
            listOf(
                "Опис проєкту", "  для моделей, v2", "  для людей, v2", "Карта проєкту", "Схема модулів",
                "Модулі", "  app/Services", "    → app/Models", "  app/Models", "    ← app/Services", "Моделі даних", "  Shop\\Order",
            ),
            lines(tree),
        )
        assertEquals("чернетка, чекає вашого рішення", tree[0].children[0].hint)
        assertEquals(KnowledgeTarget.About(k.drafts[0]), tree[0].children[0].open)
        val page = (tree.last().children[0].open as KnowledgeTarget.Show).page
        assertEquals("Order", page.name)
        assertTrue(page.text, listOf("orders", "id integer PK", "note text nullable", "user() BelongsTo → App\\Models\\User").all { it in page.text })
        assertTrue(StructurePages.diagram(structure)!!.text.startsWith("```mermaid\nflowchart LR"))
        assertEquals("a diagram that closes its fence is not shown", null, StructurePages.diagram(structure.copy(diagram = "a\n```\n<script>")))
    }

    @Test
    fun knowledgeWithoutTheStructureSaysWhy() {
        assertTrue(SideRules.knowledge(null, StructureState.Unknown).isEmpty())
        assertEquals(listOf("оновіть"), lines(SideRules.knowledge(null, StructureState.Failed("оновіть"))))
    }

    @Test
    fun planningShowsWhatWaitsAndWhatDoesNotRunYet() {
        val p = PlanningJson.parse(
            """{"data":{"waiting":[{"kind":"question","task_id":"t1","task":"Оплата","project":"Shop","text":"Яка назва?"},{"kind":"plan","task_id":"t2","task":"Звіт","project":"Shop","text":"Звіт"}],
            "tasks":[{"id":"t2","title":"Звіт","status":"plan_review","project":"Shop","nodes":2,"open_questions":0}]}}""",
        )
        val tree = SideRules.planning(PlanningState.Known(p), everywhere = false)
        assertEquals(listOf("Чекає вашого рішення", "  Питання: Яка назва?", "  План: Звіт", "Ще не у виконанні", "  Звіт"), lines(tree))
        assertEquals(TaskRef("t1", "Оплата"), tree[0].children[0].open)
        assertEquals(listOf("Оплата", null), tree[0].children.map { it.hint })
        assertEquals("Оплата · Shop", SideRules.planning(PlanningState.Known(p), everywhere = true)[0].children[0].hint)
        assertEquals(1, SideRules.planning(PlanningState.OldServer, false).size)
        assertTrue(SideRules.planning(PlanningState.Known(Planning(emptyList(), emptyList())), false).isEmpty())
    }

    @Test
    fun planningShowsTheWorkAsATreeDownToTheSteps() {
        val p = PlanningJson.parse(
            """{"data":{"waiting":[],"tasks":[],"work_truncated":true,
            "active":[{"id":"t1","title":"Оплата","status":"paused","project":"Shop","steps":[{"id":"n1","title":"Кошик","status":"split","attempts":3,
              "steps":[{"id":"n2","title":"Сума","status":"done","attempts":1,"steps":[]}]}],"iterations":[{"id":"t2","title":"Зауваження","status":"draft","steps":[],"iterations":[]}]}],
            "done":[{"id":"t3","title":"Звіт","status":"done","steps":[],"iterations":[]}]}}""",
        )
        val tree = SideRules.planning(PlanningState.Known(p), everywhere = false)
        assertEquals(listOf("У роботі, на паузі, з помилкою", "Завершено", "Старіші задачі — на вебсторінці Колективу"), tree.map { it.text })
        val task = tree[0].children[0]
        assertEquals(listOf("Кошик", "Зауваження"), task.children.map { it.text })
        assertEquals("split · 3", task.children[0].hint)
        assertEquals("a step knows its task and the state of the task", TaskRef("t1", "Оплата", "paused", "n2"), task.children[0].children[0].open)
        assertEquals(TaskRef("t2", "Зауваження", "draft"), task.children[1].open)
    }

    @Test
    fun theTreeStartsPausesAndResumesButDoesNotApprove() {
        assertEquals(listOf("plan", "pause", "pause", "resume", null, null, null),
            listOf("draft", "planning", "running", "paused", "plan_review", "done", null).map { Decisions.fromTree(it) })
    }

    @Test
    fun aStepPageShowsTheModelTextsInFences() {
        val json = """{"data":{"id":"t1","nodes":[{"id":"n1","title":"Кошик","status":"done","attempts":2,"goal":"Порахувати ``` суму","definition_of_done":null,"verify_command":"make test"}]}}"""
        val s = StepPage.parse(json, "n1", listOf(FeedEvent(5, "verify", "worker", "x", "перевірка пройшла", "2026-12-16T10:11:12Z")))!!
        val text = StepPage.page(s).text
        assertTrue(text, "````text\nПорахувати ``` суму\n````" in text)
        assertTrue(text, "## Перевірка\n\n```text\nmake test" in text && "2026-12-16 10:11  worker  перевірка пройшла" in text)
        assertFalse("an empty field has no section", "Готово, коли" in text)
        assertNull(StepPage.parse(json, "n9", emptyList()))
    }

    /** Review of #16: the task list works, `/planning` answers 500 → 200 with a question → 500 → 200 without questions. */
    @Test
    fun aPlanningFailureIsSaidAndKeepsTheLastLists() {
        fun error(): Planning = throw CollectiveApiException(500, "server_error", "HTTP 500")
        val question = Planning(listOf(PlanningItem("question", "t1", "Оплата", "Яка назва?", null)), emptyList())
        fun shown(s: PlanningState) = SideRules.planningTitle("Планування", s) to lines(SideRules.planning(s, false))

        val first = PlanningState.of { error() }.after(PlanningState.Unknown)
        assertEquals("Планування (?)" to listOf("Помилка: HTTP 500"), shown(first))
        val second = PlanningState.of { question }.after(first)
        assertEquals("Планування (1)" to listOf("Чекає вашого рішення", "  Питання: Яка назва?"), shown(second))
        val third = PlanningState.of { error() }.after(second)
        assertEquals("a draft of the plan waits too", "Планування (2?)", SideRules.planningTitle("Планування", third, 1))
        assertEquals("Планування (1?)" to listOf("Помилка: HTTP 500", "Чекає вашого рішення", "  Питання: Яка назва?"), shown(third))
        assertEquals("a second failure keeps them too", shown(third), shown(PlanningState.of { error() }.after(third)))
        assertEquals("Планування" to emptyList<String>(), shown(PlanningState.of { Planning(emptyList(), emptyList()) }.after(third)))
        assertEquals(PlanningState.OldServer, PlanningState.of { throw CollectiveApiException(404, "not_found", "x") }.after(third))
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
