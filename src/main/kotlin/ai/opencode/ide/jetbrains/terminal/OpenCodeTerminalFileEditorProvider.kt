package ai.opencode.ide.jetbrains.terminal

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.components.service
import ai.opencode.ide.jetbrains.OpenCodeService
import com.intellij.openapi.vfs.VirtualFile
import org.jetbrains.plugins.terminal.ShellTerminalWidget
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.util.concurrency.AppExecutorUtil
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.swing.JComponent

/**
 * Provider for OpenCode terminal file editors.
 * 
 * Manages the lifecycle of terminal widgets.
 * Implements "Delayed Disposal" to distinguish between closing a tab (kill) 
 * and moving a tab (keep alive).
 */
class OpenCodeTerminalFileEditorProvider : FileEditorProvider, DumbAware {

    companion object {
        private val logger = Logger.getInstance(OpenCodeTerminalFileEditorProvider::class.java)
        
        // Use ConcurrentHashMap to manage lifecycle manually (Strong References)
        private val terminalWidgets = ConcurrentHashMap<OpenCodeTerminalVirtualFile, ShellTerminalWidget>()

        // Owning project per widget. This registry is JVM-wide, so teardown of one project must
        // never reach a terminal that belongs to another project.
        private val widgetProjects = ConcurrentHashMap<OpenCodeTerminalVirtualFile, Project>()
        
        // Track pending disposal tasks
        private val disposalTasks = ConcurrentHashMap<OpenCodeTerminalVirtualFile, ScheduledFuture<*>>()

        // Embedded terminal components (e.g. a KetraTerm pane hosted inside the editor area).
        private val embeddedComponents = ConcurrentHashMap<OpenCodeTerminalVirtualFile, JComponent>()
        private val embeddedFocusComponents = ConcurrentHashMap<OpenCodeTerminalVirtualFile, JComponent>()
        private val embeddedProjects = ConcurrentHashMap<OpenCodeTerminalVirtualFile, Project>()

        fun registerEmbeddedComponent(
            file: OpenCodeTerminalVirtualFile,
            component: JComponent,
            preferredFocus: JComponent?,
            project: Project,
        ) {
            cancelDisposal(file)
            embeddedComponents[file] = component
            if (preferredFocus != null) embeddedFocusComponents[file] = preferredFocus else embeddedFocusComponents.remove(file)
            embeddedProjects[file] = project
        }

        fun unregisterEmbeddedComponent(file: OpenCodeTerminalVirtualFile) {
            embeddedComponents.remove(file)
            embeddedFocusComponents.remove(file)
            embeddedProjects.remove(file)
            cancelDisposal(file)
        }
        
        fun registerWidget(file: OpenCodeTerminalVirtualFile, widget: ShellTerminalWidget, project: Project) {
            logger.debug("Registering terminal widget for file: ${file.name}")
            cancelDisposal(file) // Cancel any pending disposal if re-registering
            terminalWidgets[file] = widget
            widgetProjects[file] = project
        }
        
        fun unregisterWidget(file: OpenCodeTerminalVirtualFile) {
            logger.debug("Unregistering terminal widget for file: ${file.name}")
            terminalWidgets.remove(file)
            widgetProjects.remove(file)
            cancelDisposal(file)
        }

        fun hasWidget(file: OpenCodeTerminalVirtualFile): Boolean {
            return terminalWidgets.containsKey(file)
        }

        /**
         * Schedule widget for disposal with a safety delay (5 seconds).
         * This handles the "Tab Move" scenario where a tab is closed and immediately re-opened.
         */
        fun scheduleDisposal(file: OpenCodeTerminalVirtualFile, project: Project) {
            // Cancel any existing task first
            cancelDisposal(file)
            
            // Only schedule if we actually have a widget or embedded component to dispose
            if (!terminalWidgets.containsKey(file) && !embeddedComponents.containsKey(file)) return

            logger.debug("Scheduling disposal check for ${file.name} in 60000ms")
            
            val task = AppExecutorUtil.getAppScheduledExecutorService().schedule({
                // Must run on EDT to check FileEditorManager status safely
                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed) return@invokeLater
                    
                    // CRITICAL CHECK: Is the file currently open?
                    // This handles cases where:
                    // 1. The file was moved to a new window (so it's open there)
                    // 2. The file is split (so it's open in another pane)
                    // 3. The file was re-opened very quickly
                    val isStillOpen = FileEditorManager.getInstance(project).isFileOpen(file)
                    
                    if (isStillOpen) {
                        logger.debug("Aborting disposal for ${file.name}: File is still open (move/split detected)")
                    } else {
                        logger.info("Disposing ${file.name}: File is truly closed")
                        disposeWidget(file, project)
                    }
                }
            }, 60000, TimeUnit.MILLISECONDS)
            
