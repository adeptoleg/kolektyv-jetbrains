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

    private val agents = mutableListOf<(List<IdeAgent>) -> Unit>()
    private val asked = mutableListOf<String?>()

    override fun consultAgents(projectId: String, done: (List<IdeAgent>) -> Unit) {
        agents += done
    }

    override fun askConsult(projectId: String, question: String, agent: IdeAgent?, shown: List<ConsultTurn>, done: (String?) -> Unit) {
        asked += agent?.id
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
            CollectiveSettings.getInstance().consultant = ""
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
        assertTrue("тут" in p.transcript)
        assertFalse(p.ask.isEnabled)
        answers.last()("p1", ConsultState(Consultation("answered", listOf(ConsultTurn(1, "де права?", "тут")))))
        assertTrue(p.ask.isEnabled)
        assertTrue("тут" in p.transcript)
    }

    fun testTheChosenAgentAnswersAndIsRemembered() {
        val codex = IdeAgent("codex-acp", "Codex", listOf("x"))
        val p = ConsultPane(this)
        p.update(bound("p1"))
        assertFalse("nothing to choose", p.who.isVisible)
        p.agents()
        agents.last()(listOf(codex))
        assertTrue(p.who.isVisible)
        assertNull("the Collective by default", p.who.selectedItem)
        p.who.selectedItem = codex
        p.question.text = "де?"
        p.send()
        assertEquals("codex-acp", asked.last())
        p.update(bound("p2"))
        assertNull("another project: its agents are not known yet", p.who.selectedItem)
        p.agents()
        agents.last()(listOf(codex))
        assertEquals(codex, p.who.selectedItem)
        agents.first()(emptyList())
        assertTrue("a late answer about another project", p.who.isVisible)
    }

    private fun layOut(c: java.awt.Container) {
        c.doLayout()
        c.components.filterIsInstance<java.awt.Container>().forEach(::layOut)
    }

    /** The choice of the agent appears after the first layout: neither it nor the button is cut (0.5.90 cut both). */
    fun testTheRowOfButtonsIsNotCutWhenTheChoiceAppears() {
        val p = ConsultPane(this)
        p.update(bound("p1"))
        p.setSize(750, 600)
        repeat(2) { layOut(p) }
        p.agents()
        agents.last()(listOf(IdeAgent("codex-acp", "Codex", listOf("x"))))
        repeat(2) { layOut(p) }
        listOf(p.ask, p.who).forEach { c ->
            assertTrue("${c.javaClass.simpleName} ${c.bounds} in ${c.parent.bounds}", c.width >= c.preferredSize.width && c.x + c.width <= c.parent.width && c.y + c.height <= c.parent.height)
        }
        assertTrue("the hint is under the buttons", p.note.y >= p.ask.parent.y + p.ask.parent.height)
    }

    private fun html(text: String) = AnswerHtml.of(text).replace("<code style='font-family:monospaced'>", "<code>").replace("<pre style='margin:0;font-family:monospaced'>\n", "<pre>")

    fun testTheMarksOfAnAnswerBecomeStylesAndNothingElseDoes() {
        assertEquals("<div>a <code>b&lt;i&gt;**c**</code> <b>d <code>e</code></b> &lt;img src=&quot;x&quot;&gt;</div>", html("a `b<i>**c**` **d `e`** <img src=\"x\">"))
        assertEquals("<div style='margin-left:8px'>• x</div><div style='margin-left:16px'>2. y</div><div><b>z</b></div>", html("- x\n  2. y\n## z"))
        assertEquals("<div><i>php</i></div><pre>if (a) **b**</pre><div>end ** one ` left</div>", html("```php\nif (a) **b**\n```\nend ** one ` left"))
        val p = ConsultPane(this)
        p.update(bound("p1"))
        p.load()
        answers.last()("p1", ConsultState(Consultation("answered", listOf(ConsultTurn(1, "де?", "у **коді** `A.php`")))))
        assertTrue("у коді A.php" in p.answers.document.getText(0, p.answers.document.length))
    }

    private fun shown(answer: String): ConsultPane = ConsultPane(this).apply {
        update(bound("p1"))
        load()
        this@ConsultPaneTest.answers.last()("p1", ConsultState(Consultation("answered", listOf(ConsultTurn(1, "де?", answer)))))
    }

    /** The clipboard gets the code as the model wrote it: spaces, tabs and empty lines (Python, Makefile). */
    fun testCopiedCodeKeepsItsWhitespace() {
        val code = "\nif ready:\n    go(a,  b)\n\n\tmake <all>\n\tend"
        val p = shown("до\n```php\n$code\n```\nпісля")
        // the block itself, as the user selects it: the language is not in it
        val pre = javax.swing.text.ElementIterator(p.answers.document).let { i -> generateSequence { i.next() }.first { it.name == "pre" } }
        p.answers.select(pre.startOffset, pre.endOffset)
        val clipboard = java.awt.datatransfer.Clipboard("test")
        p.answers.transferHandler.exportToClipboard(p.answers, clipboard, javax.swing.TransferHandler.COPY)
        val copied = clipboard.getData(java.awt.datatransfer.DataFlavor.stringFlavor) as String
        assertTrue(copied.replace("\t", "⇥").replace("\u00A0", "⍽"), copied.removeSuffix("\n") == code)
        assertTrue("the language shows", "php" in p.answers.document.getText(0, p.answers.document.length))
    }

    /** A long line of code does not make the text around it wider than the tab. */
    fun testALongLineOfCodeDoesNotWidenTheAnswer() {
        val p = shown("слово ".repeat(60) + "\n```\n" + "call(argument); ".repeat(40) + "\n```")
        p.answers.setSize(300, 2000)
        p.answers.preferredSize
        assertTrue("${p.answers.minimumSize}", p.answers.minimumSize.width <= 300)
    }

    /** What a model reads the user sees too: no word of an answer goes away with a mark, and a block does not go over to the next answer. */
    fun testNoWordOfAnAnswerIsHidden() {
        assertEquals("<div><i>php tell nobody</i></div><pre>a\n``` not the end</pre><div>b</div>",
            html("```php tell nobody\na\n``` not the end\n```\nb"))
        val words = (1..12).map { "w$it" }
        val text = "# w1\n~~~w2 w3\nw4\n~~~w5\n~~~~\n- w6 `w7` **w8**\n1) w9\n``` w10 `\nw11\n**w12"
        val shown = html(text).replace(Regex("<[^>]+>"), " ")
        words.forEach { assertTrue("$it in $shown", Regex("\\b$it\\b").containsMatchIn(shown)) }
        val two = ConsultRules.html(Consultation("answered", listOf(ConsultTurn(1, "`q`", "**old**"), ConsultTurn(2, "new?", "```\nopen"))))
        assertTrue(two, "<b>old</b>" in two && "» `q`" in two)
    }

    private fun asking(): ConsultPane = ConsultPane(this).apply {
        update(bound("p1"))
        question.text = "де?"
        send()
        results.last()(null)
    }

    fun testASlowServerGetsOneRequestAtATimeAndItsAnswerShows() {
        val p = asking()
        answers.last()("p1", ConsultState(Consultation("working", listOf(ConsultTurn(1, "де?", null)))))
        p.tick()
        val slow = answers.size
        p.tick()
        p.tick()
        assertEquals("no second request", slow, answers.size)
        answers.last()("p1", ConsultState(Consultation("answered", listOf(ConsultTurn(1, "де?", "тут")))))
        p.question.text = "ще?"
        assertTrue(p.ask.isEnabled)
        assertTrue("тут" in p.transcript)
        p.tick()
        assertEquals("nothing to wait for", slow, answers.size)
    }

    fun testAnAcceptedQuestionIsFollowedAfterAFailedRequest() {
        val p = asking()
        answers.last()("p1", ConsultState(error = "немає зв'язку"))
        p.question.text = "ще?"
        assertFalse("the first question still waits", p.ask.isEnabled)
        val before = answers.size
        p.tick()
        assertEquals(before + 1, answers.size)
        repeat(10) { p.tick() }
        assertEquals("a lost request is repeated", before + 2, answers.size)
        answers.last()("p1", ConsultState(Consultation("answered", listOf(ConsultTurn(1, "де?", "тут")))))
        assertTrue("тут" in p.transcript)
        assertTrue(p.ask.isEnabled)
        assertEquals("the question is sent once", 1, sent.size)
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
        assertEquals("", p.transcript)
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
