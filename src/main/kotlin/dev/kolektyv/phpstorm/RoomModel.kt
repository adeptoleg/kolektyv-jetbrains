package dev.kolektyv.phpstorm

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.time.ZoneId
import java.util.Base64

/**
 * Pure model of the task room page (the JCEF tab, `resources/kolektyv/room.*`). The page gets only data: every text
 * of the server is a plain string that the page puts into the DOM as text (never as HTML), split into segments so
 * file paths and project images become links without any markup from the server.
 */
object RoomModel {
    /** `{t: "text", v}` / `{t: "path", path, line}` / `{t: "image", path}`. */
    fun segments(text: String, exists: ((String) -> Boolean)?): List<Map<String, Any?>> {
        val out = mutableListOf<Map<String, Any?>>()
        var at = 0
        for (ref in PathLinks.find(text, exists)) {
            if (ref.start > at) out += mapOf("t" to "text", "v" to text.substring(at, ref.start))
            val image = RoomImages.isImage(ref.path) && exists?.invoke(ref.path) == true
            out += if (image) {
                mapOf("t" to "image", "path" to ref.path, "v" to text.substring(ref.start, ref.end))
            } else {
                mapOf("t" to "path", "path" to ref.path, "line" to ref.line, "v" to text.substring(ref.start, ref.end))
            }
            at = ref.end
        }
        if (at < text.length) out += mapOf("t" to "text", "v" to text.substring(at))
        return out
    }

    fun card(view: CardView, card: TaskCard, exists: ((String) -> Boolean)?): Map<String, Any?> = mapOf(
        "id" to card.id,
        "title" to card.title,
        "status" to card.status,
        "statusText" to StatusText.of(card.status),
        "review" to card.planWaits,
        "header" to view.header?.let { I18n.message("panel.header", StatusText.of(it.status), it.spend) },
        "spent" to card.spentUsd,
        "budget" to card.budgetUsd,
        "decisions" to view.decisions.map(::decision),
        "plan" to plan(card, exists),
        "nodes" to card.nodes.mapIndexed { i, n ->
            mapOf(
                "id" to n.id, "n" to i + 1, "title" to n.title, "status" to n.status, "attempts" to n.attempts,
                "statusText" to StatusText.of(n.status, n.attempts),
                "child" to (n.parentId != null),
                "goal" to text(n.goal, exists),
                "doneWhen" to text(n.doneWhen, exists),
                "files" to PlanText.files(n).map { mapOf("action" to PlanText.action(it.action), "read" to (it.action == "read"), "path" to file(it.path, exists)) },
                "after" to PlanText.after(n, card),
                "check" to MarkdownText.visible(n.verifyCommand ?: card.plan.verifyCommand ?: ""),
                "rules" to card.plan.decisionMap[n.id].orEmpty().joinToString(", "),
                "decisions" to (view.nodes.firstOrNull { it.id == n.id }?.decisions ?: emptyList()).map(::decision),
            )
        },
        "questions" to view.questions.map { q ->
            mapOf("id" to q.id, "askedBy" to q.askedBy, "body" to segments(q.body, exists), "enabled" to q.sendEnabled)
        },
    )

    private fun decision(d: DecisionView) = mapOf(
        "key" to d.key, "decision" to d.decision, "label" to Decisions.label(d.decision), "enabled" to d.enabled, "why" to d.why,
    )