            disposalTasks[file] = task
        }

        /**
         * Cancel pending disposal.
         * Called when the file is re-opened (e.g. during tab move).
         */
        fun cancelDisposal(file: OpenCodeTerminalVirtualFile) {
            val task = disposalTasks.remove(file)
            if (task != null) {
                if (!task.isDone) {
                    task.cancel(false)
                    logger.debug("Cancelled disposal task for ${file.name}")
                }
            }
        }

        fun disposeWidget(file: OpenCodeTerminalVirtualFile, project: Project?) {
            // Remove from tasks map to keep it clean
            disposalTasks.remove(file)

            val widget = terminalWidgets.remove(file)
            widgetProjects.remove(file)
            val hadEmbedded = embeddedComponents.remove(file) != null
            embeddedFocusComponents.remove(file)
            embeddedProjects.remove(file)
            if (widget != null) {
                logger.debug("Disposing terminal widget for file: ${file.name}")
                try {
                    widget.dispose()
                } catch (e: Exception) {
                    logger.warn("Error disposing terminal widget", e)
                }
            }

            // Notify service to clean up connection state if this was a timed disposal
            if ((widget != null || hadEmbedded) && project != null && !project.isDisposed) {
                project.service<OpenCodeService>().onTerminalDisposed()
            }
        }
        
        /**
         * Drop the registry entries owned by [project] without touching widgets or processes.
         * Closing a project must not dispose terminals: the IDE closes its own terminals, and
         * disposing here reached terminals of other projects and killed their OpenCode process.
         */
        fun forgetProject(project: Project): Int {
            val files = widgetProjects.entries.filter { it.value === project }.map { it.key } +
                embeddedProjects.entries.filter { it.value === project }.map { it.key }
            files.forEach { file ->
                disposalTasks.remove(file)?.cancel(false)
                terminalWidgets.remove(file)
                widgetProjects.remove(file)
                embeddedComponents.remove(file)
                embeddedFocusComponents.remove(file)
                embeddedProjects.remove(file)
            }
            if (files.isNotEmpty()) logger.debug("Released ${files.size} terminal registration(s) for a closing project")
            return files.size
        }
    }

    override fun accept(project: Project, file: VirtualFile): Boolean {
        return file is OpenCodeTerminalVirtualFile
    }

    override fun createEditor(project: Project, file: VirtualFile): FileEditor {
        require(file is OpenCodeTerminalVirtualFile) { "File must be OpenCodeTerminalVirtualFile" }
        
        // Critical: Cancel any pending disposal since we are creating an editor for it!
        // This handles the "Fast Move" scenario where createEditor is called before the task runs.
        cancelDisposal(file)
        
        val embedded = embeddedComponents[file]
        if (embedded != null) {
            logger.debug("Creating embedded terminal editor for: ${file.name}")
            return OpenCodeTerminalFileEditor(project, file, null, embedded, embeddedFocusComponents[file])
        }

        val widget = terminalWidgets[file]

        if (widget == null) {
            // This happens when IDE restores a session but our plugin hasn't re-initialized the terminal yet.
            // Or if the user closed the tab, waited >2s, and then re-opened it (new session needed).
            logger.warn("Terminal widget not found for file: ${file.name} (creating placeholder or waiting for service)")
        } else {
            logger.debug("Creating terminal editor for existing widget: ${file.name}")
        }
        
        return OpenCodeTerminalFileEditor(project, file, widget)
    }

    override fun getEditorTypeId(): String = "opencode-terminal-editor"

    override fun getPolicy(): FileEditorPolicy = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}
