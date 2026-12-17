package dev.kolektyv.phpstorm

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.AncestorListenerAdapter
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.util.ui.HTMLEditorKitBuilder
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JEditorPane
import javax.swing.JPanel
import javax.swing.Timer
import javax.swing.event.AncestorEvent
import javax.swing.event.DocumentEvent
import javax.swing.text.Element
import javax.swing.text.View
import javax.swing.text.html.HTML
import javax.swing.text.html.ParagraphView

/** One question to the consultant; a null [answer] — none yet, or the session ended without one. */
data class ConsultTurn(val id: Long, val question: String, val answer: String?, /** The agent of an IDE that answers; null — the Collective. */ val agent: String? = null)

/** `GET /api/v1/projects/{id}/consult`: [state] of the last question — none / working / answered / failed; [talk] — the oldest first.
 *  [pending] — the session has not ended yet: the answer may be here already, but the server refuses a new question. */
data class Consultation(val state: String, val talk: List<ConsultTurn>, val pending: Boolean = false) {
    val working: Boolean get() = pending || state == "working"
}

object ConsultJson {
    fun parse(json: String): Consultation {
        val d = JsonParser.parseString(json).asJsonObject.objOrNull("data") ?: JsonObject()
        return Consultation(
            d.str("state").ifEmpty { "none" },
            d.objects("talk").map { ConsultTurn(it.longOrNull("id") ?: 0, it.str("question"), it.strOrNull("answer"), it.strOrNull("agent")) },
            d.boolOrNull("pending") == true,
        )
    }
}

/** The last answer about the consultation: [talk] stays after a failure, marked by [error]. */
data class ConsultState(val talk: Consultation? = null, val error: String? = null) {
    fun after(previous: ConsultState): ConsultState = if (talk == null) copy(talk = previous.talk) else this
}

/** Pure rules of the tab «Consultant». */
object ConsultRules {
    /** The server refuses a longer question. */
    const val MAX_LENGTH = 4000

    fun mayAsk(text: String): Boolean = text.trim().length in 1..MAX_LENGTH

    /** The newest question first. Hidden characters are made visible; [AnswerHtml] shows the marks of Markdown as styles. */
    fun transcript(c: Consultation): String = turns(c).joinToString(SEPARATOR) { (question, answer) -> question + "\n\n" + answer }

    /** [transcript] for the pane. Each answer is its own text: a block that it does not close ends with it. The question has no marks. */
    fun html(c: Consultation): String = turns(c).joinToString(AnswerHtml.plain(SEPARATOR)) { (question, answer) -> AnswerHtml.plain(question + "\n") + AnswerHtml.of(answer) }

    private fun turns(c: Consultation): List<Pair<String, String>> = c.talk.asReversed().mapIndexed { i, t ->
        val answer = t.answer ?: I18n.message(if (i == 0 && c.working) "consult.working" else "consult.failed")
        "» " + MarkdownText.visible(t.question) + (t.agent?.let { "  [IDE: ${MarkdownText.visible(it)}]" } ?: "") to MarkdownText.visible(answer)
    }

    private const val SEPARATOR = "\n\n────────\n\n"
}

/**
 * Pure: a text of a model as HTML for a Swing pane. Every character is escaped first, then only these marks become tags:
 * a fenced block, `code`, **bold**, a heading and a list item. Only the marks go away, never a word: the user sees all that
 * a model reads. No links and no images: the text cannot load or open anything.
 */
object AnswerHtml {
    /** The style sheet of the IDE does not always give the code its own font. */
    private const val CODE = "<code style='font-family:monospaced'>"
    private val FENCE = Regex("^\\s*(`{3,}|~{3,})(.*)$")
    private val ITEM = Regex("^(\\s*)(?:[-*•]|(\\d+[.)]))\\s+(.*)$")
    private val HEADING = Regex("^#{1,6}\\s+(.*)$")
    private val MARKS = Regex("`([^`]+)`|\\*\\*(.+?)\\*\\*")

    fun of(text: String): String = buildString {
        var fence: String? = null
        val block = mutableListOf<String>()
        fun close() {
            if (block.isNotEmpty()) append(code(block))
            block.clear()
            fence = null
        }
        text.lines().forEach { l ->
            val (mark, rest) = FENCE.find(l)?.destructured?.let { (m, r) -> m to r.trim() } ?: (null to "")
            val open = fence
            when {
                open != null && mark != null && rest.isEmpty() && mark.startsWith(open) -> close()
                open != null -> block += l
                mark != null -> {
                    fence = mark
                    // the language or any other text of the fence line: seen, but no part of the code that the user copies
                    if (rest.isNotEmpty()) append("<div><i>").append(escape(rest)).append("</i></div>")
                }
                else -> append(line(l))
            }
        }
        close()
    }

