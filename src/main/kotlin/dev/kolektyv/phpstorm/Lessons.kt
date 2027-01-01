package dev.kolektyv.phpstorm

import com.google.gson.JsonParser
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.EditorNotificationPanel
import com.intellij.ui.EditorNotificationProvider
import com.intellij.ui.EditorNotifications
import java.util.function.Function
import javax.swing.JComponent

/**
 * A lesson draft (`GET /api/v1/skills`): a rule a model wrote after a task, for the prompts of a role. [awaiting] —
 * `human` when the curator passed it to the user (or there is no curator), `curator` while the curator decides;
 * [body], [reason], [curatorReason] — model text.
 */
data class Lesson(
    val versionId: Long,
    val name: String,
    val version: Int,
    val status: String,
    val scope: String,
    val title: String,
    val body: String,
    val reason: String,
    val awaiting: String,
    val curatorReason: String?,
    /** The project the lesson belongs to; null — a lesson of the user or a global one (or a server before `project`). */
    val projectId: String? = null,
    val projectName: String? = null,
    /** The server said the project (`project`, even null): false — a server before kolektyv#71 that cannot filter. */
    val projectKnown: Boolean = true,
)

object LessonJson {
    fun parse(json: String): List<Lesson> =
        JsonParser.parseString(json).asJsonObject.arr("data").filter { it.isJsonObject }.map { it.asJsonObject }.map {
            Lesson(
                it.longOrNull("version_id") ?: 0L, it.str("name"), it.intOrNull("version") ?: 0, it.str("status"),
                it.str("scope"), it.str("title"), it.str("body"), it.str("reason"),
                // a server before `awaiting`: every draft is the human's (its web page listed them all)
                it.strOrNull("awaiting") ?: if (it.str("status") == "draft") "human" else "",
                it.strOrNull("curator_reason")?.takeIf { r -> r.isNotBlank() },
                it.objOrNull("project")?.strOrNull("id")?.takeIf { id -> id.isNotBlank() },
                it.objOrNull("project")?.strOrNull("name")?.takeIf { n -> n.isNotBlank() },
                it.has("project"),
            )
        }.filter { it.versionId > 0 }
}

/** Pure rules of the lessons of the panel. */
object LessonRules {
    const val POLL_MS = 60_000L

    /** At most this many lessons open in one click (each is an editor tab). */
    const val OPEN_MAX = 10

    /**
     * Pure: the server does not say the project of a lesson (before kolektyv#71), so in a bound project lessons of
     * other projects can show — the user is told (review of PR #10).
     */
    fun unfiltered(all: List<Lesson>, projectId: String?): Boolean = projectId != null && all.any { !it.projectKnown }

    /** The server sends at most this many lessons in one answer (`SkillController::index`, `limit(200)`). */
    const val SERVER_LIMIT = 200

    /**
     * Pure: the answer to `?awaiting=human` came unfiltered and full (issue #12) — a server before kolektyv#112 ignores
     * the parameter and sends the [SERVER_LIMIT] newest drafts, mostly the curator's; a draft passed to the user that is
     * older than them is not in the answer, so the list may be incomplete. A server that filters sends only `human`.
     */
    fun mayMissLessons(all: List<Lesson>): Boolean = all.size >= SERVER_LIMIT && all.any { it.awaiting != "human" }

    /** Pure: what the panel shows — the drafts the user decides and a status line ([unfiltered], [mayMissLessons]) or null. */
    fun shown(all: List<Lesson>, projectId: String?): Pair<List<Lesson>, String?> = forHuman(all, projectId) to listOfNotNull(
        I18n.message("lessons.no_project_filter").takeIf { unfiltered(all, projectId) },
        I18n.message("lessons.maybe_incomplete", SERVER_LIMIT).takeIf { mayMissLessons(all) },
    ).joinToString(" · ").ifEmpty { null }

    /**
     * Drafts the user decides. [projectId] — the project bound to this IDE project: only its lessons and the lessons of
     * no project (the server filters with `?project=` too; a lesson of another project never shows here — calculacore
     * showed four kredenc drafts, 2026-12-11). null — every project («all projects» or no binding).
     */
    fun forHuman(all: List<Lesson>, projectId: String? = null): List<Lesson> = all.filter {
        it.status == "draft" && it.awaiting == "human" && (projectId == null || it.projectId == null || it.projectId == projectId)
    }
}

