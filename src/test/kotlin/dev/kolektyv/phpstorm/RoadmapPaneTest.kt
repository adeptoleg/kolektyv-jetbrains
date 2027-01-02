package dev.kolektyv.phpstorm

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/** The tab «Planning» with a server that answers when the test says so. */
class RoadmapPaneTest : BasePlatformTestCase(), RoadmapHost, RoadmapDialogs {
    private val answers = mutableListOf<(String, RoadmapState) -> Unit>()
    private val actions = mutableListOf<(String?) -> Unit>()
    private val calls = mutableListOf<(CollectiveApi, String) -> Unit>()
    private val forms = mutableListOf<RoadmapForm>()
    private val pages = mutableListOf<Page>()
    private val errors = mutableListOf<String>()
    /** What happens while a dialog is open, and the answer of the user. */
    private var onForm: (RoadmapForm) -> RoadmapForm? = { null }
    private var whileAsked: () -> Unit = {}

    override fun form(was: RoadmapItem?, form: RoadmapForm, parents: List<Pair<Int, RoadmapItem>>): RoadmapForm? {
        forms += form
        return onForm(form)
    }

    override fun reason(text: String, title: String, optional: Boolean): String? {
        whileAsked()
        return if (optional) "" else "зайве"
    }

    override fun confirm(text: String, title: String): Boolean {
        whileAsked()
        return true
    }

    private val approvals = mutableListOf<String>()

    override fun approve(question: String, text: String): Boolean {
        approvals += text
        return true
    }

    override fun error(text: String) {
        errors += text
    }

    override fun page(page: Page) {
        pages += page
    }

    private val offers = mutableListOf<ProposalPage>()

    override fun offer(page: Page, offer: ProposalPage) {
        pages += page
        offers += offer
    }

    private val titles = mutableListOf<Int>()

    override fun loadRoadmap(done: (String, RoadmapState) -> Unit) {
        answers += done
    }

    private val searches = mutableListOf<Pair<String, (String, RoadmapFound) -> Unit>>()

    override fun searchRoadmap(query: String, done: (String, RoadmapFound) -> Unit) {
        searches += query to done
    }

    override fun changeRoadmap(projectId: String, call: (CollectiveApi, String) -> Unit, done: (String?) -> Unit) {
        actions += done
        calls += call
    }

    override fun openTask(task: TaskRef) = Unit

    override fun openStep(task: TaskRef, stepId: String) = Unit

    override fun decideTask(task: TaskRef, decision: String) = Unit

    override fun chooseProject(anchor: javax.swing.JComponent) = Unit

    override fun setUp() {
        super.setUp()
        I18n.override = "uk"
    }

    override fun tearDown() {
        try {
            I18n.override = null
            CollectiveSettings.getInstance().loadState(CollectiveSettings.State())
        } finally {
            super.tearDown()
        }
    }

    private val pay = RoadmapItem("pay", "shop", "Оплата", "active", suggest = "done")
    private val plan = RoadmapVersion("7", 21, "2026-12-16T16:00:00+00:00", "", emptyList(),
        listOf(RoadmapItem("shop", null, "Ядро продажу", "active", total = 2, done = 1, items = listOf(pay, RoadmapItem("tax", "shop", "Податки", "done")))))
    private val ready = RoadmapState(Roadmap(plan, null, "submitted", 1, null, 3, true))
    private val withDraft = RoadmapState(ready.map!!.copy(draft = plan.copy(id = "8", version = 22)))

