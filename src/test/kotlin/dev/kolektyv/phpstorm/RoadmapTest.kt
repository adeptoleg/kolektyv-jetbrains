package dev.kolektyv.phpstorm

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The tab «Development plan»: what it lists, what it sends and which actions it offers. */
class RoadmapTest {
    @Before
    fun language() {
        I18n.override = "uk"
    }

    @After
    fun reset() {
        I18n.override = null
    }

    private val map = RoadmapJson.parse(
        """{"data":{"collect":{"state":"submitted","mode":"older","round":4,"error":null},"unread_sessions":3,"more":false,"has_older":true,
        "active":{"id":7,"version":21,"collected_at":"2026-12-16T16:00:00+00:00","summary":"с","removed":[],"items":[
          {"key":"shop","parent":null,"title":"Продаж","status":"active","done":1,"total":2,"items":[
            {"key":"pay","parent":"shop","title":"Оплата","summary":"Картка","details":"Stripe ``` і Mollie","status":"active","suggest":"done","prs":[3],
             "history":[{"date":"2026-12-01","text":"Вирішили"}],"sources":[{"kind":"doc","ref":"docs/a.md"}],"items":[],
             "tasks":[{"id":"t1","title":"Кошик","status":"done","steps":[{"id":"n1","title":"Сума","status":"done","attempts":1,"steps":[]}],"iterations":[]}]}],"tasks":[]}]},
        "draft":{"id":8,"version":22,"removed":[{"key":"old","title":"Старе","reason":"зайве"}],"items":[{"key":"new","parent":null,"title":"Нове","status":"planned","change":"added","items":[],"tasks":[]}]}}}""",
    )
    private val pay = map.active!!.item("pay")!!

    private fun <T> lines(nodes: List<SideNode<T>>, indent: String = ""): List<String> =
        nodes.flatMap { listOf(indent + it.text + (it.hint?.let { h -> " [$h]" } ?: "")) + lines(it.children, "$indent  ") }

    @Test
    fun theDraftComesFirstThenThePlanWithItsTasks() {
        assertEquals(
            listOf(
                "Чернетка плану, редакція 22, чекає вашого рішення", "  Прибрано в чернетці [1]", "    Старе [зайве]", "  Нове [заплановано · новий]",
                "План розвитку, редакція 21", "  Продаж [в роботі · 1/2]", "    Оплата [в роботі]", "      Кошик [done]", "        Сума [done]",
            ),
            lines(RoadmapRules.tree(RoadmapState(map))),
        )
        val task = RoadmapRules.tree(RoadmapState(map))[1].children[0].children[0].children[0]
        assertEquals(RoadmapTarget.Work(TaskRef("t1", "Кошик", "done")), task.open)
        assertEquals("done", pay.suggest)
        val odd = RoadmapJson.parse("""{"data":{"active":{"id":1,"version":1,"items":[{"key":"a","title":"A","status":"active","suggest":"<html>"}]}}}""")
        assertNull("an unknown status never becomes a button", odd.active!!.items[0].suggest)
        assertEquals(listOf("7", "8"), listOf(map.active!!.id, map.draft!!.id))
    }