    fun plain(text: String): String = text.lines().joinToString("") { "<div>" + escape(it).ifBlank { "&nbsp;" } + "</div>" }

    /** `pre` keeps spaces and tabs as they are: the user copies the code, and a non-breaking space would break it.
     *  The parser drops the first line break of a `pre`, so one is added. */
    private fun code(lines: List<String>): String = "<pre style='margin:0;font-family:monospaced'>\n" + lines.joinToString("\n", transform = ::escape) + "</pre>"

    private fun line(l: String): String {
        HEADING.find(l)?.let { return "<div><b>${inline(it.groupValues[1])}</b></div>" }
        ITEM.find(l)?.let {
            val (indent, number, body) = it.destructured
            return "<div style='margin-left:${8 + 8 * minOf(indent.length / 2, 4)}px'>${number.ifEmpty { "•" }} ${inline(body)}</div>"
        }
        return "<div>" + inline(l).ifBlank { "&nbsp;" } + "</div>"
    }

    private fun inline(l: String): String {
        var from = 0
        return buildString {
            MARKS.findAll(l).forEach { m ->
                append(escape(l.substring(from, m.range.first)))
                val code = m.groups[1]
                if (code != null) append(CODE).append(escape(code.value)).append("</code>")
                else append("<b>").append(inline(m.groupValues[2])).append("</b>")
                from = m.range.last + 1
            }
            append(escape(l.substring(from)))
        }
    }

    private fun escape(s: String): String = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}

/** A line of a `pre` block wraps as other text does: Swing never wraps it, and one long line makes the whole answer wider than the tab. */
internal fun wrapCode(line: Element, @Suppress("UNUSED_PARAMETER") view: View): View? =
    if (line.name == HTML.Tag.IMPLIED.toString() && line.parentElement?.name == HTML.Tag.PRE.toString()) ParagraphView(line) else null

/** What the tab needs from the window ([CollectivePanel]). EDT. */
interface ConsultHost {
    /** [done] gets the project id of the answer. */
    fun loadConsult(done: (String, ConsultState) -> Unit)

    /** One question about the project [projectId] to the Collective or to [agent]; [shown] — the talk that the user sees. [done] comes when the server has it: the failure, or null. */
    fun askConsult(projectId: String, question: String, agent: IdeAgent?, shown: List<ConsultTurn>, done: (String?) -> Unit)

    /** The agents of the IDE that can read the code of the project [projectId]: none when the folder of the IDE is not its repository. */
    fun consultAgents(projectId: String, done: (List<IdeAgent>) -> Unit)
}

/**
 * The tab «Consultant»: a short question about the code of the bound project. One model session of the Collective reads the
 * main branch and answers; no task and no plan. The typed question stays until the server takes it.
 */
class ConsultPane(private val panel: ConsultHost) : JPanel(BorderLayout()) {
    private var projectId: String? = null
    private var side = SideState(emptyList(), null)
    private var state = ConsultState()
    /** A question is on its way: no second one. */
    private var sending = false
    /** Only the newest request is shown. */
    private var asked = 0
    /** Ticks since the request on its way; null — none. A slow server gets one request at a time, else no answer is ever the newest. */
    private var loading: Int? = null
    /** The server took a question, and no answer about the talk came since then: a failed request is repeated. */
    private var awaiting = false
    private var refusal: String? = null