    private fun pane() = RoadmapPane(project, this, this) { titles += it }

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
        assertEquals(listOf("Синхронізація", "Додати пункт", "Змінити пункт", "Позначити: зроблено", "Нова задача", "Прибрати пункт", "Копіювати посилання"), p.shownButtons())
        p.pick("Ядро продажу")
        assertFalse("an item with parts is not removed", "Прибрати пункт" in p.shownButtons())
    }

    private fun RoadmapPane.rows(): List<String> =
        (0 until tree.tree.rowCount).map { tree.tree.getPathForRow(it).lastPathComponent.toString().removePrefix("SideNode(text=").substringBefore(", hint") }

    fun testTheFilterOpensTheWayToWhatFitsAndIsRemembered() {
        val p = pane()
        assertFalse("no plan — nothing to filter", p.filter.isVisible)
        p.bind("p1")
        answers.last()("p1", ready)
        assertEquals("closed by default", listOf("План розвитку, редакція 21", "Ядро продажу"), p.rows())
        p.filter.selectedItem = RoadmapFilter.ACTIVE
        assertEquals(listOf("План розвитку, редакція 21", "Ядро продажу", "Оплата"), p.rows())
        p.tree.tree.collapseRow(1)
        p.load()
        answers.last()("p1", next(22))
        assertEquals("what the user closed stays closed", listOf("План розвитку, редакція 22", "Ядро продажу"), p.rows())

        val later = pane()
        assertEquals(RoadmapFilter.ACTIVE, later.filter.selectedItem)
        later.bind("p1")
        answers.last()("p1", ready)
        assertEquals(listOf("План розвитку, редакція 21", "Ядро продажу", "Оплата"), later.rows())
    }

    private fun scored(version: Int, tax: Int, facts: Boolean = true) = RoadmapState(ready.map!!.copy(active = plan.copy(version = version, facts = facts,
        items = listOf(plan.items[0].copy(items = listOf(pay.copy(benefit = 60), plan.items[0].items[1].copy(benefit = tax)))))))

    private fun RoadmapPane.selected(): String? = tree.tree.selectionPath?.lastPathComponent?.toString()?.removePrefix("SideNode(text=")?.substringBefore(", hint")

    fun testTheOrderAndTheSelectedItemOutliveANewPlan() {
        val p = pane()
        p.bind("p1")
        answers.last()("p1", scored(21, 40))
        p.pick("Оплата")
        p.order.selectedItem = PlanOrder.BENEFIT
        assertEquals(listOf("План розвитку, редакція 21", "Оплата", "Податки", "Ядро продажу"), p.rows())
        assertEquals("the same item in the flat list", "Оплата", p.selected())
        p.load()
        answers.last()("p1", scored(22, 90))
        assertEquals(listOf("План розвитку, редакція 22", "Податки", "Оплата", "Ядро продажу"), p.rows())
        assertEquals("Оплата", p.selected())
        assertTrue("Змінити пункт" in p.shownButtons())

        val later = pane()
        later.bind("p1")
        answers.last()("p1", scored(22, 90))
        assertEquals("remembered", p.rows(), later.rows())
        p.tree.tree.collapseRow(0)
        p.tree.tree.expandRow(0)
        p.pick("Оплата")
        p.order.selectedItem = PlanOrder.PLAN
        assertEquals("Оплата", p.selected())
        assertEquals("its section is open", listOf("План розвитку, редакція 22", "Ядро продажу", "Оплата", "Податки"), p.rows())
    }

    fun testTheFiltersAreResetByOneButtonAndTheOrderStays() {
        val p = pane()
        p.bind("p1")
        answers.last()("p1", scored(21, 40))
        assertFalse("Скинути фільтри" in p.shownButtons())
        p.order.selectedItem = PlanOrder.BENEFIT
        assertFalse("an order hides nothing", "Скинути фільтри" in p.shownButtons())
        p.benefit.selectedItem = PlanBenefit.HIGH
        p.filter.selectedItem = RoadmapFilter.ACTIVE
        assertEquals(listOf("План розвитку, редакція 21", "Таких пунктів у плані немає"), p.rows())
        assertTrue("Скинути фільтри" in p.shownButtons())
        p.resetFilters()
        assertEquals(listOf("План розвитку, редакція 21", "Оплата", "Податки", "Ядро продажу"), p.rows())
        assertEquals(listOf(RoadmapFilter.ALL, PlanBenefit.ANY, PlanOrder.BENEFIT),
            CollectiveSettings.getInstance().let { listOf(it.planFilter, it.planBenefit, it.planOrder) })
        assertFalse("Скинути фільтри" in p.shownButtons())
    }

    fun testAnOlderServerLeavesTheTabAsItWasAndTheChoiceWaits() {
        CollectiveSettings.getInstance().planOrder = PlanOrder.BENEFIT
        CollectiveSettings.getInstance().planPeriod = PlanPeriod.ADDED_7
        val p = pane()
        p.bind("p1")
        answers.last()("p1", scored(21, 40, facts = false))
        assertEquals("the plan as before", listOf("План розвитку, редакція 21", "Ядро продажу"), p.rows())
        assertFalse(p.order.isEnabled || p.benefit.isEnabled || p.period.isEnabled)
        assertTrue(p.filter.isEnabled)
        assertEquals(PlanOrder.PLAN, p.order.selectedItem)
        assertTrue(p.order.toolTipText.contains("оновіть Колектив"))
        p.load()
        answers.last()("p1", scored(21, 40))
        assertEquals("a newer server: the choice is back", listOf<Any?>(PlanOrder.BENEFIT, PlanPeriod.ADDED_7), listOf(p.order.selectedItem, p.period.selectedItem))
        assertTrue(p.order.isEnabled && p.order.toolTipText == null)
    }

    fun testASearchShowsTheNewestAnswerAndAnEmptyFieldThePlan() {
        val p = pane()
        p.bind("p1")
        answers.last()("p1", ready)
        p.query.text = "опл"
        p.search()
        p.query.text = " податки "
        p.search()
        assertEquals(listOf("опл", "податки"), searches.map { it.first })
        searches[1].second("p1", RoadmapFound(setOf("tax")))
        searches[0].second("p1", RoadmapFound(setOf("pay")))
        assertEquals("a late answer is dropped", listOf("План розвитку, редакція 21", "Ядро продажу", "Податки"), p.rows())
        assertFalse(p.filter.isEnabled)
        p.load()
        answers.last()("p1", next(22))
        assertEquals("a new plan is searched again", 3, searches.size)
        searches[2].second("p1", RoadmapFound(error = "HTTP 500"))
        assertTrue("a failure shows the plan", p.filter.isEnabled)
        p.query.text = ""
        p.search()
        assertEquals("nothing is asked for an empty field", 3, searches.size)
        p.query.text = "опл"
        p.search()
        p.bind("p2")
        assertEquals("", p.query.text)
        answers.last()("p2", ready)
        searches[3].second("p1", RoadmapFound(setOf("tax")))
        assertTrue("an answer of the old project is dropped", p.filter.isEnabled)
    }

    /** Review of #23: the plan changed while the first search was on its way. */
    fun testAnAnswerAboutTheOldPlanIsDropped() {
        val p = pane()
        p.bind("p1")
        answers.last()("p1", ready)
        p.query.text = "податки"
        p.search()
        p.load()
        answers.last()("p1", next(22))
        assertEquals("the new plan is searched", 2, searches.size)
        searches[0].second("p1", RoadmapFound(setOf("pay")))
        assertTrue("the old answer shows nothing", p.filter.isEnabled)
        searches[1].second("p1", RoadmapFound(setOf("tax")))
        assertEquals(listOf("План розвитку, редакція 22", "Ядро продажу", "Податки"), p.rows())
    }

    /** Review of #23: the answer comes after the text changed and before the next search starts. */
    fun testAnAnswerAboutTheTextBeforeIsDropped() {
        val p = pane()
        p.bind("p1")
        answers.last()("p1", ready)
        p.query.text = "оплата"
        p.search()
        val before = p.rows()
        p.query.text = "податки"
        searches[0].second("p1", RoadmapFound(setOf("pay")))
        assertEquals("the tree did not change", before, p.rows())
        assertTrue(p.filter.isEnabled)
        p.search()
        searches[1].second("p1", RoadmapFound(setOf("tax")))
        assertEquals(listOf("План розвитку, редакція 21", "Ядро продажу", "Податки"), p.rows())
    }

    fun testATaskIsStartedAndOpenedFromTheSameTab() {
        val p = pane()
        val tasks = PlanningState.Known(Planning(emptyList(), listOf(PlanningTask("t9", "Звіт", "draft", null))))
        p.update(SideState(emptyList(), null, bound = true, planning = tasks, projectId = "p1"))
        answers.last()("p1", ready)
        p.pick("Звіт")
        assertEquals(listOf("Синхронізація", "Додати пункт", "Запустити планування", "Відкрити у вкладці"), p.shownButtons())
        p.pick("Оплата")
        assertFalse("Відкрити у вкладці" in p.shownButtons())
    }

    /** The plan could not be read again, but the list of tasks is new: one line, with the action that fits now. */
    fun testATaskOfAnOldPlanShowsItsStateOfNow() {
        val p = pane()
        fun side(status: String) = SideState(emptyList(), null, bound = true, projectId = "p1",
            planning = PlanningState.Known(Planning(emptyList(), emptyList(), listOf(PlanningTask("t1", "Кошик", status, null)))))
        p.update(side("running"))
        val old = plan.copy(items = listOf(RoadmapItem("pay", null, "Оплата", "active", tasks = listOf(
            PlanningTask("t1", "Кошик", "running", null, listOf(PlanningStep("n1", "Сума", "done", 1, emptyList())))))))
        answers.last()("p1", RoadmapState(ready.map!!.copy(active = old)))
        p.pick("Кошик")
        assertTrue("Призупинити" in p.shownButtons())

        p.update(side("paused"))
        p.load()
        answers.last()("p1", RoadmapState(null, "HTTP 500"))
        assertTrue("Продовжити" in p.shownButtons())
        assertFalse("Призупинити" in p.shownButtons())
        for (row in generateSequence(0) { it + 1 }.takeWhile { it < p.tree.tree.rowCount }) p.tree.tree.expandRow(row)
        val lines = (0 until p.tree.tree.rowCount).map { p.tree.tree.getPathForRow(it).lastPathComponent.toString() }
        assertEquals("one line", 1, lines.count { it.startsWith("SideNode(text=Кошик,") })
        assertEquals("its steps stay", 1, lines.count { it.startsWith("SideNode(text=Сума,") })
    }

    /** 2026-12-16: the folder was no Collective project, and the tab was empty without a word. */
    fun testWithoutAProjectTheTabSaysWhyAndOffersTheChoice() {
        val p = pane()
        p.update(SideState(emptyList(), null, hint = "Ця тека — не проєкт Колективу", choose = true))
        assertEquals("Ця тека — не проєкт Колективу", p.tree.tree.emptyText.text)
        assertEquals(listOf("Змінити…"), p.shownButtons())
        p.update(SideState(emptyList(), null, bound = true, projectId = "p1"))
        answers.last()("p1", ready)
        assertFalse("Змінити…" in p.shownButtons())
        assertEquals("", p.tree.tree.emptyText.text)
    }

    fun testADraftIsDecidedButNotChanged() {
        val p = pane()
        p.bind("p1")
        answers.last()("p1", withDraft)
        assertEquals(1, titles.last())
        p.tree.tree.setSelectionRow(1)   // the first item of the draft
        assertEquals(listOf("Синхронізація", "Схвалити", "Відхилити", "Додати пункт", "Копіювати посилання"), p.shownButtons())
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
        assertEquals("until then the old plan takes no action", emptyList<String>(), p.shownButtons())
        answers.last()("p2", ready)
        assertEquals(listOf("Синхронізація", "Додати пункт"), p.shownButtons())
        p.bind(null)
        assertEquals(0, p.tree.tree.rowCount)
        assertEquals(0, titles.last())
    }

    private fun next(version: Int, items: List<RoadmapItem> = plan.items) = RoadmapState(ready.map!!.copy(active = plan.copy(version = version, items = items)))

    /** The user types a title, the server refuses (409); [after] — the pane waits for the plan again. */
    private fun refused(after: (RoadmapPane) -> Unit) {
        val p = pane()
        p.bind("p1")
        answers.last()("p1", ready)
        onForm = { it.copy(title = "Моя назва") }
        p.edit(pay, RoadmapForm.of(pay))
        onForm = { null }
        actions.last()("План уже змінився")
        assertEquals(listOf("План уже змінився"), errors)
        assertEquals("the form waits for the plan", 1, forms.size)
        after(p)
    }

    /** Review of #20: a second GET (the timer, the tab shown again) must not take the form away. */
    fun testARefusedChangeComesBackOnceWhateverTheOrderOfTheAnswers() {
        for (newestFirst in listOf(true, false)) {
            listOf(answers, actions, calls, forms, errors).forEach { it.clear() }
            refused { p ->
                p.load()
                val (first, second) = answers.takeLast(2)
                val changed = next(22, listOf(plan.items[0].copy(items = listOf(pay.copy(details = "Нове")))))
                (if (newestFirst) listOf(second, first) else listOf(first, second)).forEach { it("p1", changed) }
                assertEquals("newest first: $newestFirst", 2, forms.size)
                assertEquals("what the user typed over the new plan", RoadmapForm("Моя назва", details = "Нове", status = "active", parent = "shop"), forms.last())
                p.load()
                answers.last()("p1", changed)
                assertEquals("only once", 2, forms.size)
            }
        }
    }

    fun testTheTextIsNotLostWhenTheItemOrTheProjectIsGone() {
        refused { p ->
            answers.last()("p1", next(22, emptyList()))
            assertEquals(1, forms.size)
            assertTrue(pages.last().text, "Моя назва" in pages.last().text)
            p.bind(null)
            assertEquals(1, pages.size)
        }
        listOf(answers, actions, forms, errors, pages).forEach { it.clear() }
        refused { p ->
            p.bind("p2")
            assertEquals("another project: the text stays as a page", 1, pages.size)
        }
    }

    fun testTheProjectChangedWhileTheChangeWasOnItsWay() {
        val p = pane()
        p.bind("p1")
        answers.last()("p1", ready)
        onForm = { it.copy(title = "Моя назва") }
        p.edit(pay, RoadmapForm.of(pay))
        p.bind("p2")
        actions.last()("HTTP 500")
        assertEquals(1, pages.size)
        answers.last()("p2", ready)
        assertTrue("the new project is not blocked", p.shownButtons().isNotEmpty())
    }

    /** What goes to the server: the path and the body of the last call. */
    private fun sent(): String {
        var text = ""
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { x ->
            text = x.requestURI.path + " " + x.requestBody.readBytes().toString(Charsets.UTF_8)
            x.sendResponseHeaders(200, 2)
            x.responseBody.use { it.write("{}".toByteArray()) }
        }
        server.start()
        try {
            calls.last()(CollectiveApi("http://127.0.0.1:${server.address.port}", "t"), "p1")
        } finally {
            server.stop(0)
        }
        return text
    }

    private fun press(p: RoadmapPane, text: String) =
        com.intellij.util.ui.UIUtil.findComponentsOfType(p, javax.swing.JButton::class.java).single { it.text == text && it.isVisible }.doClick()

    fun testAProposalIsReadWholeBeforeItIsApprovedAndAStaleOneIsOnlyRejected() {
        val p = pane()
        p.bind("p1")
        fun offer(error: String?) = PlanProposal("pr1", "adepto", "Злито #5", 21, error,
            listOf(ProposedChange("update", "Оплата", listOf(ProposedField("status", "active", "done", false)), listOf("чому"), emptyList())))
        answers.last()("p1", RoadmapState(withDraft.map!!.copy(proposals = listOf(offer(null)))))
        assertEquals("the draft and the proposal wait", 2, titles.last())
        p.pick("Змінити: Оплата")
        press(p, "Схвалити")
        assertTrue(approvals.single(), "Зараз: в роботі\n\nБуде: зроблено" in approvals.single() && "чому" in approvals.single())
        val body = sent()
        assertTrue(body, "/projects/p1/roadmap/proposals/pr1/decision" in body && "\"decision\":\"approve\"" in body && "\"version\":21" in body)

        actions.last()(null)
        answers.last()("p1", RoadmapState(withDraft.map!!.copy(proposals = listOf(offer(null).copy(changes = listOf(ProposedChange("remove", "Зайвий пункт", emptyList(), emptyList(), emptyList())))))))
        p.pick("Прибрати: Зайвий пункт")
        press(p, "Відхилити")
        assertTrue("a line of a change is about its proposal, not about the draft", "/roadmap/proposals/pr1/decision" in sent())

        actions.last()(null)
        answers.last()("p1", RoadmapState(ready.map!!.copy(proposals = listOf(offer("пункту вже немає")))))
        p.pick("Змінити: Оплата")
        assertFalse("Схвалити" in p.shownButtons())
        press(p, "Відхилити")
        assertTrue("\"decision\":\"reject\"" in sent())
    }

    private fun offer(id: String = "pr1", error: String? = null) = PlanProposal(id, "adepto", "Злито #5", 21, error,
        listOf(ProposedChange("update", "Оплата", listOf(ProposedField("status", "active", "done", false)), listOf("чому"), emptyList())))

    /** 2027-01-01: the proposal was in the tree, and nothing in the tab or on its page approved it. */
    fun testAProposalIsApprovedWithoutSelectingItsLine() {
        val p = pane()
        p.bind("p1")
        answers.last()("p1", RoadmapState(ready.map!!.copy(proposals = listOf(offer()))))
        assertTrue("nothing is selected", "Пропозиції до плану" in p.shownButtons())
        press(p, "Пропозиції до плану")
        assertTrue(pages.last().text, "**Буде:** зроблено" in pages.last().text)
        var closed = 0
        offers.last().decide(true) { closed++ }
        assertTrue(sent(), "/projects/p1/roadmap/proposals/pr1/decision" in sent() && "\"decision\":\"approve\"" in sent() && "\"version\":21" in sent())
        assertEquals("the server did not answer yet", 0, closed)
        offers.last().decide(true) { closed++ }
        assertEquals("a second press sends nothing", 1, actions.size)
        val before = answers.size
        actions.last()("Пункт уже змінився")
        assertEquals("a refused decision stays open", 0, closed)
        assertEquals(listOf("Пункт уже змінився"), errors)
        offers.last().decide(false) { closed++ }
        assertTrue("\"decision\":\"reject\"" in sent())
        actions.last()(null)
        assertEquals(1, closed)
        assertEquals("the plan is read again after every answer", before + 2, answers.size)

        p.pick("Змінити: Оплата")
        assertFalse("the decision itself is there", "Пропозиції до плану" in p.shownButtons())
        answers.last()("p1", ready)
        assertFalse("nothing waits", "Пропозиції до плану" in p.shownButtons())
    }

    fun testTheChoiceOfAProposalShowsItsTextAsItIs() {
        val p = pane()
        p.bind("p1")
        val evil = offer("pr2").copy(why = "<html><img src='http://127.0.0.1/x'>")
        answers.last()("p1", RoadmapState(ready.map!!.copy(proposals = listOf(offer(), evil))))
        val items = p.offersChoice().components.filterIsInstance<javax.swing.JMenuItem>()
        assertEquals(2, items.size)
        assertNull("not HTML", items[1].getClientProperty(javax.swing.plaf.basic.BasicHTML.propertyKey))
        items[1].doClick()
        assertEquals("pr2", offers.last().proposal.id)
    }

    /** Review of #31: the page and the tab sent opposite decisions about one proposal. */
    fun testThePageAndTheTabSendOneDecisionUntilTheAnswer() {
        fun button(p: RoadmapPane, text: String) =
            com.intellij.util.ui.UIUtil.findComponentsOfType(p, javax.swing.JButton::class.java).single { it.text == text && it.isVisible }
        fun force(p: RoadmapPane, text: String) = button(p, text).let { b -> b.actionListeners.forEach { it.actionPerformed(java.awt.event.ActionEvent(b, 0, "")) } }
        for (pageFirst in listOf(true, false)) {
            listOf(answers, actions, calls, offers, errors).forEach { it.clear() }
            val p = pane()
            val state = RoadmapState(ready.map!!.copy(proposals = listOf(offer())))
            p.bind("p1")
            answers.last()("p1", state)
            press(p, "Пропозиції до плану")
            p.pick("Змінити: Оплата")
            val page = { offers.last().decide(true) {} }
            val tab = { force(p, "Відхилити") }   // past the disabled button: the rule is not only in the look
            val (first, second) = if (pageFirst) page to tab else tab to page
            first()
            assertFalse("Схвалити" in p.shownButtons())
            second()
            assertEquals("page first: $pageFirst", 1, actions.size)
            actions.last()("HTTP 500")
            answers.last()("p1", state)
            assertTrue("after a failure the tab decides again", "Схвалити" in p.shownButtons())
            second()
            assertEquals("page first: $pageFirst", 2, actions.size)
        }
    }

    /** The page decided while the question of the tab was open. */
    fun testADecisionMadeDuringTheQuestionOfTheTabIsTheOnlyOne() {
        val p = pane()
        p.bind("p1")
        answers.last()("p1", RoadmapState(ready.map!!.copy(proposals = listOf(offer()))))
        press(p, "Пропозиції до плану")
        p.pick("Змінити: Оплата")
        whileAsked = { whileAsked = {}; offers.last().decide(true) {} }
        press(p, "Відхилити")
        assertEquals(1, actions.size)
    }

    fun testThePageOfAnotherProjectDecidesNothing() {
        val p = pane()
        p.bind("p1")
        answers.last()("p1", RoadmapState(ready.map!!.copy(proposals = listOf(offer()))))
        press(p, "Пропозиції до плану")
        p.bind("p2")
        offers.last().decide(true) { fail("nothing was decided") }
        assertEquals(0, actions.size)
        assertEquals(1, errors.size)
    }

    fun testTheDecisionStandsAboveThePageUntilItIsMade() {
        fun labels(file: com.intellij.openapi.vfs.VirtualFile): List<String>? {
            val editor = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).openFile(file, false).first()
            val panel = ProposalBanner().collectNotificationData(project, file)?.apply(editor) ?: return null
            return com.intellij.util.ui.UIUtil.findComponentsOfType(panel as javax.swing.JComponent, com.intellij.ui.HyperlinkLabel::class.java).map { it.text }.filter { it.isNotBlank() }
        }
        var made: (() -> Unit)? = null
        fun file(p: PlanProposal): com.intellij.openapi.vfs.VirtualFile {
            StructurePages.open(project, PlanNowRules.page(p), ProposalPage(p) { _, done -> made = done })
            return com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).openFiles.last { it.getUserData(ProposalPage.KEY)?.proposal === p }
        }
        val fresh = file(offer())
        assertEquals(listOf("Схвалити", "Відхилити"), labels(fresh))
        assertEquals("it does not fit the plan any more", listOf("Відхилити"), labels(file(offer("pr2", "пункту вже немає"))))
        fresh.getUserData(ProposalPage.KEY)!!.decide(true) { fresh.putUserData(ProposalPage.KEY, null) }
        assertNotNull(labels(fresh))
        made!!()
        assertNull(labels(fresh))
    }

    /** Review of #26: the last change of a long proposal can be read while the question is open. */
    fun testTheDialogOfAnApprovalScrollsToItsEnd() {
        val text = (1..300).joinToString("\n") { "рядок $it" }
        val d = ApproveDialog(project, "Схвалити?", text)
        try {
            val panel = d.createCenterPanel()
            panel.setSize(720, 520)
            repeat(3) { com.intellij.util.ui.UIUtil.uiTraverser(panel).forEach { it.doLayout() } }
            val scroll = com.intellij.util.ui.UIUtil.findComponentOfType(panel, com.intellij.ui.components.JBScrollPane::class.java)!!
            assertTrue("the text is longer than the window", scroll.viewport.view.height > scroll.viewport.height)
            assertEquals(text, (scroll.viewport.view as javax.swing.JTextArea).text)
        } finally {
            com.intellij.openapi.util.Disposer.dispose(d.disposable)
        }
    }

    fun testTheFilterShowsTheItemThatSomebodyWorksOnNow() {
        val p = pane()
        p.bind("p1")
        fun now(item: String) = RoadmapState(ready.map!!.copy(working = listOf(WorkNow("w1", false, "adepto", "Кошик", item, "cart", emptyList(), 5, emptyList()))))
        answers.last()("p1", now("tax"))
        p.filter.selectedItem = RoadmapFilter.NOW
        assertEquals(listOf("Працюють зараз", "Кошик", "План розвитку, редакція 21", "Ядро продажу", "Податки"), p.rows())
        p.load()
        answers.last()("p1", now("pay"))
        assertEquals("another item is in work now", "Оплата", p.rows().last())
    }

    /** Review of #20: the plan that the user saw goes with the removal, not the one that came while the dialog was open. */
    fun testARemovalGoesWithTheVersionThatTheUserSaw() {
        val p = pane()
        p.bind("p1")
        answers.last()("p1", ready)
        whileAsked = {
            p.load()
            answers.last()("p1", next(22))
        }
        p.askRemove(pay)
        var body = ""
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { x ->
            body = x.requestBody.readBytes().toString(Charsets.UTF_8)
            x.sendResponseHeaders(200, 2)
            x.responseBody.use { it.write("{}".toByteArray()) }
        }
        server.start()
        try {
            calls.last()(CollectiveApi("http://127.0.0.1:${server.address.port}", "t"), "p1")
        } finally {
            server.stop(0)
        }
        assertTrue(body, "\"version\":21" in body && "\"op\":\"remove\"" in body)
    }

    fun testNothingIsSentWhenTheProjectChangedWhileADialogWasOpen() {
        val p = pane()
        val actionsOf = listOf<() -> Unit>({ p.askRemove(pay) }, { p.createTask(pay) }, { p.collect("full", "") })
        for (action in actionsOf) {
            whileAsked = {}
            p.bind("p1")
            answers.last()("p1", ready)
            whileAsked = { p.bind("p2") }
            action()
            assertEquals(0, actions.size)
        }
    }

    /** A picture for a human: `KOLEKTYV_SHOT=<file.png>`. */
    fun testPicture() {
        val file = System.getenv("KOLEKTYV_SHOT") ?: return
        val p = pane()
        p.update(SideState(emptyList(), null, bound = true, projectId = "p1", planning = PlanningState.Known(Planning(
            listOf(PlanningItem("question", "t5", "Кошик", "Яка назва?", null)), listOf(PlanningTask("t9", "Звіт за місяць", "draft", null))))))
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
