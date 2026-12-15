package dev.kolektyv.phpstorm

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel

/** A role of a scheme: [occupant] — set by the scheme (null — not set), [default] — who works then. */
data class SchemeRole(val role: String, val occupant: String?, val default: String)

/** A work scheme (`GET /api/v1/schemes`): roles and limits for a kind of tasks. */
data class WorkScheme(
    val id: Long,
    val name: String,
    val description: String,
    val taskTypes: List<String>,
    val editable: Boolean,
    val roles: List<SchemeRole>,
)

data class WorkSchemes(val schemes: List<WorkScheme>, val suggestions: List<String>)

object SchemesJson {
    fun parse(json: String): WorkSchemes {
        val root = JsonParser.parseString(json).asJsonObject
        return WorkSchemes(
            root.arr("data").filter { it.isJsonObject }.map { scheme(it.asJsonObject) }.filter { it.id > 0 && it.name.isNotBlank() },
            root.arr("suggestions").filter { it.isJsonPrimitive }.map { it.asString }.filter { it.isNotBlank() },
        )
    }

    private fun scheme(o: JsonObject) = WorkScheme(
        o.longOrNull("id") ?: 0L, o.str("name"), o.str("description"),
        o.arr("task_types").filter { it.isJsonPrimitive }.map { it.asString },
        o.get("editable")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false,
        o.arr("roles").filter { it.isJsonObject }.map { it.asJsonObject }
            .map { SchemeRole(it.str("role"), it.strOrNull("occupant")?.takeIf { v -> v.isNotBlank() }, it.str("default")) }
            .filter { it.role.isNotEmpty() },
    )
}

/** What the user asked for in [NewTaskDialog]. */
data class NewTask(
    val title: String,
    val goal: String,
    val type: String,
    /** Name of the chosen scheme; null — the server picks the scheme of the task type. */
    val scheme: String?,
    val budgetUsd: Double?,
    val planNow: Boolean,
)

/** Pure rules of the new task and of the models of a scheme. */
object NewTaskRules {
    val TYPES = listOf("code", "docs", "research", "review")

    /** Server limit of the title (`TaskController::store`). */
    const val TITLE_MAX = 200

    /** The budget field: blank — null (the default of the scheme); anything but a positive number is an error. */
    fun budget(text: String): Result<Double?> {
        val t = text.trim().removePrefix("$").trim().replace(',', '.')
        if (t.isEmpty()) return Result.success(null)
        val v = t.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 && it <= 1000 }
        return if (v == null) Result.failure(IllegalArgumentException(text)) else Result.success(v)
    }

    fun valid(title: String, goal: String, budget: String): Boolean =
        title.isNotBlank() && title.trim().length <= TITLE_MAX && goal.isNotBlank() && budget(budget).isSuccess

    fun body(project: String, t: NewTask): Map<String, Any> = buildMap {
        put("project", project)
        put("title", t.title.trim())
        put("goal", t.goal.trim())
        put("type", t.type)
        t.scheme?.let { put("scheme", it) }
        t.budgetUsd?.let { put("limits", mapOf("budget_usd" to it)) }
    }

    /**
     * The schemes to choose from: the server lists the user's own ones first and takes a scheme by its name, so an
     * instance scheme with the name of an own one can not be chosen.
     */
    fun choices(schemes: List<WorkScheme>): List<WorkScheme> = schemes.distinctBy { it.name }

    /** The scheme the server takes for [type] when none is chosen (the first one of the list, own schemes first). */
    fun automatic(schemes: List<WorkScheme>, type: String): WorkScheme? = schemes.firstOrNull { type in it.taskTypes }

    /** Changed roles only: a cleared field gives the role back to the default («» — null on the server). */
    fun roleChanges(before: List<SchemeRole>, edited: Map<String, String>): Map<String, String> = buildMap {
        for (r in before) {
            val now = edited[r.role]?.trim() ?: continue
            if (now != (r.occupant ?: "")) put(r.role, now)
        }
    }
}

