package dev.kolektyv.phpstorm

import com.intellij.ide.RecentProjectsManager
import com.intellij.ide.RecentProjectsManagerBase
import com.intellij.ide.impl.OpenProjectTask
import com.intellij.ide.impl.ProjectUtil
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.project.ProjectManager
import java.nio.file.Files
import java.nio.file.Path

/**
 * Opens the main folder of a project when a task starts in it. The command line `phpstorm <folder>` asks «this window or a
 * new one?» each time, and a folder that the IDE does not know adds a new project to the recent ones: so the window is
 * always new, and only a project that the user opened and trusted before is taken. A folder of a task never opens.
 */
object MainFolder {
    /** Why the folder can not open, or null. Paths are compared as the IDE stores them: with `/`, without one at the end. */
    fun refusal(path: String, recent: Collection<String>, isFolder: (String) -> Boolean, trusted: (String) -> Boolean): String? {
        val p = normal(path)
        return when {
            ChangeRules.taskFolder(p) || recent.none { normal(it) == p } -> "unknown"
            !isFolder(p) -> "missing"
            !trusted(p) -> "untrusted"
            else -> null
        }
    }

    suspend fun open(path: String): String {
        val p = normal(path)
        if (ProjectManager.getInstance().openProjects.any { normal(it.basePath ?: "") == p }) return "open"
        val recent = (RecentProjectsManager.getInstance() as? RecentProjectsManagerBase)?.getRecentPaths().orEmpty()
        refusal(p, recent, { Files.isDirectory(Path.of(it)) }, { TrustedProjects.isProjectTrusted(Path.of(it)) })?.let { return it }
        val project = ProjectUtil.openOrImportAsync(Path.of(p), OpenProjectTask.build().withForceOpenInNewFrame(true))
        return if (project == null) "failed" else "opened"
    }

    private fun normal(path: String) = path.replace('\\', '/').trimEnd('/')
}