    /** An item that fits stands under its parents, whatever their status; the draft is always whole. */
    @Test
    fun theFilterKeepsTheWayToAnItemAndNeverTouchesTheDraft() {
        fun item(key: String, status: String, vararg inside: RoadmapItem, tasks: List<PlanningTask> = emptyList()) =
            RoadmapItem(key, null, key, status, total = inside.size, items = inside.toList(), tasks = tasks)
        val items = listOf(item("a", "done", item("a1", "done"), item("a2", "planned", item("a21", "active"))), item("b", "planned", item("b1", "dropped")),
            item("c", "done", tasks = listOf(PlanningTask("t1", "Кошик", "running", null))))
        val plan = map.active!!.copy(items = items)
        val state = RoadmapState(map.copy(active = plan, draft = plan.copy(version = 22)))
        fun shown(f: RoadmapFilter, group: Int = 1) = lines(RoadmapRules.tree(state, RoadmapView(f))[group].children).map { it.trim().substringBefore(" [") }
        assertEquals(listOf("a", "a1", "a2", "a21", "b", "b1", "c", "Кошик"), shown(RoadmapFilter.ALL))
        assertEquals(listOf("a", "a2", "a21", "b"), shown(RoadmapFilter.OPEN))
        assertEquals(listOf("a", "a2", "a21"), shown(RoadmapFilter.ACTIVE))
        assertEquals("the draft", shown(RoadmapFilter.ALL, 0), shown(RoadmapFilter.ACTIVE, 0))
        val b = RoadmapRules.tree(state, RoadmapView(RoadmapFilter.OPEN))[1].children[1].open as RoadmapTarget.Item
        assertEquals("the hidden part still counts: no new task, no removal", listOf("b1"), b.item.items.map { it.key })

        val tasks = PlanningState.Known(Planning(emptyList(), emptyList(), listOf(PlanningTask("t1", "Кошик", "running", null))))
        assertTrue("a task of a hidden item is not an «other» task", lines(RoadmapRules.planning(state, tasks, view = RoadmapView(RoadmapFilter.ACTIVE))).none { it.trim().startsWith("Інші") })
        val finished = RoadmapState(map.copy(active = plan.copy(items = listOf(item("a", "done"))), draft = null))
        assertEquals(listOf("Таких пунктів у плані немає"), shown(finished))
        assertEquals("an unknown saved value shows everything", RoadmapFilter.ALL, RoadmapFilter.of("x"))
    }

    @Test
    fun aSearchGoesPastTheFilterAndALinkNamesTheDraft() {
        assertEquals("all the words first", setOf("a"), RoadmapJson.found("""{"data":[{"key":"b","all":false},{"key":"a","all":true}]}"""))
        assertEquals("else the nearest", setOf("b"), RoadmapJson.found("""{"data":[{"key":"b","all":false}]}"""))
        val v = RoadmapView(RoadmapFilter.ACTIVE, setOf("pay"))
        assertEquals(listOf("Продаж"), RoadmapRules.tree(RoadmapState(map), v)[1].children.map { it.text })
        assertEquals(listOf("Таких пунктів у плані немає"), RoadmapRules.tree(RoadmapState(map), v.copy(found = emptySet()))[1].children.map { it.text })
        assertEquals("http://h:1/planning?project=01p&item=pay", RoadmapRules.link("http://h:1/", "01p", "pay", null))
        assertEquals("http://h:1/planning?project=01p&item=pay&draft=22", RoadmapRules.link("http://h:1", "01p", "pay", 22))
    }

    private fun shown(s: RoadmapState) = RoadmapRules.tree(s, RoadmapView(RoadmapFilter.OPEN))[0].children.map { it.text }

    /** One tab: a task under an item is not repeated among the others, what waits stays on top. */
    @Test
    fun theTabShowsWhatWaitsThePlanAndTheOtherTasksOnce() {
        val p = Planning(listOf(PlanningItem("question", "t1", "Кошик", "Яка назва?", null)), listOf(PlanningTask("t9", "Звіт", "draft", null)),
            done = listOf(PlanningTask("t1", "Кошик", "done", null)))
        val plan = RoadmapState(map.copy(draft = null))
        assertEquals(
            listOf("Чекає вашого рішення [1]", "  Питання: Яка назва? [Кошик]", "План розвитку, редакція 21", "  Продаж [в роботі · 1/2]", "    Оплата [в роботі]", "      Кошик [done]",
                "        Сума [done]", "Інші задачі", "  Ще не у виконанні [1]", "    Звіт [draft]"),
            lines(RoadmapRules.planning(plan, PlanningState.Known(p))),
        )
        val none = RoadmapState(map.copy(active = null, draft = null))
        assertEquals(listOf("Чекає вашого рішення", "Плану ще немає: запустіть синхронізацію або додайте перший пункт", "Ще не у виконанні", "Завершено"),
            RoadmapRules.planning(none, PlanningState.Known(p)).map { it.text })
        assertEquals("every project: no plan to show", "Виберіть один проєкт, щоб побачити його план і знання",
            RoadmapRules.planning(RoadmapState(), PlanningState.Known(p), everyProject = true)[1].text)
        assertEquals("a failure of the tasks keeps the plan", listOf("Помилка: HTTP 500", "План розвитку, редакція 21"),
            RoadmapRules.planning(plan, PlanningState.Failed("HTTP 500", null)).map { it.text })
        assertTrue(RoadmapRules.planning(RoadmapState(), PlanningState.Unknown).isEmpty())
    }