    /** What the user decides on, besides the steps: the plan section of the page. */
    private fun plan(card: TaskCard, exists: ((String) -> Boolean)?): Map<String, Any?> {
        val p = card.plan
        fun decisions(of: List<PlanDecision>) = of.map {
            mapOf("id" to it.id, "text" to text(it.text, exists), "basis" to if (it.byHuman) null else PlanText.basis(it.basis), "quote" to it.quote?.let(MarkdownText::visible))
        }
        return mapOf(
            "goal" to text(p.goal, exists),
            "check" to MarkdownText.visible(p.verifyCommand ?: ""),
            "summary" to PlanText.summary(card),
            "progress" to PlanText.progress(card),
            "critic" to p.criticPending,
            "uncommitted" to p.uncommitted?.let { u ->
                mapOf("files" to u.files.map { file(it, exists) }, "more" to (u.count - u.files.size).takeIf { it > 0 }?.let { I18n.message("plan.more_files", it) },
                    "found" to (u.count > 0), "why" to MarkdownText.visible(u.why))
            },
            "undecided" to decisions(p.undecided),
            "undecidedTitle" to I18n.message("plan.undecided", p.undecided.size),
            "human" to decisions(p.decisions - p.undecided.toSet()),
            "humanTitle" to I18n.message("plan.human", p.decisions.size - p.undecided.size),
            "deferred" to p.deferred.map { mapOf("title" to MarkdownText.visible(it.title), "why" to MarkdownText.visible(it.why)) },
            "deferredTitle" to I18n.message("plan.deferred", p.deferred.size),
        )
    }

    /** [segments] of a text that the user approves: hidden characters are shown, and an image stays a link (the plan is read, not looked at). */
    private fun text(raw: String, exists: ((String) -> Boolean)?): List<Map<String, Any?>> =
        segments(MarkdownText.visible(raw.replace("\r\n", "\n").trim()), exists).map { if (it["t"] == "image") it + ("t" to "path") + ("line" to null) else it }

    /** One file name: a link when the project has the file now (a step can create it), else plain text. */
    private fun file(path: String, exists: ((String) -> Boolean)?): Map<String, Any?> = MarkdownText.visible(path).let {
        if (it == path && exists?.invoke(path) == true) mapOf("t" to "path", "path" to path, "line" to null, "v" to path) else mapOf("t" to "text", "v" to it)
    }

    fun event(e: FeedEvent, exists: ((String) -> Boolean)?, zone: ZoneId = ZoneId.systemDefault()): Map<String, Any?> = mapOf(
        "id" to e.id,
        "time" to FeedFormat.time(e.createdAt, zone),
        "kind" to e.kind,
        "role" to e.actorRole,
        "body" to segments(e.summary, exists),
    )

    /** Texts of the page in the language of the plugin. */
    fun texts(): Map<String, String> = TEXT_KEYS.associateWith { I18n.message(it) }

    val TEXT_KEYS = listOf(
        "room.loading", "room.send", "room.message_hint", "room.answer", "room.answer_hint", "room.questions",
        "room.feed", "room.chart_spend", "room.chart_attempts", "room.budget_none", "room.image_failed",
        "room.newer", "plan.title", "plan.view", "plan.after", "plan.rules", "plan.task_check", "plan.more", "plan.less",
        "plan.critic", "plan.uncommitted", "plan.task_goal", "task.goal", "roadmap.files", "step.check", "step.done_when",
    )

    /** The page script argument: JSON that is also a JavaScript expression (HTML characters escaped). */
    fun json(value: Any?): String = GSON.toJson(value)

    private val GSON: Gson = GsonBuilder().serializeNulls().create()
}

/** Pure: the words about a plan that waits for the user, one for the page of the room, the questions and [PlanPage]. */
object PlanText {
    /** How much the plan is, and how much of it was decided without the user. */
    fun summary(card: TaskCard): List<String> = listOfNotNull(
        I18n.message("plan.sum_steps", card.nodes.size),
        card.nodes.flatMap { it.files }.filter { it.action != "read" }.map { it.path }.toSet().size.takeIf { it > 0 }?.let { I18n.message("plan.sum_files", it) },
        card.plan.undecided.size.takeIf { it > 0 }?.let { I18n.message("plan.undecided", it) },
    )

    /** Steps that are done, of the steps that do work (a split step gave its work to its parts). */
    fun progress(card: TaskCard): String {
        val work = card.nodes.filter { it.status != "split" && it.status != TaskStatuses.CANCELLED }
        return I18n.message("plan.progress", work.count { it.status == TaskStatuses.DONE }, work.size)
    }

