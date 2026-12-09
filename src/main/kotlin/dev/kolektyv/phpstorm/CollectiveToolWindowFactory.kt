package dev.kolektyv.phpstorm

import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.content.ContentFactory

/**
 * Tool window «Колектив»: one [CollectivePanel]. [CollectivePoller] decides who polls: the panel while the tool
 * window is visible, the background poll while it is closed or hidden ([CollectiveWindowListener] reports the
 * visibility changes).
 */
class CollectiveToolWindowFactory : ToolWindowFactory {
    companion object {
        const val ID = "Kolektyv"
    }

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        toolWindow.stripeTitle = I18n.message("product.name")
        val panel = CollectivePanel(project)
        val content = ContentFactory.getInstance().createContent(panel, "", false)
        // The content is disposed with the tool window, so the panel stops polling when the project closes.
        content.setDisposer(panel)
        toolWindow.contentManager.addContent(content)

        val poller = CollectivePoller.getInstance(project)
        poller.attach(panel)
        poller.setWindowVisible(toolWindow.isVisible)
    }
}