    internal val question = JBTextArea(3, 20).apply {
        lineWrap = true
        wrapStyleWord = true
        emptyText.text = I18n.message("consult.placeholder")
        document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = buttons()
        })
    }
    internal val ask = JButton(I18n.message("consult.ask")).apply { addActionListener { send() } }
    /** Who answers; hidden when there is no choice. Null — the Collective. */
    internal val who = ComboBox<IdeAgent?>().apply {
        renderer = textListCellRenderer { it?.let { a -> I18n.message("consult.agent", a.name) } ?: I18n.message("product.name") }
        addActionListener {
            if (!filling) CollectiveSettings.getInstance().consultant = (selectedItem as? IdeAgent)?.id.orEmpty()
            render()
        }
    }
    private var filling = false
    internal val note = JBLabel().apply { putClientProperty("html.disable", true); border = JBUI.Borders.empty(2, 6) }
    internal val answers = JEditorPane().apply {
        editorKit = HTMLEditorKitBuilder().withWordWrapViewFactory().withViewFactoryExtensions(::wrapCode).build()
        isEditable = false
        isOpaque = false
        putClientProperty(JEditorPane.HONOR_DISPLAY_PROPERTIES, true)
        font = JBFont.label()
        border = JBUI.Borders.empty(6)
    }
    /** The text that [answers] shows, before the marks became styles. */
    internal var transcript = ""
        private set
    /** Only while the consultant reads and the tab shows. */
    private val timer = Timer(TICK_MS) { tick() }

    init {
        add(JPanel(BorderLayout()).apply {
            add(JBScrollPane(question), BorderLayout.CENTER)
            add(JPanel(BorderLayout()).apply {
                // the whole width: in WEST the row keeps its old width, and a choice that appears later is cut
                add(SetupRow.buttons(ask, who), BorderLayout.NORTH)
                add(note, BorderLayout.CENTER)
            }, BorderLayout.SOUTH)
        }, BorderLayout.NORTH)
        add(JBScrollPane(answers), BorderLayout.CENTER)
        addAncestorListener(object : AncestorListenerAdapter() {
            override fun ancestorAdded(event: AncestorEvent) {
                timer.start()
                load()
                agents()
            }

            override fun ancestorRemoved(event: AncestorEvent) = timer.stop()
        })
        offer(emptyList())
    }

    /** EDT: what the window knows now. Another project — another talk; the typed question stays. */
    fun update(s: SideState) {
        side = s
        if (s.projectId != projectId) {
            projectId = s.projectId
            state = ConsultState()
            refusal = null
            sending = false
            awaiting = false
            loading = null
            asked++
            offer(emptyList())
            if (isShowing) {
                load()
                agents()
            }
        }
        render()
    }

    /** The agents come and go with the IDE settings: asked each time the tab shows. */
    internal fun agents() {
        val id = projectId ?: return
        panel.consultAgents(id) { if (projectId == id) offer(it) }
    }

    private fun offer(agents: List<IdeAgent>) {
        filling = true
        who.model = DefaultComboBoxModel((listOf<IdeAgent?>(null) + agents).toTypedArray())
        who.selectedItem = agents.firstOrNull { it.id == CollectiveSettings.getInstance().consultant }
        who.isVisible = agents.isNotEmpty()
        filling = false
        render()
    }

    private fun waits() = awaiting || state.talk?.working == true

    internal fun tick() {
        if (!waits()) return
        // the window drops an answer when the connection changes: after a while the request counts as lost
        loading = loading?.plus(1)?.takeIf { it < LOST_TICKS }
        if (loading == null) load()
    }

    internal fun load() {
        val id = projectId ?: return
        val request = ++asked
        loading = 0
        panel.loadConsult { of, answer ->
            if (of == id && projectId == id && request == asked) {
                loading = null
                if (answer.talk != null) awaiting = false
                state = answer.after(state)
                render()
            }
        }
    }

    internal fun send() {
        val id = projectId ?: return
        val text = question.text
        if (sending || waits() || !ConsultRules.mayAsk(text)) return
        sending = true
        refusal = null
        render()
        panel.askConsult(id, text.trim(), who.selectedItem as? IdeAgent, state.talk?.talk.orEmpty()) { failure ->
            // the answer about another project (the user changed it meanwhile) does not touch this one
            if (projectId == id) {
                sending = false
                refusal = failure
                if (failure == null) {
                    awaiting = true
                    if (question.text == text) question.text = ""
                }
                render()
                load()
            }
        }
    }

    private fun buttons() {
        ask.isEnabled = projectId != null && !sending && !waits() && ConsultRules.mayAsk(question.text)
    }

    private fun render() {
        val problem = refusal ?: state.error
        note.text = when {
            projectId == null -> MarkdownText.visible(side.hint ?: I18n.message("scope.one_project"))
            problem != null -> I18n.message("error.prefix", MarkdownText.visible(problem))
            who.selectedItem != null -> I18n.message("consult.hint_agent")
            else -> I18n.message("consult.hint")
        }
        note.toolTipText = null
        val text = state.talk?.let(ConsultRules::transcript).orEmpty()
        // the same text is not set again: the selection and the scroll position stay
        if (transcript != text) {
            transcript = text
            answers.text = "<html><body>" + state.talk?.let(ConsultRules::html).orEmpty() + "</body></html>"
            answers.caretPosition = 0
        }
        buttons()
    }

    private companion object {
        const val TICK_MS = 3_000

        /** 30 seconds: twice the time limit of a request. */
        const val LOST_TICKS = 10
    }
}