    /** Files that change come first. */
    fun files(n: NodeInfo): List<PlanFile> = n.files.sortedBy { it.action == "read" }

    fun action(action: String): String = if (action in setOf("create", "modify", "read")) I18n.message("plan.file_$action") else action

    fun basis(basis: String): String = if (basis in setOf("repository", "assumption")) I18n.message("plan.basis_$basis") else basis

    /** The numbers of the steps that [n] waits for. */
    fun after(n: NodeInfo, card: TaskCard): String =
        n.dependsOn.joinToString(", ") { id -> card.nodes.indexOfFirst { it.id == id }.let { if (it < 0) "?" else "${it + 1}" } }
}

/** Pure: the plan as a Markdown page, for an IDE without the room tab (no JCEF). Model texts stay in fences. */
object PlanPage {
    fun page(card: TaskCard): Page {
        val p = card.plan
        val out = StringBuilder()
        fun part(title: String, text: String, level: Int = 2) {
            if (text.isNotBlank()) out.append("#".repeat(level)).append(' ').append(title).append("\n\n").append(MarkdownText.fenced(text)).append('\n')
        }
        out.append(PlanText.summary(card).joinToString("  \n")).append("\n\n")
        if (p.criticPending) out.append(I18n.message("plan.critic")).append("\n\n")
        p.uncommitted?.let { u ->
            part(if (u.count > 0) I18n.message("plan.uncommitted") else "!",
                (u.files + listOfNotNull((u.count - u.files.size).takeIf { it > 0 }?.let { I18n.message("plan.more_files", it) }) + u.why).joinToString("\n"))
        }
        part(I18n.message("plan.undecided", p.undecided.size), p.undecided.joinToString("\n") { "${it.id}. ${it.text} (${PlanText.basis(it.basis)})" })
        card.nodes.forEachIndexed { i, n ->
            part("${i + 1}", n.title)
            part(I18n.message("roadmap.files"), PlanText.files(n).joinToString("\n") { "${PlanText.action(it.action)}  ${it.path}" }, 3)
            part(I18n.message("plan.after"), PlanText.after(n, card), 3)
            part(I18n.message("step.check"), n.verifyCommand ?: p.verifyCommand ?: "", 3)
            part(I18n.message("step.done_when"), n.doneWhen, 3)
            part(I18n.message("task.goal"), n.goal, 3)
        }
        val mine = p.decisions.filter { it.byHuman }
        part(I18n.message("plan.human", mine.size), mine.joinToString("\n") { "${it.id}. ${it.text}" + (it.quote?.let { q -> " «$q»" } ?: "") })
        part(I18n.message("plan.deferred", p.deferred.size), p.deferred.joinToString("\n") { it.title + " — " + it.why })
        part(I18n.message("plan.task_goal"), p.goal)
        return Page(I18n.message("planning.plan") + " " + card.title, out.toString())
    }
}

/** A request of the page ([RoomRequests.parse]). */
sealed class RoomRequest {
    data object Ready : RoomRequest()
    data object Refresh : RoomRequest()
    data class Send(val text: String) : RoomRequest()
    data class Answer(val questionId: String, val text: String) : RoomRequest()
    data class Decide(val key: String, val decision: String) : RoomRequest()
    data class Open(val path: String, val line: Int?) : RoomRequest()
    data class Image(val path: String) : RoomRequest()
    data class Url(val url: String) : RoomRequest()
}

/**
 * Pure parsing of the page requests. The page is ours, but its DOM shows server text: every field is checked here
 * (type, length, known values), and an unknown or malformed request is dropped.
 */
object RoomRequests {
    const val MAX_TEXT = 20_000
    private const val MAX_ID = 64
    private const val MAX_PATH = 1024
    private val DECISIONS = setOf(
        Decisions.PLAN, Decisions.APPROVE, Decisions.REJECT, Decisions.PAUSE, Decisions.RESUME,
        Decisions.ACCEPT, Decisions.RETRY, Decisions.CANCEL,
    )
    private val KEY = Regex("(task|node):[0-9a-z]{1,$MAX_ID}")

