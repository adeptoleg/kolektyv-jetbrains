package dev.kolektyv.phpstorm

import com.google.gson.JsonObject
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.EditorNotificationPanel
import com.intellij.ui.EditorNotificationProvider
import com.intellij.ui.EditorNotifications
import java.util.function.Function
import javax.swing.JComponent

/** Somebody who changes the same [files] as the line that has this overlap. */
data class WorkOverlap(val with: String, val files: List<String>)

/** Who works now: a session that said so, or a running task ([task]); [item] — the key of the item of the plan. */
data class WorkNow(
    val id: String,
    val task: Boolean,
    val who: String,
    val what: String,
    val item: String?,
    val branch: String?,
    val files: List<String>,
    val minutes: Int,
    val overlaps: List<WorkOverlap>,
)

/** A field that a proposal changes; [part] — only the changed lines of a long text. */
data class ProposedField(val field: String, val old: String, val new: String, val part: Boolean)

/** [op] — `add` / `update` / `remove`; [moved] — the fields that somebody changed after the agent had read the plan. */
data class ProposedChange(val op: String, val title: String, val fields: List<ProposedField>, val notes: List<String>, val moved: List<String>)

/**
 * A change of the plan that an agent proposes and the user decides; [version] — the plan next to which the server shows
 * it; [error] — why it does not fit the plan any more: then it can only be rejected.
 */
data class PlanProposal(val id: String, val by: String, val why: String, val version: Int, val error: String?, val changes: List<ProposedChange>)

object PlanNowJson {
    fun working(d: JsonObject): List<WorkNow> = d.objects("working").map { o ->
        WorkNow(
            o.str("id"), o.str("kind") == "task", o.str("who"), o.str("what"), text(o, "item"), text(o, "branch"), strings(o, "files"), o.intOrNull("minutes") ?: 0,
            o.objects("overlaps").map { WorkOverlap(it.str("with"), strings(it, "files")) },
        )
    }

    fun proposals(d: JsonObject): List<PlanProposal> = d.objects("proposals").map { o ->
        PlanProposal(o.str("id"), o.str("by"), o.str("why"), o.intOrNull("version") ?: 0, text(o, "error"), o.objects("items").map { i ->
            ProposedChange(i.str("op"), i.str("title"), i.objects("fields").map { f ->
                ProposedField(f.str("field"), f.strOrNull("old") ?: "", f.strOrNull("new") ?: "", f.boolOrNull("part") ?: false)
            }, strings(i, "notes"), strings(i, "moved"))
        })
    }

    private fun text(o: JsonObject, key: String): String? = o.strOrNull(key)?.takeIf { it.isNotBlank() }

    private fun strings(o: JsonObject, key: String): List<String> = o.arr(key).filter { it.isJsonPrimitive }.map { it.asString }
}

/** Pure: the lines and the pages about who works now and what agents propose. */
object PlanNowRules {
    private const val LINE = 120
    private const val ROW = 90

    fun working(all: List<WorkNow>): SideNode<RoadmapTarget>? = if (all.isEmpty()) null else SideNode(
        I18n.message("roadmap.now"), all.size.toString(), kind = SideNode.Kind.GROUP, key = "now", children = all.map { w ->
            SideNode(
                line(w.what), listOfNotNull(line(w.who), w.branch?.let(::line), I18n.message("roadmap.minutes", w.minutes)).joinToString(" · "),
                if (w.task) RoadmapTarget.Work(TaskRef(w.id, w.what, TaskStatuses.RUNNING)) else RoadmapTarget.Now(w),
                w.overlaps.mapIndexed { i, o ->
                    SideNode(I18n.message("roadmap.overlap", line(o.with)), line(o.files.joinToString(", ")), key = "overlap:$i", tone = Tone.WAIT)
                },
                key = w.id, tone = Tone.BUSY,
            )
        },
    )

