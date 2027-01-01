package dev.kolektyv.phpstorm

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.testFramework.LightVirtualFile

/** A folder of the code with the number of its [files], as the Collective groups it for the roles. */
data class ModuleInfo(val path: String, val files: Int)

/** [count] references from the files of the module [from] to the module [to]. */
data class ModuleLink(val from: String, val to: String, val count: Int)

/** A data model of the project: [columns] and [relations] are ready lines («email string nullable»). */
data class ModelInfo(val name: String, val table: String, val columns: List<String>, val relations: List<String>)

/** `GET /api/v1/projects/{id}/structure`: facts from the code that the roles of the Collective get. */
data class Structure(
    val map: String,
    val diagram: String?,
    val modules: List<ModuleInfo>,
    val links: List<ModuleLink>,
    val models: List<ModelInfo>,
)

object StructureJson {
    fun parse(json: String): Structure {
        val d = JsonParser.parseString(json).asJsonObject.objOrNull("data") ?: JsonObject()
        fun list(o: JsonObject, key: String) = o.arr(key).filter { it.isJsonObject }.map { it.asJsonObject }
        return Structure(
            d.str("map"), d.strOrNull("diagram")?.takeIf { it.isNotBlank() },
            list(d, "modules").map { ModuleInfo(it.str("path"), it.intOrNull("files") ?: 0) },
            list(d, "links").map { ModuleLink(it.str("from"), it.str("to"), it.intOrNull("count") ?: 0) },
            list(d, "models").map { m ->
                ModelInfo(
                    m.str("class"), m.str("table"),
                    list(m, "columns").map { c ->
                        listOfNotNull(
                            c.str("name"), c.str("type"), "PK".takeIf { c.boolOrNull("pk") == true }, "nullable".takeIf { c.boolOrNull("null") == true },
                            c.strOrNull("default")?.let { "default $it" }, c.strOrNull("cast")?.let { "cast $it" },
                        ).joinToString(" ")
                    },
                    list(m, "relations").map { r -> "${r.str("name")}() ${r.str("type")} → ${r.str("related")}" },
                )
            },
        )
    }
}

/** A read-only Markdown page built from the [Structure]. */
data class Page(val name: String, val text: String)

/** Pure: the pages of the tab «Knowledge». Every text of the project goes into a fence that it cannot close. */
object StructurePages {
    fun map(s: Structure) = Page(I18n.message("structure.map"), MarkdownText.fenced(s.map))

    /** The modules as a Mermaid diagram (the Markdown preview draws it); null — the server sent none. */
    fun diagram(s: Structure): Page? = s.diagram?.takeIf { "```" !in it }
        ?.let { Page(I18n.message("structure.diagram"), "```mermaid\n" + it.trimEnd() + "\n```\n") }

    fun model(m: ModelInfo): Page = Page(
        m.name.substringAfterLast('\\'),
        MarkdownText.fenced((listOf(m.name, m.table, "") + m.columns + (if (m.relations.isEmpty()) emptyList() else listOf("") + m.relations)).joinToString("\n")),
    )

    /** EDT. [offer] — the page is a proposal to the plan: its decision stands above the text ([ProposalBanner]). */
    fun open(project: Project, page: Page, offer: ProposalPage? = null) {
        val safe = page.name.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "-").take(80)
        val file = LightVirtualFile("$safe.md", FileTypeManager.getInstance().getFileTypeByExtension("md"), page.text).apply {
            isWritable = false
            offer?.let { putUserData(ProposalPage.KEY, it) }
        }
        OpenFileDescriptor(project, file).navigate(true)
    }
}