    fun parse(raw: String?): RoomRequest? {
        if (raw == null || raw.length > MAX_TEXT * 2) return null
        val o = try {
            JsonParser.parseString(raw).takeIf { it.isJsonObject }?.asJsonObject
        } catch (_: RuntimeException) {
            null
        } ?: return null
        return when (o.strOrNull("op")) {
            "ready" -> RoomRequest.Ready
            "refresh" -> RoomRequest.Refresh
            "send" -> text(o)?.let { RoomRequest.Send(it) }
            "answer" -> {
                val id = o.strOrNull("id")?.takeIf { it.length in 1..MAX_ID } ?: return null
                text(o)?.let { RoomRequest.Answer(id, it) }
            }
            "decide" -> {
                val key = o.strOrNull("key")?.takeIf { KEY.matches(it) } ?: return null
                val d = o.strOrNull("decision")?.takeIf { it in DECISIONS } ?: return null
                RoomRequest.Decide(key, d)
            }
            "open" -> path(o)?.let { RoomRequest.Open(it, o.intOrNull("line")?.takeIf { l -> l > 0 }) }
            "image" -> path(o)?.let { RoomRequest.Image(it) }
            "url" -> o.strOrNull("url")?.takeIf { it.length <= 2048 && SAFE_URL.matches(it) }?.let { RoomRequest.Url(it) }
            else -> null
        }
    }

    private val SAFE_URL = Regex("""(?i)https?://[^\s<>"']+""")

    private fun text(o: JsonObject): String? =
        o.strOrNull("text")?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_TEXT }

    private fun path(o: JsonObject): String? =
        o.strOrNull("path")?.takeIf { it.isNotEmpty() && it.length <= MAX_PATH && '\u0000' !in it }
}

/**
 * Project images for the room page: only a file of the project folder (also after symbolic links are resolved), only
 * an image type, at most [MAX_BYTES]. The page gets a `data:` URI; it never loads anything by itself.
 */
object RoomImages {
    const val MAX_BYTES = 5L * 1024 * 1024
    private val TYPES = mapOf(
        "png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "gif" to "image/gif",
        "webp" to "image/webp", "svg" to "image/svg+xml",
    )

    fun isImage(path: String): Boolean = path.substringAfterLast('.', "").lowercase() in TYPES

    /** The file of [relative] inside [base], or null when it leaves the folder, is no image or is too big. */
    fun resolve(base: Path, relative: String): Path? {
        if (!isImage(relative)) return null
        val root = try {
            base.toRealPath()
        } catch (_: Exception) {
            return null
        }
        val target = try {
            root.resolve(relative).normalize()
        } catch (_: InvalidPathException) {
            return null
        }
        if (!target.startsWith(root)) return null
        val real = try {
            target.toRealPath()
        } catch (_: Exception) {
            return null
        }
        if (!real.startsWith(root) || !Files.isRegularFile(real)) return null
        return real.takeIf { Files.size(it) <= MAX_BYTES }
    }

    /** `data:<type>;base64,…` of [relative] in [base]; null when [resolve] refuses it. */
    fun dataUri(base: Path, relative: String): String? {
        val file = resolve(base, relative) ?: return null
        val type = TYPES[relative.substringAfterLast('.').lowercase()] ?: return null
        // bounded read without following a link that replaced the file after the check: a file that grew past the
        // limit meanwhile is refused, never read whole
        val bytes = try {
            Files.newInputStream(file, java.nio.file.LinkOption.NOFOLLOW_LINKS).use { it.readNBytes((MAX_BYTES + 1).toInt()) }
        } catch (_: Exception) {
            return null
        }
        if (bytes.size > MAX_BYTES) return null
        return "data:$type;base64," + Base64.getEncoder().encodeToString(bytes)
    }
}