    fun proposals(all: List<PlanProposal>): SideNode<RoadmapTarget>? = if (all.isEmpty()) null else SideNode(
        I18n.message("roadmap.proposals"), all.size.toString(), kind = SideNode.Kind.GROUP, key = "proposals", tone = Tone.WAIT, children = all.map { p ->
            SideNode(
                headline(p), p.error?.let { I18n.message("roadmap.stale", line(it)) } ?: line(p.why), RoadmapTarget.Offer(p),
                // one change is in the headline already
                if (p.changes.size < 2) emptyList() else p.changes.mapIndexed { i, c -> SideNode(line(c.title), op(c.op), RoadmapTarget.Offer(p), key = "change:$i") },
                key = p.id, tone = if (p.error == null) Tone.WAIT else Tone.FAIL,
            )
        },
    )

    private fun op(op: String): String = when (op) {
        "add" -> I18n.message("roadmap.op_add")
        "update" -> I18n.message("roadmap.op_update")
        "remove" -> I18n.message("roadmap.op_remove")
        else -> op
    }

    /** One visible line of a text that an agent wrote. */
    internal fun line(text: String): String {
        val one = MarkdownText.visible(text.replace(Regex("\\s+"), " ").trim())
        return if (one.length > LINE) one.take(LINE).trimEnd() + "…" else one
    }

    /** What the proposal does to the plan, in one visible line: «Add: Payment · Change: Cart». */
    fun headline(p: PlanProposal): String = line(whole(p))

    private fun whole(p: PlanProposal): String =
        p.changes.groupBy { it.op }.entries.joinToString(" · ") { (o, all) -> opening(o) + ": " + all.joinToString(", ") { it.title } }.ifEmpty { p.why }

    private fun opening(op: String): String = op(op).replaceFirstChar(Char::uppercase)

    /**
     * The same text twice: for the page (Markdown) and for a plain dialog. What the agent wrote stands in one line after its
     * label or in a quote with a mark at every line: its text cannot look like a label or a change of this sheet.
     */
    private class Sheet(private val markdown: Boolean) {
        private val out = StringBuilder()

        fun head(level: Int, text: String) = part((if (markdown) "#".repeat(level) + " " else "") + line(text))

        fun warn(text: String) = part("⚠ " + line(text))

        fun quote(text: String) = part(quoted(text))

        fun field(name: String, text: String) {
            val title = if (markdown) "**" + line("$name:") + "**" else line("$name:")
            part(title + if ('\n' in text.trim() || name.length + text.length + 2 > ROW / 2) "\n\n" + quoted(text) else " " + line(text))
        }

        /** In the dialog a long title goes on in the next rows, as a quote: nothing of it is beyond the right edge. */
        private fun line(text: String) =
            if (markdown) MarkdownText.line(text) else rows(MarkdownText.visible(text.replace(Regex("\\s+"), " ").trim())).joinToString("\n│ ")

        private fun quoted(text: String): String =
            if (markdown) MarkdownText.prose(text).lines().joinToString("\n") { "> $it" }
            else MarkdownText.visible(text.trimEnd()).lines().flatMap(::rows).joinToString("\n") { "│ $it" }

        /** The dialog does not wrap: a row that the component makes itself would stand without its mark. A tab is four spaces. */
        private fun rows(line: String): List<String> {
            val rows = mutableListOf<String>()
            val row = StringBuilder()
            var width = 0
            for (cp in line.replace("\t", "    ").codePoints()) {
                val w = if (cp < 0x1100) 1 else 2   // at most two columns; a narrow sign counted as wide only makes a shorter row
                if (width + w > ROW) {
                    val space = row.lastIndexOf(" ").takeIf { it > row.length / 2 }
                    rows += row.substring(0, space ?: row.length)
                    val rest = if (space == null) "" else row.substring(space + 1)
                    row.setLength(0)
                    row.append(rest)
                    width = rest.codePoints().map { if (it < 0x1100) 1 else 2 }.sum()
                }
                row.appendCodePoint(cp)
                width += w
            }
            return rows + row.toString()
        }

        private fun part(s: String) {
            out.append(s).append("\n\n")
        }

        override fun toString() = out.toString().trimEnd() + "\n"
    }

