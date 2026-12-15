package dev.kolektyv.phpstorm

import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory

/**
 * Tool window «Колектив»: tabs of tasks ([CollectivePanel]), lessons and documents ([SideTabs]). [CollectivePoller] decides who polls: the panel while the tool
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
        SideTabs.install(project, toolWindow, panel)

        val poller = CollectivePoller.getInstance(project)
        poller.attach(panel)
        poller.setWindowVisible(toolWindow.isVisible)
    }
}