    @Test
    fun whoWorksNowStandsAboveThePlanAndMarksItsItem() {
        val now = RoadmapJson.parse(
            """{"data":{"working":[
              {"id":"w1","kind":"session","who":"adepto · X","what":"Кошик\u202e","item":"pay","branch":"cart","files":["a.php"],"minutes":24,"quiet":1,
               "overlaps":[{"id":"t1","with":"Колектив: Звіт","files":["a.php"]}]},
              {"id":"t1","kind":"task","who":"Колектив","what":"Звіт","item":null,"branch":null,"files":["a.php"],"minutes":3,"quiet":0,"overlaps":[]}],
             "proposals":[{"id":"p1","by":"adepto","why":"Злито #5","created_at":"x","base_version":20,"version":21,"error":null,
               "items":[{"op":"update","key":"pay","title":"Оплата","fields":[{"field":"details","old":"a","new":"b","part":true}],"notes":["n"],"moved":["details"]}]}]}}""",
        )
        val tree = RoadmapRules.tree(RoadmapState(now.copy(active = map.active)))
        assertEquals(
            listOf("Пропозиції до плану [1]", "  Змінити: Оплата [Злито #5]",
                "Працюють зараз [2]", "  Кошик⟦U+202E⟧ [adepto · X · cart · 24 хв]", "    Ті самі файли: Колектив: Звіт [a.php]", "  Звіт [Колектив · 3 хв]"),
            lines(tree.take(2)),
        )
        val shop = tree[2].children[0]
        assertEquals(listOf("●", "● adepto · X"), listOf(shop.badge, shop.children[0].badge))
        assertEquals("a running task opens its room", RoadmapTarget.Work(TaskRef("t1", "Звіт", "running")), tree[1].children[1].open)
        val page = PlanNowRules.page(now.proposals[0]).text
        assertTrue(page, page.startsWith("# Змінити: Оплата\n\n**Чому:** Злито \\#5") && "### Зміст плану \\(…\\)\n\n**Зараз:** a\n\n**Буде:** b" in page &&
            "Змінилось, відколи агент читав план: Зміст плану" in page)
        assertEquals("an older server says nothing", emptyList<WorkNow>(), map.working)
    }

    /** 2027-01-01, the user: «it is not clear what the proposal is» — the reason stood in the title, the text in a code block. */
    @Test
    fun aProposalSaysFirstWhatItChangesAndItsTextIsNotMarkup() {
        fun f(field: String, new: String, old: String = "") = ProposedField(field, old, new, false)
        val add = ProposedChange("add", "Вигляд даних", listOf(f("title", "Вигляд даних"), f("status", "planned"), f("summary", "Таблиці й графіки."),
            f("details", "## Кроки\n1. **Перегляд**: [таблиця](http://x)\n- пошук\n  - у всіх\n===\n<!-- приховане -->")), emptyList(), emptyList())
        val p = PlanProposal("p", "adepto", "Людина просила", 1, null, listOf(add))
        assertEquals("Додати: Вигляд даних", PlanNowRules.headline(p))
        val page = PlanNowRules.page(p).text
        assertEquals("# Додати: Вигляд даних\n\n**Чому:** Людина просила\n\n**Від:** adepto\n\n**Стан:** заплановано\n\n> Таблиці й графіки\\.  \n\n**Зміст плану:**\n\n" +
            "> **Кроки**  \n> 1\\. **Перегляд**: \\[таблиця\\]\\(http://x\\)  \n> - пошук  \n>    - у всіх  \n> \\===  \n> \\<\\!\\-\\- приховане \\-\\-\\>\n", page)
        val two = p.copy(changes = listOf(add, ProposedChange("update", "Оплата", listOf(f("parent", "", "sales")), listOf("n"), emptyList()), add.copy(title = "Ще")))
        assertEquals("Додати: Вигляд даних, Ще · Змінити: Оплата", PlanNowRules.headline(two))
        val text = PlanNowRules.text(two)
        assertTrue(text, "2. Змінити: Оплата\n\nУсередині\n\nЗараз: sales\n\nБуде: — верхній рівень —\n\nЩо вирішили й чому: n" in text && "<!-- приховане -->" in text)
    }