    /** Everything that the approval puts into the plan: what changes, why, the fields, the notes for the history and what changed meanwhile. */
    private fun sheet(p: PlanProposal, markdown: Boolean): String = Sheet(markdown).apply {
        head(1, whole(p))
        field(I18n.message("roadmap.why"), p.why)
        field(I18n.message("roadmap.from"), p.by)
        p.error?.let { warn(I18n.message("roadmap.stale", it)) }
        p.changes.forEachIndexed { i, c ->
            if (p.changes.size > 1) head(2, "${i + 1}. ${opening(c.op)}: ${c.title}")
            if (c.moved.isNotEmpty()) warn(I18n.message("roadmap.moved", c.moved.joinToString(", ", transform = ::label)))
            for (f in c.fields) {
                if (c.op == "add" && f.field == "title") continue   // it is in the heading
                if (c.op == "add" && f.old.isEmpty()) {
                    if (f.field == "summary") quote(f.new) else field(label(f.field), value(f.field, f.new))
                    continue
                }
                head(3, label(f.field) + (if (f.part) " (…)" else ""))
                field(I18n.message("roadmap.before"), value(f.field, f.old))
                field(I18n.message("roadmap.after"), value(f.field, f.new))
            }
            if (c.notes.isNotEmpty()) field(label("note"), c.notes.joinToString("\n"))
        }
    }.toString()

    fun page(p: PlanProposal): Page = Page(headline(p), sheet(p, markdown = true))

    /** The same as plain text for the dialog of the approval. */
    fun text(p: PlanProposal): String = sheet(p, markdown = false)

    private fun value(field: String, text: String): String = when {
        field == "status" && text.isNotEmpty() -> RoadmapRules.status(text)
        field == "parent" && text.isEmpty() -> I18n.message("roadmap.top")
        else -> text.ifEmpty { "—" }
    }

    private fun label(field: String): String = when (field) {
        "title" -> I18n.message("task.title")
        "summary", "details", "status", "parent", "note" -> I18n.message("roadmap.$field")
        else -> field
    }

    fun page(w: WorkNow): Page = Page(line(w.what), buildString {
        append(MarkdownText.fenced(listOfNotNull(w.what, "", w.who, w.branch, I18n.message("roadmap.minutes", w.minutes)).joinToString("\n")))
        if (w.files.isNotEmpty()) append("\n## ").append(I18n.message("roadmap.files")).append("\n\n").append(MarkdownText.fenced(w.files.joinToString("\n")))
        w.overlaps.forEach { append("\n").append(MarkdownText.fenced(I18n.message("roadmap.overlap", it.with) + "\n" + it.files.joinToString("\n"))) }
    })
}

/**
 * The decision about the open page of [proposal]. [decide] gets `true` for an approval and calls its second argument (EDT)
 * when the server accepted the decision; a cancelled question or a failure leaves the page as it is.
 */
class ProposalPage(val proposal: PlanProposal, val decide: (Boolean, () -> Unit) -> Unit) {
    companion object {
        val KEY: Key<ProposalPage> = Key.create("kolektyv.proposal")
    }
}

/** «Approve» / «Reject» above the whole text of a proposal; one that does not fit the plan any more can only be rejected. */
class ProposalBanner : EditorNotificationProvider {
    override fun collectNotificationData(project: Project, file: VirtualFile): Function<in FileEditor, out JComponent?>? {
        val page = file.getUserData(ProposalPage.KEY) ?: return null
        val p = page.proposal
        fun decide(approved: Boolean) = page.decide(approved) {
            file.putUserData(ProposalPage.KEY, null)
            EditorNotifications.getInstance(project).updateNotifications(file)
        }
        return Function { editor ->
            EditorNotificationPanel(editor, if (p.error == null) EditorNotificationPanel.Status.Info else EditorNotificationPanel.Status.Warning).apply {
                text = p.error?.let { I18n.message("roadmap.stale", PlanNowRules.line(it)) } ?: I18n.message("roadmap.confirm_proposal", PlanNowRules.headline(p))
                if (p.error == null) createActionLabel(I18n.message("knowledge.promote")) { decide(true) }
                createActionLabel(I18n.message("knowledge.reject")) { decide(false) }
            }
        }
    }
}