/** Lesson drafts open as read-only Markdown files with «Схвалити» / «Відхилити» above them ([LessonBanner]). */
object LessonFiles {
    data class Ref(val url: String, val lesson: Lesson)

    val REF: Key<Ref> = Key.create("kolektyv.lesson")

    /**
     * Pure: what the file shows. Model text goes in fenced blocks, verbatim: the Markdown preview hides HTML comments
     * and tags, and the body goes into prompts as written — the human approves exactly what the role will read.
     */
    fun text(l: Lesson): String = buildString {
        append("# ").append(MarkdownText.line(l.title.ifBlank { l.name })).append("\n\n")
        append(MarkdownText.line("${l.name} v${l.version} · ${l.scope}" + (l.projectName?.let { " · $it" } ?: ""))).append("\n\n")
        if (l.reason.isNotBlank()) append(MarkdownText.fenced(l.reason)).append("\n")
        append(MarkdownText.fenced(l.body))
    }

    /** Pure: the tab name; no path separators (the name comes from the server). */
    fun name(l: Lesson): String =
        I18n.message("lessons.file", l.name.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "-").take(60), l.version) + ".md"

    fun open(project: Project, url: String, lessons: List<Lesson>) {
        val type = FileTypeManager.getInstance().getFileTypeByExtension("md")
        lessons.take(LessonRules.OPEN_MAX).forEachIndexed { i, l ->
            val file = LightVirtualFile(name(l), type, text(l)).apply {
                isWritable = false
                putUserData(REF, Ref(url, l))
            }
            OpenFileDescriptor(project, file).navigate(i == 0)
        }
    }
}

/** «Схвалити» / «Відхилити» above a lesson draft; the decision goes to the server the lesson came from. */
class LessonBanner : EditorNotificationProvider {
    override fun collectNotificationData(project: Project, file: VirtualFile): Function<in FileEditor, out JComponent?>? {
        val ref = file.getUserData(LessonFiles.REF) ?: return null
        if (ref.lesson.status != "draft") return null
        return Function { editor ->
            EditorNotificationPanel(editor, EditorNotificationPanel.Status.Info).apply {
                text = ref.lesson.curatorReason?.let { I18n.message("lessons.banner", it.take(300)) } ?: I18n.message("lessons.banner_plain")
                createActionLabel(I18n.message("knowledge.promote")) { decide(project, file, ref, "promote") }
                createActionLabel(I18n.message("knowledge.reject")) { decide(project, file, ref, "reject") }
            }
        }
    }

    private fun decide(project: Project, file: VirtualFile, ref: LessonFiles.Ref, decision: String) {
        val app = ApplicationManager.getApplication()
        app.executeOnPooledThread {
            val failure = try {
                val c = CollectiveConnection.read()
                if (ServerOrigin.of(c.url) != ServerOrigin.of(ref.url)) throw IllegalStateException(I18n.message("knowledge.other_server"))
                CollectiveApi(c.url, c.token).decideLesson(ref.lesson.versionId, decision)
                null
            } catch (e: CollectiveApiException) {
                e.message
            } catch (e: CredentialReadFailed) {
                I18n.message("error.token_read", e.message)
            } catch (e: IllegalStateException) {
                e.message
            }
            app.invokeLater({
                if (failure != null) {
                    com.intellij.openapi.ui.Messages.showErrorDialog(project, DialogText.plain(failure), I18n.message("product.name"))
                } else {
                    val status = if (decision == "promote") "active" else "rejected"
                    file.putUserData(LessonFiles.REF, ref.copy(lesson = ref.lesson.copy(status = status)))
                    EditorNotifications.getInstance(project).updateNotifications(file)
                    LessonState.getInstance(project).invalidate()
                }
            }, project.disposed)
        }
    }
}

/** When the panel asks for the lesson drafts again (card thread): once a minute, at once after a decision or a new connection. */
@Service(Service.Level.PROJECT)
class LessonState {
    @Volatile private var gen = -1L
    @Volatile private var projectId: String? = null
    @Volatile private var nextAt = 0L

    /** Due once a minute, and at once when the connection or the bound project changed. */
    fun due(gen: Long, projectId: String?, now: Long): Boolean = gen != this.gen || projectId != this.projectId || now >= nextAt

