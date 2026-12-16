package dev.kolektyv.phpstorm

import com.google.gson.JsonParser
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel

/** Who occupies a role of a task and where that comes from: task | project | scheme | global | config | escalation. */
data class RoleSeat(val role: String, val occupant: String, val source: String)

/** `GET /api/v1/tasks/{id}/roles`: the roles of a task, its scheme and the occupants offered to pick from. */
data class TaskRoles(val scheme: String?, val roles: List<RoleSeat>, val suggestions: List<String>)

object RolesJson {
    fun parse(json: String): TaskRoles {
        val d = JsonParser.parseString(json).asJsonObject.objOrNull("data") ?: com.google.gson.JsonObject()
        val roles = d.arr("roles").filter { it.isJsonObject }.map { it.asJsonObject }
            .map { RoleSeat(it.str("role"), it.str("occupant"), it.str("source")) }.filter { it.role.isNotEmpty() }
        val suggestions = d.arr("suggestions").filter { it.isJsonPrimitive }.map { it.asString }.filter { it.isNotBlank() }
        return TaskRoles(d.objOrNull("scheme")?.strOrNull("name"), roles, suggestions)
    }
}

/** Pure rules of the roles dialog. */
object RoleRules {
    /** The rows the user changed: [edited] role → occupant; blank or the same occupant is no change. */
    fun changes(before: List<RoleSeat>, edited: Map<String, String>): List<Pair<String, String>> =
        before.mapNotNull { seat ->
            val now = edited[seat.role]?.trim().orEmpty()
            if (now.isEmpty() || now == seat.occupant) null else seat.role to now
        }

    /** The words of the source of a role for the dialog. */
    fun sourceKey(source: String): String = when (source) {
        "task", "project", "scheme", "global", "escalation" -> "roles.source_$source"
        else -> "roles.source_config"
    }

    /** Occupants offered for [role]: the server list and the current one; `model:` only for the worker. */
    fun choices(role: String, current: String, suggestions: List<String>): List<String> {
        val worker = role == "worker" || role.startsWith("worker@")
        return (listOf(current) + suggestions).distinct().filter { worker || !it.trim().startsWith("model:") }
    }
}

/** «Ролі й моделі» of a task: who occupies each role, from where, and a new occupant (each change — an event). */
class RolesDialog(
    project: Project,
    private val title: String,
    private val roles: TaskRoles,
) : DialogWrapper(project, true) {
    private val boxes = linkedMapOf<String, ComboBox<String>>()
    private val wholeProject = JBCheckBox(I18n.message("roles.whole_project"))

    init {
        setTitle(I18n.message("roles.title", title))
        init()
    }

    override fun createCenterPanel(): JComponent {
        val grid = JPanel(GridBagLayout())
        val c = GridBagConstraints().apply { insets = JBUI.insets(2, 4); anchor = GridBagConstraints.WEST }
        roles.roles.forEachIndexed { i, seat ->
            c.gridy = i
            c.gridx = 0; c.weightx = 0.0; c.fill = GridBagConstraints.NONE
            grid.add(JBLabel(seat.role), c)
            val box = ComboBox(RoleRules.choices(seat.role, seat.occupant, roles.suggestions).toTypedArray()).apply {
                isEditable = true
                selectedItem = seat.occupant
            }
            boxes[seat.role] = box
            c.gridx = 1; c.weightx = 1.0; c.fill = GridBagConstraints.HORIZONTAL
            grid.add(box, c)
            c.gridx = 2; c.weightx = 0.0; c.fill = GridBagConstraints.NONE
            grid.add(JBLabel(I18n.message(RoleRules.sourceKey(seat.source))).apply { foreground = UIUtil.getContextHelpForeground() }, c)
        }
        return JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(JBLabel(roles.scheme?.let { I18n.message("roles.scheme", it) } ?: I18n.message("roles.no_scheme")))
            add(JBScrollPane(grid).apply { preferredSize = JBUI.size(560, 420); border = JBUI.Borders.empty() })
            add(wholeProject)
            add(JBLabel(I18n.message("roles.hint")).apply { foreground = UIUtil.getContextHelpForeground() })
        }
    }

    fun changes(): List<Pair<String, String>> =
        RoleRules.changes(roles.roles, boxes.mapValues { (_, b) -> (b.editor.item ?: b.selectedItem)?.toString().orEmpty() })

    fun forWholeProject(): Boolean = wholeProject.isSelected

    companion object {
        /**
         * EDT: reads the roles of [taskId] off the EDT, shows the dialog, sends each changed role in turn (the
         * server checks the rules: a refusal stops and is shown) — all within the connection of the click.
         */
        fun show(project: Project, taskId: String, title: String) {
            val app = ApplicationManager.getApplication()
            app.executeOnPooledThread {
                val loaded = try {
                    val c = CollectiveConnection.read()
                    Result.success(c to CollectiveApi(c.url, c.token).roles(taskId))
                } catch (e: CollectiveApiException) {
                    Result.failure(IllegalStateException(if (e.status == 404) I18n.message("roles.old_server") else e.message))
                } catch (e: CredentialReadFailed) {
                    Result.failure(IllegalStateException(I18n.message("error.token_read", e.message)))
                } catch (e: RuntimeException) {
                    Result.failure(IllegalStateException(I18n.message("error.unexpected_with", e.javaClass.simpleName)))
                }
                app.invokeLater({
                    val (c, roles) = loaded.getOrElse {
                        Messages.showErrorDialog(project, DialogText.plain(it.message ?: I18n.message("error.unexpected")), I18n.message("product.name"))
                        return@invokeLater
                    }
                    val dialog = RolesDialog(project, title, roles)
                    if (!dialog.showAndGet()) return@invokeLater
                    val todo = dialog.changes()
                    if (todo.isEmpty()) return@invokeLater
                    val whole = dialog.forWholeProject()
                    app.executeOnPooledThread { assign(project, c, taskId, todo, whole) }
                }, project.disposed)
            }
        }

        private fun assign(project: Project, c: Connection, taskId: String, todo: List<Pair<String, String>>, whole: Boolean) {
            val done = mutableListOf<String>()
            val failure = try {
                for ((role, occupant) in todo) {
                    // a settings change meanwhile: the rest would go to another server
                    if (CollectiveConnection.read().gen != c.gen) break
                    CollectiveApi(c.url, c.token).assignRole(taskId, role, occupant, whole)
                    done += "$role → $occupant"
                }
                null
            } catch (e: CollectiveApiException) {
                e.message
            } catch (e: CredentialReadFailed) {
                I18n.message("error.token_read", e.message)
            } catch (e: RuntimeException) {
                I18n.message("error.unexpected_with", e.javaClass.simpleName)
            }
            ApplicationManager.getApplication().invokeLater({
                val saved = if (done.isEmpty()) null else I18n.message("roles.saved", done.joinToString(", "))
                if (failure != null) {
                    Messages.showErrorDialog(project, DialogText.plain(listOfNotNull(saved, failure).joinToString("\n\n")), I18n.message("product.name"))
                } else if (saved != null) {
                    Messages.showInfoMessage(project, saved, I18n.message("product.name"))
                }
            }, project.disposed)
        }
    }
}
