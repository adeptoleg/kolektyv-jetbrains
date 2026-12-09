package dev.kolektyv.phpstorm

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One click from the IDE start: when the plugin is not connected yet (no token for its server) and the Kolektyv
 * desktop app is running, a notification offers «Підключити». Once per IDE session, not for every project.
 */
class AppDetectActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        if (!offered.compareAndSet(false, true)) return
        val settings = CollectiveSettings.getInstance()
        if (settings.followApp) return
        val connected = try {
            !CollectiveToken.get(settings.serverUrl).isNullOrBlank()
        } catch (_: RuntimeException) {
            true
        }
        if (connected) return
        val found = DesktopLink.discover() ?: return
        val group = NotificationGroupManager.getInstance().getNotificationGroup(CollectivePanel.NOTIFICATION_GROUP)
        group.createNotification(
            I18n.message("product.name"),
            I18n.message("app.found", found.url),
            NotificationType.INFORMATION,
        ).addAction(NotificationAction.createSimpleExpiring(I18n.message("app.connect")) {
            ApplicationManager.getApplication().executeOnPooledThread {
                val text = try {
                    DesktopLink.connect(DesktopLink.discover() ?: found)
                    I18n.message("app.connected")
                } catch (e: RuntimeException) {
                    I18n.message("app.connect_failed", e.message)
                }
                group.createNotification(I18n.message("product.name"), text, NotificationType.INFORMATION).notify(project)
            }
        }).notify(project)
    }

    private companion object {
        val offered = AtomicBoolean(false)
    }
}