    fun checked(gen: Long, projectId: String?, now: Long) {
        this.gen = gen
        this.projectId = projectId
        nextAt = now + LessonRules.POLL_MS
    }

    fun invalidate() {
        nextAt = 0L
    }

    companion object {
        fun getInstance(project: Project): LessonState = project.getService(LessonState::class.java)
    }
}

/**
 * Pure: a message of an IDE dialog. The dialog may read it as HTML, and the names in it come from a model or a server:
 * without «<» and «>» there is no tag (an entity only shows its character), and hidden characters are made visible.
 */
object DialogText {
    fun plain(text: String): String = MarkdownText.visible(text).replace('<', '‹').replace('>', '›')
}

/** Model text in a Markdown file shown as written (no hidden HTML, no spoofed formatting). */
object MarkdownText {
    /** A fenced block longer than any run of backticks in [text]: the text cannot close it. */
    fun fenced(text: String): String {
        val shown = visible(text.trimEnd())
        val longest = Regex("`+").findAll(shown).maxOfOrNull { it.value.length } ?: 0
        val fence = "`".repeat(maxOf(3, longest + 1))
        return fence + "text\n" + shown + "\n" + fence + "\n"
    }

    /**
     * Invisible characters made visible as «⟦U+XXXX⟧»: format characters (Cf — zero-width, bidi controls, the Unicode
     * tag block U+E0000–E007F that models read as text) and control characters other than a line break and a tab. A
     * model still reads them, so the human must see them too (security review of PR #9).
     */
    fun visible(text: String): String = buildString {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (hidden(cp)) append("⟦U+").append(Integer.toHexString(cp).uppercase().padStart(4, '0')).append("⟧") else appendCodePoint(cp)
            i += Character.charCount(cp)
        }
    }

    private val HIDDEN_TYPES = setOf(
        Character.FORMAT, Character.CONTROL, Character.PRIVATE_USE, Character.UNASSIGNED, Character.SURROGATE,
        Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
    ).map { it.toInt() }.toSet()

    /**
     * Pure: a character the human does not see (or sees as something else) — denied by category (format, control,
     * private use, unassigned, surrogate, line / paragraph separators), spaces other than the ASCII one, variation
     * selectors, the whole plane-14 block, Hangul fillers and the blank Braille pattern; a line break and a tab stay.
     */
    fun hidden(cp: Int): Boolean = when {
        cp == '\n'.code || cp == '\t'.code -> false
        Character.getType(cp) in HIDDEN_TYPES -> true
        Character.getType(cp) == Character.SPACE_SEPARATOR.toInt() -> cp != ' '.code
        cp in 0xFE00..0xFE0F || cp in 0xE0000..0xE0FFF -> true
        cp == 0x115F || cp == 0x1160 || cp == 0x3164 || cp == 0xFFA0 || cp == 0x2800 -> true
        else -> false
    }

    /**
     * A text of a model as paragraphs that wrap. Only bullets, bold and headings (as bold) keep their look; every other
     * markup stays as characters, so nothing in the text is hidden, and a number of a list is the number in the text.
     */
    fun prose(text: String): String = text.trimEnd().lines().joinToString("\n") { raw ->
        val bullet = Regex("""^(\s*)[-*]\s+(.+)$""").find(raw)
        val heading = Regex("""^\s*#{1,6}\s+(.+)$""").find(raw)
        when {
            raw.isBlank() -> ""
            bullet != null -> (if (bullet.groupValues[1].length >= 2) "   " else "") + "- " + inline(bullet.groupValues[2]) + "  "
            heading != null -> "**" + line(heading.groupValues[1]) + "**  "
            else -> inline(raw) + "  "
        }
    }

    private fun inline(text: String): String = line(text)
        .replace(Regex("^="), "\\\\=")   // a line of «=» would make a heading of the line above
        .replace(Regex("""\\\*\\\*(?=\S)(.+?)(?<=\S)\\\*\\\*"""), "**$1**")

    /** One line of plain text: Markdown and HTML characters escaped, line breaks become spaces. */
    fun line(text: String): String =
        visible(text).replace(Regex("\\s+"), " ").trim().replace(Regex("""([\\`*_{}\[\]()#+\-.!|<>~&])"""), "\\\\$1")
}
