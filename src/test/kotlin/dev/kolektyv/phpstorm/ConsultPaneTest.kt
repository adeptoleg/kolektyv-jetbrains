package dev.kolektyv.phpstorm

import com.intellij.testFramework.fixtures.BasePlatformTestCase

/** The tab «Consultant» with a server that answers when the test says so. */
class ConsultPaneTest : BasePlatformTestCase(), ConsultHost {
    private val answers = mutableListOf<(String, ConsultState) -> Unit>()
    private val sent = mutableListOf<Pair<String, String>>()
    private val results = mutableListOf<(String?) -> Unit>()

    override fun loadConsult(done: (String, ConsultState) -> Unit) {
        answers += done
    }

    override fun askConsult(projectId: String, question: String, done: (String?) -> Unit) {
        sent += projectId to question
        results += done
    }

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

    private fun bound(id: String?) = SideState(emptyList(), null, bound = id != null, projectId = id)

    private val json = """{"data":{"state":"answered","task_id":"t","talk":[{"id":5,"question":"перше?","answer":"раз","at":"x"},{"id":9,"question":"друге?","answer":null,"at":"x"}]}}"""

    fun testTheNewestQuestionIsFirstAndAMissingAnswerIsSaid() {
        val c = ConsultJson.parse(json)
        assertEquals(listOf(5L, 9L), c.talk.map { it.id })
        val text = ConsultRules.transcript(c)
        assertTrue(text, text.startsWith("» друге?\n\nВідповіді немає"))
        assertTrue(text, text.endsWith("» перше?\n\nраз"))
        assertTrue(ConsultRules.transcript(c.copy(state = "working")).startsWith("» друге?\n\nЧитає код…"))
        assertEquals("none", ConsultJson.parse("""{"data":{"state":"none","task_id":null,"talk":[]}}""").state)
        assertTrue("hidden characters are shown", "⟦U+200B⟧" in ConsultRules.transcript(Consultation("answered", listOf(ConsultTurn(1, "a", "b\u200Bc")))))
    }

    fun testOneQuestionAtATimeAndTheTextStaysAfterARefusal() {
        val p = ConsultPane(this)
        p.question.text = "де права?"
        assertFalse("no project", p.ask.isEnabled)
        p.update(bound("p1"))
        assertTrue(p.ask.isEnabled)
        p.send()
        p.send()
        assertEquals(listOf("p1" to "де права?"), sent)
        assertFalse(p.ask.isEnabled)
        results.last()("Консультант ще відповідає")
        assertEquals("де права?", p.question.text)
        assertTrue(p.note.text, "ще відповідає" in p.note.text)
        p.send()
        results.last()(null)
        assertEquals("", p.question.text)
        answers.last()("p1", ConsultState(Consultation("working", listOf(ConsultTurn(1, "де права?", null)))))
        p.question.text = "ще?"
        assertFalse("the consultant still answers", p.ask.isEnabled)
        // the answer comes before the session ends: it shows at once, the next question waits
        answers.last()("p1", ConsultState(ConsultJson.parse("""{"data":{"state":"answered","pending":true,"talk":[{"id":1,"question":"де права?","answer":"тут"}]}}""")))
        assertTrue("тут" in p.answers.text)
        assertFalse(p.ask.isEnabled)
        answers.last()("p1", ConsultState(Consultation("answered", listOf(ConsultTurn(1, "де права?", "тут")))))
        assertTrue(p.ask.isEnabled)
        assertTrue("тут" in p.answers.text)
    }

    fun testAnotherProjectDropsTheTalkAndLateAnswers() {
        val p = ConsultPane(this)
        p.update(bound("p1"))
        p.question.text = "перше"
        p.send()
        p.load()
        val late = answers.last()
        p.update(bound("p2"))
        late("p1", ConsultState(Consultation("answered", listOf(ConsultTurn(1, "чуже", "чуже")))))
        assertEquals("", p.answers.text)
        results.last()("чужа відмова")
        assertFalse("чужа" in p.note.text)
        assertEquals("the typed question stays", "перше", p.question.text)
        assertTrue(p.ask.isEnabled)
        p.load()
        answers.last()("p2", ConsultState(error = "сервер старіший"))
        assertTrue("старіший" in p.note.text)
        p.update(bound(null))
        assertFalse(p.ask.isEnabled)
    }
}
