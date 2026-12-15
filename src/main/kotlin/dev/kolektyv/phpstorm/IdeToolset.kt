package dev.kolektyv.phpstorm

import com.intellij.mcpserver.McpToolset
import com.intellij.mcpserver.annotations.McpDescription
import com.intellij.mcpserver.annotations.McpTool
import com.intellij.mcpserver.project
import kotlinx.coroutines.currentCoroutineContext

/**
 * The tools of this IDE for the roles of the Collective, on the MCP server of the IDE. Both only read: no window opens,
 * no file changes. The Collective calls them for a project that the user has open already.
 */
class IdeToolset : McpToolset {
    @McpTool(name = "kolektyv_inspect")
    @McpDescription(
        "Inspections of a change that is not in the project: each file as it was and as it is now, as text. " +
            "Answers with the problems the change adds. Writes nothing.",
    )
    suspend fun kolektyvInspect(
        @McpDescription("Paths relative to the project root") paths: List<String>,
        @McpDescription("The text of each file before the change; empty for a new file") before: List<String>,
        @McpDescription("The text of each file after the change") after: List<String>,
    ): String {
        require(paths.size == before.size && paths.size == after.size) { "paths, before and after must have the same length" }
        val files = paths.indices.map { ChangedFile(paths[it], before[it], after[it]) }
        return IdeTools.json(IdeTools.inspect(currentCoroutineContext().project, files))
    }

    @McpTool(name = "kolektyv_usages")
    @McpDescription("Every place of the project that refers to a class, method, function, field or constant declared in a file. Writes nothing.")
    suspend fun kolektyvUsages(
        @McpDescription("The file with the declaration, relative to the project root") path: String,
        @McpDescription("The name of the symbol, without $") name: String,
        @McpDescription("1-based line of the declaration, when the file declares the name more than once; 0 — any") line: Int = 0,
    ): String = IdeTools.json(IdeTools.usages(currentCoroutineContext().project, path, name, line))
}
