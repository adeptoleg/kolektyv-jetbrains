package dev.kolektyv.phpstorm

import com.intellij.ide.RecentProjectsManager
import com.intellij.ide.ReopenProjectAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.startup.ProjectActivity

/**
 * Earlier the Collective opened the folder of each task as a project, and the folders stayed in the list of recent
 * projects. Takes them out of the list (the folders themselves stay); a folder that is open now is not touched.
 */
class RecentTaskFolders : ProjectActivity {
    override suspend fun execute(project: Project) {
        ApplicationManager.getApplication().invokeLater {
            val recent = RecentProjectsManager.getInstance()
            val open = ProjectManager.getInstance().openProjects.mapNotNullTo(HashSet()) { it.basePath }
            recent.getRecentProjectsActions(false).filterIsInstance<ReopenProjectAction>().mapNotNull { it.projectPath }
                .filter { ChangeRules.taskFolder(it) && it !in open }
                .forEach(recent::removePath)
        }
    }
}
