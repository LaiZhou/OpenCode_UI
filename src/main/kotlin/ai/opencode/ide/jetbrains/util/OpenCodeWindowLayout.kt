package ai.opencode.ide.jetbrains.util

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ex.ToolWindowManagerEx

/**
 * Maximizes the editor area for OpenCode by minimizing every open tool window
 * (Project/file browser, Terminal, etc.), matching the IDE's "Hide All Tool Windows" action.
 */
object OpenCodeWindowLayout {
    private val logger = Logger.getInstance(OpenCodeWindowLayout::class.java)

    fun maximizeEditor(project: Project) {
        // Run after the caller's open/focus event (and the OpenCode tool-window hide) completes.
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            try {
                val manager = ToolWindowManagerEx.getInstanceEx(project)
                val visibleToolWindows = manager.toolWindows.filter { it.isVisible }
                for (toolWindow in visibleToolWindows) {
                    try {
                        if (manager.isMaximized(toolWindow)) {
                            manager.setMaximized(toolWindow, false)
                        }
                        toolWindow.hide()
                        logger.info("[OpenCode] Minimized tool window '${toolWindow.id}'")
                    } catch (e: Exception) {
                        logger.debug("[OpenCode] Could not minimize tool window ${toolWindow.id}: ${e.message}")
                    }
                }
                manager.activateEditorComponent()
            } catch (e: Exception) {
                logger.warn("[OpenCode] Could not maximize editor layout: ${e.message}")
            }
        }
    }
}
