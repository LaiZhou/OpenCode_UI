package ai.opencode.ide.jetbrains.ketraterm;

import ai.opencode.ide.jetbrains.OpenCodeService;
import ai.opencode.ide.jetbrains.terminal.OpenCodeTerminalFileEditorProvider;
import ai.opencode.ide.jetbrains.terminal.OpenCodeTerminalVirtualFile;
import com.intellij.ide.plugins.IdeaPluginDescriptor;
import com.intellij.ide.plugins.PluginManagerCore;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.extensions.PluginId;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowManager;
import com.intellij.openapi.wm.ex.ToolWindowManagerEx;
import com.intellij.ui.content.Content;
import com.intellij.ui.content.ContentManager;
import com.intellij.ui.content.ContentManagerEvent;
import com.intellij.ui.content.ContentManagerListener;
import io.github.ketraterm.intellij.services.KetraTermProjectTerminalService;
import io.github.ketraterm.session.TerminalStartupCommand;
import io.github.ketraterm.workspace.TerminalProfile;
import io.github.ketraterm.workspace.TerminalProfileKind;
import io.github.ketraterm.workspace.TerminalShellEnvironment;

import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.SwingConstants;
import java.awt.Component;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Runs the OpenCode TUI inside a KetraTerm terminal hosted in the EDITOR AREA.
 *
 * The bundled KetraTerm engine is only used to create and own the terminal session; the terminal
 * pane component is re-parented into an {@link OpenCodeTerminalVirtualFile} editor tab, exactly
 * like the pre-KetraTerm embedded terminal. "Fullscreen" is therefore plain IDE behaviour
 * (hide all tool windows + editor fills the frame), so opening/closing any tool window is
 * handled by the platform itself and stays smooth.
 */
public final class KetraTermBridge {
    private static final Logger LOG = Logger.getInstance(KetraTermBridge.class);
    private static final String TOOL_WINDOW_ID = "KetraTerm";
    private static final String OPENCODE_TOOL_WINDOW_ID = "OpenCode";

    private static final Map<OpenCodeService, Session> SESSIONS = new ConcurrentHashMap<>();

    private KetraTermBridge() {}

    private static final class Session {
        final OpenCodeService service;
        final Project project;
        final KetraTermProjectTerminalService terminalService;
        final ToolWindow toolWindow;
        final Content content;
        final JComponent paneComponent;
        final JComponent focusComponent;
        final OpenCodeTerminalVirtualFile editorFile;
        final ContentManagerListener closeListener;
        volatile boolean closing;
        volatile boolean detached;

        Session(OpenCodeService service, Project project, KetraTermProjectTerminalService terminalService,
                ToolWindow toolWindow, Content content, JComponent paneComponent, JComponent focusComponent,
                OpenCodeTerminalVirtualFile editorFile, ContentManagerListener closeListener) {
            this.service = service;
            this.project = project;
            this.terminalService = terminalService;
            this.toolWindow = toolWindow;
            this.content = content;
            this.paneComponent = paneComponent;
            this.focusComponent = focusComponent;
            this.editorFile = editorFile;
            this.closeListener = closeListener;
        }
    }

    private static Class<?> ketraClass(String className) throws ClassNotFoundException {
        try {
            IdeaPluginDescriptor descriptor = PluginManagerCore.getPlugin(PluginId.getId("io.github.ketraterm.terminal"));
            if (descriptor != null) {
                ClassLoader loader = descriptor.getPluginClassLoader();
                if (loader != null) return Class.forName(className, false, loader);
            }
        } catch (Throwable ignored) {
            // Fall back to this plugin's class loader below.
        }
        return Class.forName(className, false, KetraTermBridge.class.getClassLoader());
    }

