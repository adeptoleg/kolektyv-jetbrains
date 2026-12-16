package dev.kolektyv.phpstorm

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import javax.swing.JComponent

/**
 * «Змінити…» of the tool window: which tasks this IDE project shows. Choices: a Collective project, every project,
 * the folder match, or adding the folder of the IDE project as a new Collective project (after a confirmation that
 * names the folder). A change starts a new connection generation, so every list and balloon state is read again.
 */
object ScopeChooser {
    private sealed class Item(val label: String) {
        class Pick(val p: KolektyvProject) : Item(p.name + " (" + p.slug + ")")
        class All : Item(I18n.message("scope.choose_all"))
        class Auto : Item(I18n.message("scope.choose_auto"))
        class Add : Item(I18n.message("scope.add"))
    }

    fun show(project: Project, anchor: JComponent) {
        val app = ApplicationManager.getApplication()
        app.executeOnPooledThread {
            val result: Any = try {
                val c = CollectiveConnection.read()
                if (c.token.isNullOrBlank()) throw CollectiveApiException(401, "no_token", I18n.message("panel.no_token"))
                c to CollectiveApi(c.url, c.token).projects()
            } catch (e: CollectiveApiException) {
                e.message
            } catch (e: CredentialReadFailed) {
                I18n.message("error.token_read", e.message)
            } catch (e: RuntimeException) {
                I18n.message("error.unexpected")
            }
            app.invokeLater({
                @Suppress("UNCHECKED_CAST")
                if (result is String) {
                    Messages.showErrorDialog(project, DialogText.plain(result), I18n.message("product.name"))
                } else {
                    val (c, projects) = result as Pair<Connection, List<KolektyvProject>>
                    popup(project, anchor, c, projects)
                }
            }, project.disposed)
        }
    }

    private fun popup(project: Project, anchor: JComponent, c: Connection, projects: List<KolektyvProject>) {
        val items = projects.map { Item.Pick(it) } + listOf(Item.All(), Item.Auto()) +
            (if (project.basePath != null && ProjectMatch.match(project.basePath!!, projects) == null) listOf(Item.Add()) else emptyList())
        JBPopupFactory.getInstance().createPopupChooserBuilder(items)
            .setTitle(I18n.message("scope.title"))
            .setRenderer(textListCellRenderer { it.label })
            .setNamerForFiltering { it.label }
            .setItemChosenCallback { item ->
                when (item) {
                    is Item.Pick -> apply(project, item.p.slug, c)
                    is Item.All -> apply(project, ScopeRules.ALL, c)
                    is Item.Auto -> apply(project, "", c)
                    is Item.Add -> add(project, c)
                }
            }
            .createPopup()
            .show(RelativePoint.getSouthWestOf(anchor))
    }

    private fun apply(project: Project, value: String, c: Connection) {
        ProjectScopes.getInstance(project).choose(value, c.url)
        CollectiveConnection.generations.bump()
    }

    /** «Додати цю теку як проєкт» of the tool window (EDT): reads the connection, then [add]. */
    fun addFolder(project: Project) {
        val app = ApplicationManager.getApplication()
        app.executeOnPooledThread {
            val c = try {
                CollectiveConnection.read()
            } catch (_: RuntimeException) {
                return@executeOnPooledThread
            }
            if (c.token.isNullOrBlank()) return@executeOnPooledThread
            app.invokeLater({ add(project, c) }, project.disposed)
        }
    }

    /** Adds the folder of the IDE project as a Collective project, after the user confirmed the name and the folder. */
    private fun add(project: Project, c: Connection) {
        val base = project.basePath ?: return
        val name = Messages.showInputDialog(
            project, I18n.message("scope.add_confirm", base), I18n.message("scope.add"), null, project.name, null,
        )?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val app = ApplicationManager.getApplication()
        app.executeOnPooledThread {
            // a project of the same name on another folder (a clone the Collective works in): ask before a second one
            val same = try {
                val now = CollectiveConnection.read()
                if (now.gen != c.gen) return@executeOnPooledThread
                ScopeRules.sameName(CollectiveApi(now.url, now.token).projects(), name)
            } catch (_: RuntimeException) {
                null
            }
            if (same != null) {
                app.invokeLater({ askExisting(project, c, name, base, same) }, project.disposed)
                return@executeOnPooledThread
            }
            create(project, c, name, base)
        }
    }

    /** EDT: «bind this folder to the existing project» or «create a separate one» for [same] of the same name. */
    private fun askExisting(project: Project, c: Connection, name: String, base: String, same: KolektyvProject) {
        val answer = Messages.showYesNoCancelDialog(
            project, DialogText.plain(I18n.message("scope.exists", same.name, same.repoPath)), I18n.message("scope.add"),
            I18n.message("scope.bind"), I18n.message("scope.create_separate"), Messages.getCancelButton(), null,
        )
        when (answer) {
            Messages.YES -> apply(project, same.slug, c)
            Messages.NO -> ApplicationManager.getApplication().executeOnPooledThread { create(project, c, name, base) }
        }
    }

    /** Pool: `POST /api/v1/projects`, then the folder match picks the new project up. */
    private fun create(project: Project, c: Connection, name: String, base: String) {
        val app = ApplicationManager.getApplication()
        run {
            val failure = try {
                val now = CollectiveConnection.read()
                if (now.gen != c.gen) return
                CollectiveApi(now.url, now.token).createProject(name, base)
                null
            } catch (e: CollectiveApiException) {
                e.message
            } catch (e: RuntimeException) {
                I18n.message("error.unexpected")
            }
            app.invokeLater({
                if (failure != null) {
                    Messages.showErrorDialog(project, DialogText.plain(failure), I18n.message("product.name"))
                } else {
                    apply(project, "", c)
                }
            }, project.disposed)
        }
    }
}
