package dev.kolektyv.phpstorm

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer

/**
 * «Kolektyv: open task…» (Find Action): a list of the tasks of this IDE project ([ProjectScopes]) with speed search;
 * the chosen task opens in its tab.
 */
class OpenTaskAction : AnAction(), DumbAware {
    init {
        templatePresentation.text = I18n.message("action.open_task")
        templatePresentation.description = I18n.message("action.open_task_hint")
    }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null && TaskTabs.available()
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val app = ApplicationManager.getApplication()
        app.executeOnPooledThread {
            val result: Any = try {
                TaskChoices.load(project)
            } catch (ex: CollectiveApiException) {
                ex.message
            } catch (ex: CredentialReadFailed) {
                I18n.message("error.token_read", ex.message)
            } catch (ex: RuntimeException) {
                I18n.message("error.unexpected")
            }
            app.invokeLater({
                @Suppress("UNCHECKED_CAST")
                when (result) {
                    is String -> Messages.showErrorDialog(project, DialogText.plain(result), I18n.message("product.name"))
                    else -> show(project, result as List<TaskSummary>)
                }
            }, project.disposed)
        }
    }

    private fun show(project: Project, tasks: List<TaskSummary>) {
        if (tasks.isEmpty()) {
            Messages.showInfoMessage(project, I18n.message("action.no_tasks"), I18n.message("product.name"))
            return
        }
        JBPopupFactory.getInstance().createPopupChooserBuilder(tasks)
            .setTitle(I18n.message("action.open_task"))
            .setRenderer(textListCellRenderer { it.label })
            .setNamerForFiltering { it.label }
            .setItemChosenCallback { TaskTabs.open(project, it.id, it.title) }
            .createPopup()
            .showCenteredInCurrentWindow(project)
    }
}

/** The tasks offered by [OpenTaskAction]: the active ones and the recent done ones of the project scope. */
object TaskChoices {
    /** Pool thread. */
    fun load(project: Project): List<TaskSummary> {
        val c = CollectiveConnection.read()
        if (c.token.isNullOrBlank()) throw CollectiveApiException(401, "no_token", I18n.message("panel.no_token"))
        val api = CollectiveApi(c.url, c.token)
        val scope = ProjectScopes.getInstance(project).resolve(api, c)
        if (scope == Scope.Unbound) throw CollectiveApiException(404, "unbound", I18n.message("scope.unbound"))
        val active = api.status().activeTasks.filter { scope.admits(it.project) }
        val done = api.listTasksPage(TaskStatuses.DONE, 1, scope.query).entries
        return TaskPicker.entries(active, done, recentDone = 20)
    }
}