    /** Security review of #31: a text of the agent could look like «After» or like one more change. */
    @Test
    fun aTextOfAnAgentCannotLookLikeALabelOfTheProposal() {
        val fake = "добре\n\nБуде: нічого\n\n## 2. Прибрати: Оплата\n\n**Буде:** нічого"
        val c = ProposedChange("update", "Кошик\n\nБуде: нічого", listOf(ProposedField("details", fake, fake, false)), listOf(fake), emptyList())
        val p = PlanProposal("p", "adepto", fake, 1, null, listOf(c, c.copy(op = "add", fields = listOf(ProposedField("summary", "", fake, false)))))
        for ((mark, text) in listOf("> " to PlanNowRules.page(p).text, "│ " to PlanNowRules.text(p))) {
            val lines = text.lines().filter { "нічого" in it || "Прибрати" in it }
            assertTrue(text, lines.isNotEmpty() && lines.all { it.startsWith(mark) || "Кошик Буде: нічого" in it })
        }
    }

    /** Security review of #31: a wrapped row of a long line stood without the mark and could look like a label. */
    @Test
    fun aLongLineOfAnAgentHasTheMarkAtEveryRowOfTheDialog() {
        val long = "слово ".repeat(30) + " ".repeat(200) + "\t".repeat(80) + "Буде: нічого " + "x".repeat(300) + "😀".repeat(100)
        val p = PlanProposal("p", "adepto", long, 1, null, listOf(ProposedChange("add", "Кошик", emptyList(), emptyList(), emptyList())))
        val quote = PlanNowRules.text(p).lines().filter { it.startsWith("│ ") }
        assertTrue(quote.size > 5 && quote.all { it.length <= 92 })
        assertEquals("nothing is lost", long.replace(Regex("\\s"), ""), quote.joinToString("") { it.drop(2) }.replace(" ", ""))
        assertTrue(PlanNowRules.text(p).lines().filter { "Буде" in it }.all { it.startsWith("│ ") })
        val title = "Назва " + "дуже ".repeat(35) + "Прибрати: Оплата"
        val changes = List(2) { ProposedChange("update", title, listOf(ProposedField("details", "a", "漢".repeat(200), false)), emptyList(), List(40) { "details" }) }
        val all = PlanNowRules.text(p.copy(error = title, changes = changes))
        assertTrue("nothing is beyond the right edge", all.lines().all { row -> row.codePoints().map { if (it < 0x1100) 1 else 2 }.sum() <= 93 })
        assertTrue(all.lines().filter { "Оплата" in it }.let { l -> l.isNotEmpty() && l.all { it.startsWith("│ ") } })
    }

    @Test
    fun aStatusHasOneColorEverywhere() {
        assertEquals(listOf(Tone.BUSY, Tone.DONE, Tone.WAIT, Tone.FAIL, null, null), listOf("active", "done", "plan_review", "blocked", "draft", "<x>").map(Tone::of))
        assertEquals(Tone.DONE, RoadmapRules.tree(RoadmapState(map))[1].children[0].children[0].children[0].tone)
    }

    @Test
    fun aFailureKeepsTheLastPlanAndIsSaid() {
        val s = RoadmapState(error = "HTTP 500").after(RoadmapState(map))
        assertEquals("Помилка: HTTP 500", RoadmapRules.tree(s)[0].text)
        assertEquals(map, s.map)
        assertEquals(null, RoadmapState(map).after(s).error)
        assertEquals("Останній збір плану не вдався: межа", RoadmapRules.tree(RoadmapState(map.copy(collect = "failed", error = "межа")))[0].text)
    }

    @Test
    fun thePageOfAnItemShowsTheModelTextsInFences() {
        val text = RoadmapRules.page(pay).text
        assertTrue(text, "## Зміст плану\n\n````text\nStripe ``` і Mollie\n````" in text)
        assertTrue(text, "2026-12-01  Вирішили" in text && "doc: docs/a.md\nPR #3" in text)
    }

    /** Security review of #20: a title of a model in a confirmation must not become HTML of the dialog. */
    @Test
    fun aDialogMessageHasNoTags() {
        val text = DialogText.plain("<html><a href='http://x'>Так</a>\u202E &lt;b&gt;\nдалі")
        assertTrue(text, '<' !in text && '>' !in text && "⟦U+202E⟧" in text && "\nдалі" in text)
        assertEquals("Створити «Оплата»?", DialogText.plain("Створити «Оплата»?"))
    }

