package ai.opencode.ide.jetbrains.terminal

import com.intellij.codeHighlighting.BackgroundEditorHighlighter
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorLocation
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import org.jetbrains.plugins.terminal.ShellTerminalWidget
import java.beans.PropertyChangeListener
import java.beans.PropertyChangeSupport
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JLabel
import javax.swing.SwingConstants
import javax.swing.JComponent

/**
 * FileEditor implementation that wraps a terminal widget for display in the editor area.
 */
class OpenCodeTerminalFileEditor(
    private val project: Project,
    private val virtualFile: OpenCodeTerminalVirtualFile,
    val terminalWidget: ShellTerminalWidget?,
    private val embeddedComponent: JComponent? = null,
    private val embeddedFocus: JComponent? = null,
) : UserDataHolderBase(), FileEditor {

    private val logger = Logger.getInstance(OpenCodeTerminalFileEditor::class.java)
    private val propertyChangeSupport = PropertyChangeSupport(this)
    private val isDisposed = AtomicBoolean(false)
    
    // Placeholder component for when widget is null (e.g. IDE restore)
    private val placeholderComponent by lazy {
        JLabel("OpenCode Terminal disconnected. Please close and reopen.", SwingConstants.CENTER)
    }

    init {
        logger.debug("Created OpenCode terminal editor for: ${virtualFile.name} (widget=${if(terminalWidget!=null) "present" else "null"})")
        embeddedComponent?.let { installScrollbarHiding(it) }
    }

    /**
     * KetraTerm mounts a 14px JBScrollBar on the east edge of its pane; the previous tool-window
     * bridge detached it for a full-bleed terminal. Re-apply the same treatment here (the pane is
     * built asynchronously, so watch container additions and sweep descendants).
     */
    private fun installScrollbarHiding(root: java.awt.Component) {
        sweepScrollbars(root)
        if (root is java.awt.Container) {
            root.addContainerListener(
                object : java.awt.event.ContainerAdapter() {
                    override fun componentAdded(e: java.awt.event.ContainerEvent) {
                        installScrollbarHiding(e.child)
                    }
                },
            )
            for (child in root.components) {
                installScrollbarHiding(child)
            }
        }
    }

    private fun sweepScrollbars(component: java.awt.Component) {
        if (component.javaClass.name.endsWith("JBScrollBar") || component.javaClass.name.endsWith(".JScrollBar")) {
            try {
                component.isVisible = false
                component.parent?.remove(component)
                component.parent?.revalidate()
                component.parent?.repaint()
            } catch (_: Throwable) {
                // Best effort.
            }
            return
        }
    }

    private val embeddedWrapper: JComponent? by lazy {
        embeddedComponent?.let { content ->
            javax.swing.JPanel(java.awt.BorderLayout()).apply {
                isOpaque = true
                background = content.background ?: java.awt.Color(0x10, 0x10, 0x10)
                add(content, java.awt.BorderLayout.CENTER)
            }
        }
    }

    override fun getComponent(): JComponent = embeddedWrapper ?: terminalWidget?.component ?: placeholderComponent

    override fun getPreferredFocusedComponent(): JComponent? {
        embeddedComponent?.let { root ->
            findTerminalComponent(root)?.let { return it }
            return embeddedFocus ?: root
        }
        return terminalWidget?.preferredFocusableComponent
    }

    private fun findTerminalComponent(
        root: java.awt.Component,
        depth: Int = 12,
    ): JComponent? {
        if (depth < 0) return null
        if (root is JComponent && root.isFocusable && root.javaClass.name.endsWith(".SwingTerminal")) return root
        if (root is java.awt.Container) {
            for (child in root.components) {
                findTerminalComponent(child, depth - 1)?.let { return it }
            }
        }
        return null
    }

    override fun getName(): String = "OpenCode Terminal"

    override fun setState(state: FileEditorState) {}

    override fun isModified(): Boolean = false

    override fun isValid(): Boolean = !isDisposed.get() && !project.isDisposed

    override fun addPropertyChangeListener(listener: PropertyChangeListener) {
        propertyChangeSupport.addPropertyChangeListener(listener)
    }

    override fun removePropertyChangeListener(listener: PropertyChangeListener) {
        propertyChangeSupport.removePropertyChangeListener(listener)
    }

    override fun getBackgroundHighlighter(): BackgroundEditorHighlighter? = null

    override fun getCurrentLocation(): FileEditorLocation? = null

    override fun dispose() {
        if (isDisposed.compareAndSet(false, true)) {
            logger.debug("Disposing OpenCode terminal editor for: ${virtualFile.name}")
            try {
                // Do NOT dispose the terminal widget here.
                // When moving a tab (splitting or detaching), the editor is disposed and recreated.
                // Disposing the widget here would kill the terminal session during a move.
                // The widget lifecycle is managed by OpenCodeTerminalEditorListener and OpenCodeTerminalFileEditorProvider.
                
                for (listener in propertyChangeSupport.propertyChangeListeners) {
                    propertyChangeSupport.removePropertyChangeListener(listener)
                }
            } catch (e: Exception) {
                logger.warn("Error disposing terminal editor resources", e)
            }
        }
    }

    override fun getFile(): VirtualFile = virtualFile
}
