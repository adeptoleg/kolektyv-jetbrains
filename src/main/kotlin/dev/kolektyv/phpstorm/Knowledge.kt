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

/** A knowledge document of a Collective project (`GET /api/v1/projects/{id}/knowledge`); [body] and [diagram] — model text. */
data class KnowledgeDoc(
    val id: Long,
    val audience: String,
    val version: Int,
    val status: String,
    val body: String,
    val diagram: String?,
)

/**
 * What the Collective knows about a project: [state] — `none` (never collected), `collecting` (the documenter role works),
 * `drafts` (drafts wait for the human), `ready` (approved documents); [failed] — the last collection ended in failure.
 */
data class Knowledge(
    val projectId: String,
    val state: String,
    val active: List<KnowledgeDoc>,
    val drafts: List<KnowledgeDoc>,
    val failed: Boolean,
)

object KnowledgeJson {
    fun parse(projectId: String, json: String): Knowledge {
        val d = JsonParser.parseString(json).asJsonObject.objOrNull("data") ?: com.google.gson.JsonObject()
        fun doc(o: com.google.gson.JsonObject) = KnowledgeDoc(
            o.longOrNull("id") ?: 0L, o.str("audience"), o.intOrNull("version") ?: 0, o.str("status"), o.str("body"),
            o.strOrNull("diagram")?.takeIf { it.isNotBlank() },
        )
        val active = d.objOrNull("active")?.let { a ->
            listOfNotNull(a.objOrNull("humans")?.let(::doc), a.objOrNull("models")?.let(::doc))
        } ?: emptyList()
        val drafts = d.arr("drafts").filter { it.isJsonObject }.map { doc(it.asJsonObject) }
        val session = d.objOrNull("session")?.str("status")
        return Knowledge(projectId, d.str("state").ifEmpty { "none" }, active, drafts, session == "failed" || session == "killed")
    }
}

/**
 * Knowledge documents open as read-only Markdown files in the editor (the Markdown preview of the IDE shows them,
 * the module diagram as a ```mermaid block); a draft gets «Схвалити» / «Відхилити» above it ([KnowledgeBanner]).
 */
object KnowledgeFiles {
    /** Which document a knowledge file shows: decisions go to this server, project and document. */
    data class Ref(val url: String, val projectId: String, val doc: KnowledgeDoc)

    val REF: Key<Ref> = Key.create("kolektyv.knowledge")

    /** Pure: the text of the file — the body, then the diagram of modules as a Mermaid block. */
    fun text(doc: KnowledgeDoc): String {
        // the description for models goes into prompts as written: shown verbatim (the preview hides HTML comments)
        if (doc.audience == "models") return MarkdownText.fenced(doc.body) + (doc.diagram?.let { "\n" + MarkdownText.fenced(it) } ?: "")
        val body = doc.body.trimEnd()
        val diagram = doc.diagram ?: return body + "\n"
        return body + "\n\n```mermaid\n" + diagram.trimEnd() + "\n```\n"
    }

    /** Pure: the tab name; no path separators (the project name comes from the server). */
    fun name(projectName: String, doc: KnowledgeDoc): String {
        val who = I18n.message(if (doc.audience == "models") "knowledge.for_models" else "knowledge.for_humans")
        val key = if (doc.status == "draft") "knowledge.file_draft" else "knowledge.file_active"
        val safe = projectName.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "-").take(60)
        return I18n.message(key, safe, who, doc.version) + ".md"
    }

    /** EDT: opens [docs] (people first), the first one focused. */
    fun open(project: Project, url: String, projectId: String, projectName: String, docs: List<KnowledgeDoc>) {
        val type = FileTypeManager.getInstance().getFileTypeByExtension("md")
        docs.sortedBy { if (it.audience == "humans") 0 else 1 }.forEachIndexed { i, doc ->
            val file = LightVirtualFile(name(projectName, doc), type, text(doc)).apply {
                isWritable = false
                putUserData(REF, Ref(url, projectId, doc))
            }
            OpenFileDescriptor(project, file).navigate(i == 0)
        }
    }
}

/** «Схвалити» / «Відхилити» above a knowledge draft; the decision goes to the server the draft came from. */
class KnowledgeBanner : EditorNotificationProvider {
    override fun collectNotificationData(project: Project, file: VirtualFile): Function<in FileEditor, out JComponent?>? {
        val ref = file.getUserData(KnowledgeFiles.REF) ?: return null
        if (ref.doc.status != "draft") return null
        return Function { editor ->
            EditorNotificationPanel(editor, EditorNotificationPanel.Status.Info).apply {
                text = I18n.message("knowledge.draft_banner")
                createActionLabel(I18n.message("knowledge.promote")) { decide(project, file, ref, "promote") }
                createActionLabel(I18n.message("knowledge.reject")) { decide(project, file, ref, "reject") }
            }
        }
    }

    private fun decide(project: Project, file: VirtualFile, ref: KnowledgeFiles.Ref, decision: String) {
        val app = ApplicationManager.getApplication()
        app.executeOnPooledThread {
            val failure = try {
                val c = CollectiveConnection.read()
                // only the server the draft came from: another server has other projects and documents
                if (ServerOrigin.of(c.url) != ServerOrigin.of(ref.url)) throw IllegalStateException(I18n.message("knowledge.other_server"))
                CollectiveApi(c.url, c.token).decideKnowledge(ref.projectId, ref.doc.id, decision)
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
                    file.putUserData(KnowledgeFiles.REF, ref.copy(doc = ref.doc.copy(status = status)))
                    EditorNotifications.getInstance(project).updateNotifications(file)
                    KnowledgeState.getInstance(project).invalidate()
                }
            }, project.disposed)
        }
    }
}

/**
 * When the panel asks the server about the knowledge of the bound project again (poll thread): soon while it is
 * collected or waits for the human, rarely once approved; at once after a decision ([invalidate]) or another project.
 */
@Service(Service.Level.PROJECT)
class KnowledgeState {
    /** «<connection generation>:<project id>» of the last answer: a new connection (or server) asks at once. */
    @Volatile private var key: String? = null
    @Volatile private var nextAt = 0L

    fun due(projectId: String, gen: Long, now: Long): Boolean = "$gen:$projectId" != key || now >= nextAt

    fun loaded(k: Knowledge, gen: Long, now: Long) {
        key = "$gen:${k.projectId}"
        nextAt = now + KnowledgeRules.pollMs(k.state)
    }

    fun failed(projectId: String, gen: Long, now: Long) {
        key = "$gen:$projectId"
        nextAt = now + KnowledgeRules.RETRY_MS
    }

    fun invalidate() {
        nextAt = 0L
    }

    companion object {
        fun getInstance(project: Project): KnowledgeState = project.getService(KnowledgeState::class.java)
    }
}

/** Pure rules of the knowledge line of the panel. */
object KnowledgeRules {
    const val RETRY_MS = 60_000L

    fun pollMs(state: String): Long = when (state) {
        "collecting" -> 10_000L
        "ready" -> 300_000L
        else -> 30_000L
    }

    /** The step of the knowledge of a bound project: collect it, review the drafts, open it, or nothing yet. */
    fun step(k: Knowledge?): SetupStep = when (k?.state) {
        "none" -> SetupStep.COLLECT_KNOWLEDGE
        "drafts" -> SetupStep.REVIEW_DRAFTS
        "ready" -> SetupStep.OPEN_KNOWLEDGE
        else -> SetupStep.NONE
    }
}
