package dev.kolektyv.phpstorm

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/** The tab «Development plan» with a server that answers when the test says so. */
class RoadmapPaneTest : BasePlatformTestCase(), RoadmapHost {
    private val answers = mutableListOf<(String, RoadmapState) -> Unit>()
    private val actions = mutableListOf<(String?) -> Unit>()
    private val titles = mutableListOf<Int>()

    override fun loadRoadmap(done: (String, RoadmapState) -> Unit) {
        answers += done
    }

    override fun changeRoadmap(projectId: String, call: (CollectiveApi, String) -> Unit, done: (String?) -> Unit) {
        actions += done
    }

    override fun openTask(task: TaskRef) = Unit

    override fun openStep(task: TaskRef, stepId: String) = Unit

    override fun setUp() {
        super.setUp()
        I18n.override = "uk"
    }

    override fun tearDown() {
        try {
            I18n.override = null
        } finally {
            super.tearDown()
        }
    }

    private val pay = RoadmapItem("pay", "shop", "Оплата", "active", suggest = "done")
    private val plan = RoadmapVersion("7", 21, "2026-12-16T16:00:00+00:00", "", emptyList(),
        listOf(RoadmapItem("shop", null, "Ядро продажу", "active", total = 2, done = 1, items = listOf(pay, RoadmapItem("tax", "shop", "Податки", "done")))))
    private val ready = RoadmapState(Roadmap(plan, null, "submitted", 1, null, 3, false))
    private val withDraft = RoadmapState(ready.map!!.copy(draft = plan.copy(id = "8", version = 22)))

    private fun pane() = RoadmapPane(project, this) { titles += it }

    private fun RoadmapPane.pick(text: String) {
        for (row in generateSequence(0) { it + 1 }.takeWhile { it < tree.tree.rowCount }) tree.tree.expandRow(row)
        val row = (0 until tree.tree.rowCount).last { text in tree.tree.getPathForRow(it).lastPathComponent.toString().substringBefore(", hint") }
        tree.tree.setSelectionRow(row)
    }

    fun testTheButtonsFollowTheSelectedItem() {
        val p = pane()
        assertEquals("nothing before the first answer", emptyList<String>(), p.shownButtons())
        p.bind("p1")
        answers.last()("p1", ready)
        assertEquals(listOf("Синхронізація", "Додати пункт"), p.shownButtons())
        p.pick("Оплата")
        assertEquals(listOf("Синхронізація", "Додати пункт", "Змінити пункт", "Позначити: зроблено", "Нова задача", "Прибрати пункт"), p.shownButtons())
        p.pick("Ядро продажу")
        assertFalse("an item with parts is not removed", "Прибрати пункт" in p.shownButtons())
    }

    fun testADraftIsDecidedButNotChanged() {
        val p = pane()
        p.bind("p1")
        answers.last()("p1", withDraft)
        assertEquals(1, titles.last())
        p.tree.tree.setSelectionRow(1)   // the first item of the draft
        assertEquals(listOf("Синхронізація", "Схвалити", "Відхилити", "Додати пункт"), p.shownButtons())
    }

    fun testAnAnswerOfTheOldProjectAndASecondActionAreDropped() {
        val p = pane()
        p.bind("p1")
        val old = answers.last()
        p.bind("p2")
        old("p1", ready)
        assertEquals("the plan of another project is not shown", 0, p.tree.tree.rowCount)
        answers.last()("p2", ready)
        p.send(mapOf("op" to "update"))
        p.send(mapOf("op" to "update"))
        assertEquals("one action at a time", 1, actions.size)
        assertEquals(emptyList<String>(), p.shownButtons())
        val before = answers.size
        actions.last()(null)
        assertEquals("the plan is read again after an action", before + 1, answers.size)
        assertEquals(listOf("Синхронізація", "Додати пункт"), p.shownButtons())
        p.bind(null)
        assertEquals(0, p.tree.tree.rowCount)
        assertEquals(0, titles.last())
    }

    /** A picture for a human: `KOLEKTYV_SHOT=<file.png>`. */
    fun testPicture() {
        val file = System.getenv("KOLEKTYV_SHOT") ?: return
        val p = pane()
        p.bind("p1")
        answers.last()("p1", System.getenv("KOLEKTYV_SHOT_JSON")?.let { RoadmapState(RoadmapJson.parse(File(it).readText())) } ?: withDraft)
        p.pick(System.getenv("KOLEKTYV_SHOT_PICK") ?: "Оплата")
        p.setSize(620, 900)
        fun layout(c: java.awt.Component) {
            c.doLayout()
            (c as? java.awt.Container)?.components?.forEach(::layout)
        }
        repeat(3) { layout(p) }
        val image = BufferedImage(620, 900, BufferedImage.TYPE_INT_RGB)
        p.paint(image.createGraphics())
        ImageIO.write(image, "png", File(file))
    }
}