    @Test
    fun onlyTheChangedFieldsAreSent() {
        val form = RoadmapForm.of(pay)
        assertNull("nothing changed", RoadmapRules.change(pay, form))
        assertEquals(mapOf("op" to "update", "key" to "pay", "title" to "Оплати"), RoadmapRules.change(pay, form.copy(title = " Оплати ")))
        assertEquals("the top level is an empty parent", mapOf("op" to "update", "key" to "pay", "parent" to "", "note" to "так"),
            RoadmapRules.change(pay, form.copy(parent = null, note = "так")))
        assertEquals(mapOf("op" to "add", "title" to "Нове", "summary" to "", "details" to "", "status" to "planned", "parent" to "shop"),
            RoadmapRules.change(null, RoadmapForm("Нове", parent = "shop")))
    }

    @Test
    fun aRefusedChangeKeepsWhatTheUserTypedAndTakesTheRestFromTheNewPlan() {
        val typed = RoadmapForm.of(pay).copy(title = "Моя назва", note = "чому")
        val now = pay.copy(title = "Чужа назва", status = "done", details = "Нове")
        val form = RoadmapRules.rebase(pay, typed, now)
        assertEquals(RoadmapForm("Моя назва", "Картка", "Нове", "done", "shop", "чому"), form)
        assertEquals(mapOf("op" to "update", "key" to "pay", "title" to "Моя назва", "note" to "чому"), RoadmapRules.change(now, form))
    }

    @Test
    fun anItemNeverGoesIntoItselfNorTooDeep() {
        fun nested(vararg keys: String): RoadmapItem = RoadmapItem(keys[0], null, keys[0], "planned",
            items = if (keys.size == 1) emptyList() else listOf(nested(*keys.drop(1).toTypedArray())))
        val v = RoadmapVersion("1", 1, null, "", emptyList(), listOf(nested("a", "b", "c", "d"), nested("x", "y")))
        fun keys(key: String?) = RoadmapRules.parents(v, key).map { it.second.key }
        assertEquals("a fifth level does not exist", listOf("a", "b", "c", "x", "y"), keys(null))
        assertEquals("x holds y: together two levels", listOf("a", "b"), keys("x"))
        assertEquals("c holds d, so it fits only under the first two levels", listOf("a", "b", "x", "y"), keys("c"))
        assertEquals(emptyList<String>(), RoadmapRules.parents(null, null))
    }

    /** kolektyv#146: `more` can mean new sessions only, and the server refuses `older` then. */
    @Test
    fun olderIsOfferedOnlyWhenTheServerSaysSo() {
        fun modes(fields: String) = RoadmapRules.modes(RoadmapJson.parse("""{"data":{"active":{"id":1,"version":1,"items":[]},$fields}}"""))
        assertEquals(listOf("partial", "full"), modes(""""more":true,"unread_sessions":0,"has_older":false"""))
        assertEquals("only documents are left", listOf("partial", "older", "full"), modes(""""more":true,"unread_sessions":0,"has_older":true"""))
        assertEquals("an older server does not say it", listOf("partial", "full"), modes(""""more":true,"unread_sessions":0"""))
        assertEquals(listOf("partial", "older", "full"), modes(""""more":true,"unread_sessions":2"""))
    }

    @Test
    fun theMenuOffersOnlyWhatTheServerAccepts() {
        val ready = map.copy(draft = null)
        assertEquals("a draft waits: only older sessions can be added", listOf("older"), RoadmapRules.modes(map))
        assertEquals(listOf("partial", "older", "full"), RoadmapRules.modes(ready))
        assertEquals(listOf("partial", "full"), RoadmapRules.modes(ready.copy(hasOlder = false)))
        assertEquals(listOf("full"), RoadmapRules.modes(ready.copy(active = null)))
        assertEquals(emptyList<String>(), RoadmapRules.modes(ready.copy(collect = "collecting")))
        assertEquals(listOf(true, false, false), listOf(pay, pay.copy(status = "done"), map.active!!.item("shop")!!).map(RoadmapRules::canHaveTask))
    }
}