/** «New task»: title, goal, type, scheme (with the models of its roles) and budget. */
class NewTaskDialog(
    private val project: Project,
    private val conn: Connection,
    private var all: WorkSchemes,
    type: String,
    title: String,
    goal: String,
) : DialogWrapper(project, true) {
    /** A row of the scheme box; null [scheme] — by the task type. */
    private class Choice(val scheme: WorkScheme?)

    private val titleField = JBTextField(title)
    private val goalArea = JBTextArea(goal, 10, 60).apply { lineWrap = true; wrapStyleWord = true }
    private val typeBox = ComboBox(NewTaskRules.TYPES.toTypedArray()).apply { selectedItem = type }
    private val schemeBox = ComboBox<Choice>()
    private val models = JButton(I18n.message("schemes.button"))
    private val about = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    private val budget = JBTextField().apply { emptyText.text = I18n.message("roles.source_config") }
    private val planNow = JBCheckBox(I18n.message("task.plan_now"), true)

    init {
        setTitle(I18n.message("task.new"))
        schemeBox.renderer = textListCellRenderer { it?.scheme?.name ?: I18n.message("task.scheme_auto") }
        fill(null)
        schemeBox.addActionListener { renderScheme() }
        typeBox.addActionListener { renderScheme() }
        models.addActionListener { shown()?.let { SchemeModelsDialog.edit(project, conn, it, all.suggestions, ::reload) } }
        init()
        renderScheme()
    }

    private fun type() = typeBox.selectedItem as String
    private fun chosen(): WorkScheme? = (schemeBox.selectedItem as? Choice)?.scheme
    private fun shown(): WorkScheme? = chosen() ?: NewTaskRules.automatic(all.schemes, type())

    private fun fill(keep: String?) {
        schemeBox.removeAllItems()
        val schemes = NewTaskRules.choices(all.schemes)
        (listOf(Choice(null)) + schemes.map(::Choice)).forEach { schemeBox.addItem(it) }
        schemeBox.selectedIndex = schemes.indexOfFirst { it.name == keep } + 1
    }

    private fun renderScheme() {
        val s = shown()
        // plain text only: a description from the server is never read as HTML
        about.putClientProperty("html.disable", true)
        about.text = s?.let { listOf(it.name, it.description).filter { t -> t.isNotBlank() }.joinToString(" — ") }.orEmpty()
        models.isEnabled = s?.editable == true
    }

    private fun reload(next: WorkSchemes) {
        val keep = chosen()?.name
        all = next
        fill(keep)
        renderScheme()
    }

    override fun createCenterPanel(): JComponent {
        val scheme = JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
            add(schemeBox, BorderLayout.CENTER)
            add(models, BorderLayout.EAST)
        }
        return FormBuilder.createFormBuilder()
            .addLabeledComponent(I18n.message("task.title"), titleField)
            .addLabeledComponentFillVertically(I18n.message("task.goal"), JBScrollPane(goalArea))
            .addLabeledComponent(I18n.message("task.type"), typeBox)
            .addLabeledComponent(I18n.message("task.scheme"), scheme)
            .addComponentToRightColumn(about)
            .addLabeledComponent(I18n.message("task.budget"), budget)
            .addComponent(planNow)
            .panel.apply { preferredSize = JBUI.size(620, 420) }
    }

    override fun getPreferredFocusedComponent(): JComponent = titleField

    override fun doValidate(): ValidationInfo? =
        if (NewTaskRules.valid(titleField.text, goalArea.text, budget.text)) null
        else ValidationInfo(I18n.message("task.required"), if (titleField.text.isBlank()) titleField else if (goalArea.text.isBlank()) goalArea else budget)

    fun result() = NewTask(titleField.text, goalArea.text, type(), chosen()?.name, NewTaskRules.budget(budget.text).getOrNull(), planNow.isSelected)
}

/** The models of the roles of a scheme: a blank field — the default of the server. */
class SchemeModelsDialog(project: Project, private val scheme: WorkScheme, private val suggestions: List<String>) : DialogWrapper(project, true) {
    private val boxes = linkedMapOf<String, ComboBox<String>>()

    init {
        setTitle(I18n.message("schemes.button") + " " + scheme.name)
        init()
    }

    override fun createCenterPanel(): JComponent {
        val grid = JPanel(GridBagLayout())
        val c = GridBagConstraints().apply { insets = JBUI.insets(2, 4); anchor = GridBagConstraints.WEST }
        scheme.roles.forEachIndexed { i, r ->
            c.gridy = i
            c.gridx = 0; c.weightx = 0.0; c.fill = GridBagConstraints.NONE
            grid.add(JBLabel(r.role), c)
            val box = ComboBox(RoleRules.choices(r.role, r.occupant ?: "", listOf("") + suggestions).toTypedArray()).apply {
                isEditable = true
                selectedItem = r.occupant ?: ""
            }
            boxes[r.role] = box
            c.gridx = 1; c.weightx = 1.0; c.fill = GridBagConstraints.HORIZONTAL
            grid.add(box, c)
            c.gridx = 2; c.weightx = 0.0; c.fill = GridBagConstraints.NONE
            grid.add(JBLabel(I18n.message("roles.source_config") + ": " + r.default).apply { foreground = UIUtil.getContextHelpForeground() }, c)
        }
        return JPanel(BorderLayout(0, JBUI.scale(6))).apply {
            add(JBScrollPane(grid).apply { preferredSize = JBUI.size(720, 420); border = JBUI.Borders.empty() }, BorderLayout.CENTER)
            add(JBLabel(I18n.message("roles.hint")).apply { foreground = UIUtil.getContextHelpForeground() }, BorderLayout.SOUTH)
        }
    }

    fun changes(): Map<String, String> =
        NewTaskRules.roleChanges(scheme.roles, boxes.mapValues { (_, b) -> (b.editor.item ?: b.selectedItem)?.toString().orEmpty() })

    companion object {
        /** EDT: edits [scheme], sends the changed roles within the connection [c], then gives the new list to [onSaved]. */
        fun edit(project: Project, c: Connection, scheme: WorkScheme, suggestions: List<String>, onSaved: (WorkSchemes) -> Unit) {
            val dialog = SchemeModelsDialog(project, scheme, suggestions)
            if (!dialog.showAndGet()) return
            val todo = dialog.changes()
            if (todo.isEmpty()) return
            val app = ApplicationManager.getApplication()
            // the new-task dialog is modal: the result must reach it while it is open
            val modality = ModalityState.current()
            app.executeOnPooledThread {
                val next = try {
                    if (CollectiveConnection.read().gen != c.gen) throw IllegalStateException(I18n.message("knowledge.other_server"))
                    val api = CollectiveApi(c.url, c.token)
                    api.assignSchemeRoles(scheme.id, todo)
                    Result.success(api.schemes())
                } catch (e: CollectiveApiException) {
                    Result.failure(IllegalStateException(e.message))
                } catch (e: CredentialReadFailed) {
                    Result.failure(IllegalStateException(I18n.message("error.token_read", e.message)))
                } catch (e: IllegalStateException) {
                    Result.failure(e)
                } catch (e: RuntimeException) {
                    Result.failure(IllegalStateException(I18n.message("error.unexpected_with", e.javaClass.simpleName)))
                }
                app.invokeLater({
                    next.onSuccess(onSaved).onFailure { Messages.showErrorDialog(project, it.message, I18n.message("product.name")) }
                }, modality, project.disposed)
            }
        }
    }
}