    /** True when the bundled KetraTerm engine and its tool-window host are available. */
    public static boolean shouldUseKetraTerm(Project project) {
        if (project == null || project.isDisposed()) return false;
        if (System.getenv("OPENCODE_UI_DISABLE_KETRATERM") != null) return false;
        try {
            ToolWindow tw = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID);
            return tw != null && project.getService(KetraTermProjectTerminalService.class) != null;
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean hasSession(OpenCodeService service) {
        Session session = SESSIONS.get(service);
        return session != null && isContentOpen(session);
    }

    private static boolean isContentOpen(Session session) {
        try {
            if (session.project.isDisposed()) return false;
            ContentManager manager = session.toolWindow.getContentManager();
            return manager.getIndexOfContent(session.content) >= 0;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void clearSavedKetraTermTabs(Project project) {
        try {
            Class<?> storageClass = ketraClass("io.github.ketraterm.intellij.services.KetraTermTerminalTabsStorage");
            Object storage = project.getService(storageClass);
            if (storage == null) return;
            Class<?> stateClass = ketraClass("io.github.ketraterm.intellij.services.TerminalTabsState");
            Object emptyState;
            try {
                emptyState = stateClass.getConstructor().newInstance();
            } catch (Throwable noDefault) {
                emptyState = stateClass
                        .getConstructor(java.util.List.class, int.class)
                        .newInstance(new ArrayList<>(), -1);
            }
            Method replace = storageClass.getMethod("replace", stateClass);
            replace.invoke(storage, emptyState);
        } catch (Throwable t) {
            LOG.debug("[OpenCode] Could not clear KetraTerm saved tabs: " + t.getMessage());
        }
    }

    private static void clearExistingKetraTermTabs(ToolWindow tw) {
        try {
            ContentManager manager = tw.getContentManager();
            Content[] existing = manager.getContents();
            for (Content existingContent : existing) {
                try {
                    manager.removeContent(existingContent, true);
                } catch (Exception e) {
                    LOG.warn("[OpenCode] Could not remove restored KetraTerm tab", e);
                }
            }
        } catch (Throwable t) {
            LOG.debug("[OpenCode] Could not inspect existing KetraTerm tabs: " + t.getMessage());
        }
    }

    /**
     * Open a KetraTerm terminal for the OpenCode TUI and host it in an editor tab.
     * Returns false if KetraTerm could not be invoked so the caller can fall back to the built-in terminal.
     */
    public static boolean open(OpenCodeService service, Project project, int port, String opencodeCommand,
                               String customBasePath) {
        if (service == null || project == null || project.isDisposed() || opencodeCommand == null) return false;
        close(service);
        try {
            ToolWindow tw = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID);
            if (tw == null) return false;
            KetraTermProjectTerminalService terminalService = project.getService(KetraTermProjectTerminalService.class);
            if (terminalService == null) return false;

            Path wd = null;
            String base = customBasePath;
            if (base == null || base.trim().isEmpty()) base = project.getBasePath();
            if (base != null && !base.trim().isEmpty()) wd = Paths.get(base);

            String shell = System.getenv("SHELL");
            if (shell == null || shell.trim().isEmpty() || !(new java.io.File(shell).canExecute())) shell = "/bin/zsh";
            List<String> command = new ArrayList<>();
            command.add(shell);
            command.add("-l");

            Map<String, String> environment = new HashMap<>();
            environment.put("OPENTUI_IMAGE_PROTOCOL", "kitty");

            TerminalStartupCommand startup = new TerminalStartupCommand(
                    "export OPENTUI_IMAGE_PROTOCOL=kitty; " + opencodeCommand);
            TerminalProfile profile = new TerminalProfile(
                    "opencode-" + port,
                    "OpenCode",
                    command,
                    environment,
                    wd,
                    TerminalProfileKind.ZSH,
                    TerminalShellEnvironment.Companion.getEmpty(),
                    startup);

            clearSavedKetraTermTabs(project);
            clearExistingKetraTermTabs(tw);
            Content content;
            try {
                content = terminalService.openProfileTab(tw, profile);
            } catch (Throwable openError) {
                LOG.debug("[OpenCode] openProfileTab before show failed: " + openError.getMessage());
                tw.show();
                content = terminalService.openProfileTab(tw, profile);
            }
            if (content == null) return false;
            Component paneComponent = content.getComponent();
            if (!(paneComponent instanceof JComponent)) {
                LOG.warn("[OpenCode] KetraTerm content is not a Swing component: " + paneComponent);
                return false;
            }

            final Session[] holder = new Session[1];
            ContentManager manager = tw.getContentManager();
            ContentManagerListener listener = new ContentManagerListener() {
                @Override
                public void contentRemoved(ContentManagerEvent event) {
                    Session session = holder[0];
                    if (session == null || event.getContent() != session.content) return;
                    SESSIONS.remove(session.service, session);
                    try {
                        manager.removeContentManagerListener(session.closeListener);
                    } catch (Exception ignored) {
                        // Content manager may be disposing.
                    }
                    if (session.closing || session.detached) return;
                    if (session.project.isDisposed()) return;
                    ApplicationManager.getApplication().invokeLater(() -> {
                        if (session.project.isDisposed()) return;
                        try {
                            // The hosting editor tab must follow the session's lifecycle.
                            OpenCodeTerminalFileEditorProvider.Companion.unregisterEmbeddedComponent(session.editorFile);
                            FileEditorManager.getInstance(session.project).closeFile(session.editorFile);
                        } catch (Throwable ignored) {
                            // Best effort.
                        }
                        try {
                            session.service.onTerminalDisposed();
                        } catch (Exception e) {
                            LOG.warn("[OpenCode] Error handling KetraTerm tab close", e);
                        }
                    });
                }
            };
            OpenCodeTerminalVirtualFile editorFile = new OpenCodeTerminalVirtualFile("OpenCode");
            JComponent focusComponent = findTerminalFocusComponent((JComponent) paneComponent);
            LOG.info("[OpenCode] Terminal focus target: " + focusComponent.getClass().getName());
            Session session = new Session(service, project, terminalService, tw, content,
                    (JComponent) paneComponent, focusComponent, editorFile, listener);
            holder[0] = session;
            SESSIONS.put(service, session);
            manager.addContentManagerListener(listener);
            manager.setSelectedContent(content);
            setKetraTermStripeButtonVisible(project, false);

            // Keep the KetraTerm tool window itself out of the UI: the pane now lives in the editor.
            content.setComponent(new JLabel("OpenCode terminal is open in the editor tab.", SwingConstants.CENTER));
            if (tw.isVisible()) tw.hide();

            OpenCodeTerminalFileEditorProvider.Companion.registerEmbeddedComponent(editorFile,
                    (JComponent) paneComponent, focusComponent, project);

            LOG.info("[OpenCode] Opened KetraTerm terminal in editor tab for port " + port);
            ApplicationManager.getApplication().invokeLater(() -> {
                if (project.isDisposed()) return;
                try {
                    // Hide the other tool windows first so the terminal tab opens at its final
                    // size instead of resizing (and re-rendering) right after becoming visible.
                    hideOtherToolWindows(project);
                    FileEditorManager.getInstance(project).openFile(editorFile, true);
                    try {
                        FileEditorManagerEx.getInstanceEx(project).getCurrentWindow().setFilePinned(editorFile, true);
                    } catch (Throwable ignored) {
                        // Pinning is best effort.
                    }
                    focusTerminalComponent(project, editorFile, focusComponent);
                } catch (Throwable t) {
                    LOG.warn("[OpenCode] Could not show KetraTerm editor tab", t);
                }
            });
            return true;
        } catch (Throwable t) {
            LOG.warn("[OpenCode] Failed to open KetraTerm tab", t);
            try {
                ApplicationManager.getApplication().invokeLater(() ->
                        Messages.showErrorDialog(project, "Failed to launch KetraTerm: " + t.getMessage(), "OpenCode"));
            } catch (Exception ignored) {
                // Best effort notification.
            }
            return false;
        }
    }

    /** Focus the editor tab hosting the KetraTerm terminal and hide every other tool window. */
    public static boolean focus(OpenCodeService service) {
        Session session = SESSIONS.get(service);
        if (session == null || !isContentOpen(session)) return false;
        try {
            // Re-registering cancels any pending post-close disposal of the hosting editor tab.
            OpenCodeTerminalFileEditorProvider.Companion.registerEmbeddedComponent(session.editorFile,
                    session.paneComponent, session.focusComponent, session.project);
            hideOtherToolWindows(session.project);
            FileEditorManager.getInstance(session.project).openFile(session.editorFile, true);
            focusTerminalComponent(session.project, session.editorFile, session.focusComponent);
            return true;
        } catch (Throwable t) {
            LOG.warn("[OpenCode] Failed to focus KetraTerm", t);
            return false;
        }
    }

    /** Insert text into the KetraTerm PTY without submitting, matching the embedded terminal paste path. */
    public static boolean paste(OpenCodeService service, String text) {
        Session session = SESSIONS.get(service);
        if (session == null || text == null || text.isEmpty() || !isContentOpen(session)) return false;
        try {
            Object pane = findPane(session.terminalService, session.paneComponent);
            if (pane == null) return false;
            Object tab = invokeNoArg(pane, "getTab");
            if (tab == null) return false;
            Object termSession = invokeNoArg(tab, "getSession");
            if (termSession == null) return false;
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            Method submit = termSession.getClass().getMethod("submitBytes", byte[].class);
            submit.invoke(termSession, new Object[]{bytes});
            return true;
        } catch (Throwable t) {
            LOG.warn("[OpenCode] KetraTerm paste failed", t);
            return false;
        }
    }

    /** Close the KetraTerm tab when the plugin disconnects/resets a local terminal session. */
    public static void close(OpenCodeService service) {
        Session session = SESSIONS.remove(service);
        if (session == null) return;
        session.closing = true;
        try {
            session.toolWindow.getContentManager().removeContentManagerListener(session.closeListener);
        } catch (Exception ignored) {
            // Best effort.
        }
        try {
            OpenCodeTerminalFileEditorProvider.Companion.unregisterEmbeddedComponent(session.editorFile);
        } catch (Exception ignored) {
            // Best effort.
        }
        try {
            if (!session.project.isDisposed()) {
                FileEditorManager.getInstance(session.project).closeFile(session.editorFile);
            }
        } catch (Exception e) {
            LOG.debug("[OpenCode] Could not close KetraTerm editor tab: " + e.getMessage());
        }
        try {
            ContentManager manager = session.toolWindow.getContentManager();
            if (manager.getIndexOfContent(session.content) >= 0) {
                manager.removeContent(session.content, true);
            }
        } catch (Exception e) {
            LOG.warn("[OpenCode] Could not close KetraTerm tab", e);
        }
        setKetraTermStripeButtonVisible(session.project, true);
    }

    /** Project closing: leave the KetraTerm tab intact, but stop callbacks into the disposed OpenCode service. */
    public static void detach(OpenCodeService service) {
        Session session = SESSIONS.remove(service);
        if (session == null) return;
        session.detached = true;
        try {
            session.toolWindow.getContentManager().removeContentManagerListener(session.closeListener);
        } catch (Exception ignored) {
            // Best effort.
        }
        try {
            OpenCodeTerminalFileEditorProvider.Companion.unregisterEmbeddedComponent(session.editorFile);
        } catch (Exception ignored) {
            // Best effort.
        }
        setKetraTermStripeButtonVisible(session.project, true);
    }

    /** Locates the KetraTerm terminal component that accepts keyboard focus. */
    private static JComponent findTerminalFocusComponent(JComponent paneComponent) {
        try {
            Component terminal = findDescendantByClassName(paneComponent, "SwingTerminal", 12);
            if (terminal instanceof JComponent && terminal.isFocusable()) return (JComponent) terminal;
        } catch (Throwable ignored) {
            // Fall back to the pane component.
        }
        return paneComponent;
    }

    private static Component findDescendantByClassName(Component root, String name, int depth) {
        if (root == null || depth < 0) return null;
        String className = root.getClass().getName();
        if (className.equals(name) || className.endsWith("." + name)) return root;
        if (root instanceof java.awt.Container) {
            for (Component child : ((java.awt.Container) root).getComponents()) {
                Component found = findDescendantByClassName(child, name, depth - 1);
                if (found != null) return found;
            }
        }
        return null;
    }

    /**
     * Moves keyboard focus into the terminal once the editor tab and terminal component are
     * actually showing. The editor steals focus while the tab is being opened and KetraTerm binds
     * the terminal asynchronously, so keep retrying briefly until the terminal owns focus.
     */
    private static void focusTerminalComponent(final Project project, final OpenCodeTerminalVirtualFile editorFile,
                                               final JComponent target) {
        if (project == null || target == null) return;
        final int[] attempts = {0};
        final int[] stableTicks = {0};
        final javax.swing.Timer timer = new javax.swing.Timer(60, null);
        timer.addActionListener(event -> {
            try {
                if (project.isDisposed()) {
                    timer.stop();
                    return;
                }
                attempts[0]++;
                boolean selected = true;
                if (editorFile != null) {
                    FileEditorManager manager = FileEditorManager.getInstance(project);
                    selected = manager.getSelectedEditor(editorFile) != null;
                    if (!selected && attempts[0] > 8) {
                        // Give the opening editor a few ticks, then respect a later tab switch.
                        timer.stop();
                        return;
                    }
                }
                boolean focused = false;
                if (selected && target.isShowing()) {
                    try {
                        com.intellij.openapi.wm.IdeFocusManager.getInstance(project).requestFocus(target, true);
                    } catch (Throwable ignored) {
                        // Fall back to Swing focus below.
                    }
                    target.requestFocusInWindow();
                    Component owner = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
                    focused = owner != null && (owner == target || javax.swing.SwingUtilities.isDescendingFrom(owner, target));
                }
                stableTicks[0] = focused ? stableTicks[0] + 1 : 0;
                // Keep re-asserting until the terminal has held focus for ~0.5s, so a late
                // editor/IDE focus pass cannot steal it right after the tab opens.
                if (stableTicks[0] >= 8 || attempts[0] >= 60) {
                    timer.stop();
                }
            } catch (Throwable ignored) {
                timer.stop();
            }
        });
        timer.setRepeats(true);
        timer.start();
        ApplicationManager.getApplication().invokeLater(() -> {
            if (project.isDisposed() || !target.isShowing()) return;
            try {
                com.intellij.openapi.wm.IdeFocusManager.getInstance(project).requestFocus(target, true);
            } catch (Throwable ignored) {
                // Fall back to Swing focus below.
            }
            target.requestFocusInWindow();
        });
    }

    /** Same fullscreen treatment as the pre-KetraTerm embedded terminal: hide open tool windows. */
    private static void hideOtherToolWindows(Project project) {
        if (project == null || project.isDisposed()) return;
        try {
            ToolWindowManagerEx manager = ToolWindowManagerEx.Companion.getInstanceEx(project);
            for (ToolWindow other : manager.getToolWindows()) {
                String id = other.getId();
                if (id == null || TOOL_WINDOW_ID.equals(id) || !other.isVisible()) continue;
                try {
                    other.hide();
                } catch (Exception e) {
                    LOG.debug("[OpenCode] Could not hide tool window " + id + ": " + e.getMessage());
                }
            }
        } catch (Throwable t) {
            LOG.debug("[OpenCode] Could not hide tool windows: " + t.getMessage());
        }
    }

    /**
     * The KetraTerm tool window is only a session holder; hide its stripe button so it never
     * appears in the tool-window bars (the terminal lives in the editor tab instead).
     */
    private static void setKetraTermStripeButtonVisible(Project project, boolean visible) {
        if (project == null || project.isDisposed()) return;
        try {
            ToolWindow tw = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID);
            if (tw == null) return;
            Object info = tw.getClass().getMethod("getWindowInfo").invoke(tw);
            info.getClass().getMethod("setShowStripeButton", boolean.class).invoke(info, visible);
            Object manager = ToolWindowManagerEx.Companion.getInstanceEx(project);
            Method revalidate = null;
            for (Method method : manager.getClass().getMethods()) {
                if ("revalidateStripeButtons$intellij_platform_ide_impl".equals(method.getName())
                        && method.getParameterCount() == 0) {
                    revalidate = method;
                    break;
                }
            }
            if (revalidate != null) {
                revalidate.setAccessible(true);
                revalidate.invoke(manager);
            }
        } catch (Throwable t) {
            LOG.debug("[OpenCode] Could not update KetraTerm stripe button: " + t.getMessage());
        }
    }

    private static Object findPane(Object terminalService, Component root) {
        if (root == null) return null;
        try {
            Method paneForComponent = null;
            for (Method m : terminalService.getClass().getMethods()) {
                if (m.getName().startsWith("paneForComponent") && m.getParameterCount() == 1
                        && m.getParameterTypes()[0] == Component.class) {
                    paneForComponent = m;
                    break;
                }
            }
            if (paneForComponent == null) return null;
            return findPaneRecursive(terminalService, paneForComponent, root, 4);
        } catch (Exception e) {
            return null;
        }
    }

    private static Object findPaneRecursive(Object terminalService, Method paneForComponent, Component component, int depth) {
        if (component == null || depth < 0) return null;
        try {
            Object pane = paneForComponent.invoke(terminalService, component);
            if (pane != null) return pane;
        } catch (Exception ignored) {
            // Try children.
        }
        if (component instanceof java.awt.Container) {
            for (Component child : ((java.awt.Container) component).getComponents()) {
                Object pane = findPaneRecursive(terminalService, paneForComponent, child, depth - 1);
                if (pane != null) return pane;
            }
        }
        return null;
    }

    private static Object invokeNoArg(Object target, String method) throws Exception {
        if (target == null) return null;
        Method m = target.getClass().getMethod(method);
        return m.invoke(target);
    }
}
