package ai.opencode.ide.jetbrains.ketraterm;

import ai.opencode.ide.jetbrains.OpenCodeService;
import ai.opencode.ide.jetbrains.terminal.OpenCodeTerminalFileEditorProvider;
import ai.opencode.ide.jetbrains.terminal.OpenCodeTerminalVirtualFile;
import com.intellij.ide.plugins.IdeaPluginDescriptor;
import com.intellij.ide.plugins.PluginManagerCore;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.extensions.PluginId;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.fileEditor.FileEditorManagerEvent;
import com.intellij.openapi.fileEditor.FileEditorManagerListener;
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx;
import com.intellij.openapi.fileEditor.impl.EditorWindow;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.vfs.VirtualFile;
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
import javax.swing.JPanel;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.border.Border;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Container;
import java.awt.event.ContainerAdapter;
import java.awt.event.ContainerEvent;
import java.awt.event.ContainerListener;
import java.awt.event.HierarchyEvent;
import java.awt.event.HierarchyListener;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;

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
    private static final Map<Project, ChromeTracker> CHROME_TRACKERS = new ConcurrentHashMap<>();

    private KetraTermBridge() {}

    private static final class Session {
        final OpenCodeService service;
        final Project project;
        final KetraTermProjectTerminalService terminalService;
        final ToolWindow toolWindow;
        final Content content;
        final JComponent paneComponent;
        final OpenCodeTerminalVirtualFile editorFile;
        final ContentManagerListener closeListener;
        final EmbeddedScrollbarHandler scrollbarHandler;
        volatile boolean closing;
        volatile boolean detached;

        Session(OpenCodeService service, Project project, KetraTermProjectTerminalService terminalService,
                ToolWindow toolWindow, Content content, JComponent paneComponent,
                OpenCodeTerminalVirtualFile editorFile, ContentManagerListener closeListener) {
            this.service = service;
            this.project = project;
            this.terminalService = terminalService;
            this.toolWindow = toolWindow;
            this.content = content;
            this.paneComponent = paneComponent;
            this.editorFile = editorFile;
            this.closeListener = closeListener;
            this.scrollbarHandler = new EmbeddedScrollbarHandler(
                    terminalService, paneComponent, content, message -> LOG.info("[OpenCode] " + message));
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
                        session.scrollbarHandler.release();
                    } catch (Throwable ignored) {
                        // Best effort.
                    }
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
                        refreshChromeAfterSessionRemoved(session.project);
                        try {
                            session.service.onTerminalDisposed();
                        } catch (Exception e) {
                            LOG.warn("[OpenCode] Error handling KetraTerm tab close", e);
                        }
                    });
                }
            };
            OpenCodeTerminalVirtualFile editorFile = new OpenCodeTerminalVirtualFile("OpenCode(" + port + ")");
            Session session = new Session(service, project, terminalService, tw, content,
                    (JComponent) paneComponent, editorFile, listener);
            holder[0] = session;
            SESSIONS.put(service, session);
            manager.addContentManagerListener(listener);
            manager.setSelectedContent(content);
            setKetraTermStripeButtonVisible(project, false);

            // Keep the KetraTerm tool window itself out of the UI: the pane now lives in the editor.
            content.setComponent(new JLabel("OpenCode terminal is open in the editor tab.", SwingConstants.CENTER));
            if (tw.isVisible()) tw.hide();

            // One-shot scrollbar handling must be armed on the fixed replaceContent container before
            // the embedded content is registered/opened in the editor.
            armScrollbarHandlerBeforeRegistration(session);

            OpenCodeTerminalFileEditorProvider.Companion.registerEmbeddedComponent(editorFile,
                    (JComponent) paneComponent, null, project);

            LOG.info("[OpenCode] Opened KetraTerm terminal in editor tab for port " + port);
            final Session openedSession = session;
            ApplicationManager.getApplication().invokeLater(() -> {
                if (project.isDisposed()) return;
                try {
                    // Hide the other tool windows first so the terminal tab opens at its final
                    // size instead of resizing (and re-rendering) right after becoming visible.
                    ChromeTracker tracker = ensureChromeTracker(project);
                    hideOtherToolWindows(project);
                    FileEditorManager.getInstance(project).openFile(editorFile, true);
                    try {
                        FileEditorManagerEx.getInstanceEx(project).getCurrentWindow().setFilePinned(editorFile, true);
                    } catch (Throwable ignored) {
                        // Pinning is best effort.
                    }
                    focusTerminalComponent(project, editorFile, (JComponent) paneComponent);
                    if (tracker != null) tracker.evaluateNow();
                    openedSession.scrollbarHandler.start(openedSession.project);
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
                    session.paneComponent, null, session.project);
            // Idempotent: no-op when resolved/listening, or when the pane detaches/reattaches.
            armScrollbarHandlerBeforeRegistration(session);
            ChromeTracker tracker = ensureChromeTracker(session.project);
            hideOtherToolWindows(session.project);
            FileEditorManager.getInstance(session.project).openFile(session.editorFile, true);
            focusTerminalComponent(session.project, session.editorFile, session.paneComponent);
            if (tracker != null) tracker.evaluateNow();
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
            session.scrollbarHandler.release();
        } catch (Throwable ignored) {
            // Best effort.
        }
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
        refreshChromeAfterSessionRemoved(session.project);
    }

    /** Project closing: leave the KetraTerm tab intact, but stop callbacks into the disposed OpenCode service. */
    public static void detach(OpenCodeService service) {
        Session session = SESSIONS.remove(service);
        if (session == null) return;
        session.detached = true;
        try {
            session.scrollbarHandler.release();
        } catch (Throwable ignored) {
            // Best effort.
        }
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
        refreshChromeAfterSessionRemoved(session.project);
    }

    /**
     * Locates the KetraTerm terminal component that accepts keyboard focus. The terminal pane is
     * created asynchronously (the content starts as a startup view), so this must be resolved at
     * focus time rather than when the tab is created.
     */
    private static JComponent findTerminalFocusComponent(JComponent container) {
        if (container == null) return null;
        try {
            Component terminal = findDescendantByClassName(container, "SwingTerminal", 12);
            if (terminal instanceof JComponent && terminal.isFocusable()) return (JComponent) terminal;
        } catch (Throwable ignored) {
            // Terminal not created yet.
        }
        return null;
    }

    private static Component findDescendantByClassName(Component root, String name, int depth) {
        if (root == null || depth < 0) return null;
        String className = root.getClass().getName();
        if (className.equals(name) || className.endsWith("." + name)
                || ("SwingTerminal".equals(name) && className.endsWith("SwingTerminal"))) {
            return root;
        }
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
                                               final JComponent container) {
        if (project == null || container == null) return;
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
                JComponent target = findTerminalFocusComponent(container);
                boolean focused = false;
                if (selected && target != null && target.isShowing()) {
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
                if (stableTicks[0] >= 8 || attempts[0] >= 80) {
                    if (stableTicks[0] >= 8) {
                        LOG.info("[OpenCode] Terminal focus acquired");
                    }
                    timer.stop();
                }
            } catch (Throwable ignored) {
                timer.stop();
            }
        });
        timer.setRepeats(true);
        timer.start();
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

    /**
     * Arms the one-shot scrollbar mount watcher for a session's fixed replaceContent container.
     * Installation and the existing-mount check run serially on the EDT; when the caller is not on
     * the EDT the start is queued before the later editor-open invokeLater, so the observer is
     * guaranteed to precede the first possible pane mount.
     */
    private static void armScrollbarHandlerBeforeRegistration(final Session session) {
        if (session == null) return;
        if (SwingUtilities.isEventDispatchThread()) {
            session.scrollbarHandler.start(session.project);
        } else {
            try {
                ApplicationManager.getApplication().invokeLater(() -> {
                    if (!session.project.isDisposed()) session.scrollbarHandler.start(session.project);
                });
            } catch (Throwable t) {
                LOG.debug("[OpenCode] Could not schedule scrollbar watcher: " + t.getMessage());
            }
        }
    }

    private static void runOnEdt(Runnable action) {
        if (action == null) return;
        if (SwingUtilities.isEventDispatchThread()) {
            action.run();
        } else {
            SwingUtilities.invokeLater(action);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Full-bleed chrome ownership (per project / actual EditorsSplitters / actual EditorTabs)
    // ---------------------------------------------------------------------------------------------

    private static ChromeTracker ensureChromeTracker(Project project) {
        if (project == null || project.isDisposed()) return null;
        ChromeTracker tracker = CHROME_TRACKERS.get(project);
        if (tracker != null && !tracker.isDisposed()) return tracker;
        synchronized (CHROME_TRACKERS) {
            tracker = CHROME_TRACKERS.get(project);
            if (tracker != null && !tracker.isDisposed()) return tracker;
            try {
                tracker = new ChromeTracker(project);
                CHROME_TRACKERS.put(project, tracker);
                return tracker;
            } catch (Throwable t) {
                LOG.debug("[OpenCode] Could not install editor chrome tracker: " + t.getMessage());
                return null;
            }
        }
    }

    private static boolean hasOpenCodeSessionForProject(Project project) {
        for (Session session : SESSIONS.values()) {
            if (session.project == project) return true;
        }
        return false;
    }

    private static void refreshChromeAfterSessionRemoved(final Project project) {
        if (project == null) return;
        final ChromeTracker tracker = CHROME_TRACKERS.get(project);
        if (tracker == null) return;
        runOnEdt(() -> {
            if (tracker.isDisposed()) return;
            if (project.isDisposed()) {
                tracker.disposeTracker(false);
                return;
            }
            tracker.evaluateNow();
            if (!hasOpenCodeSessionForProject(project)) {
                tracker.disposeTracker(true);
            }
        });
    }

    /**
     * Requests a controlled ChromeTracker re-evaluation (theme/compact-tab appearance changes).
     * FullBleedEngine lease recomputation stays inside the tracker; callers never write
     * EditorTabs border/showBorder directly.
     */
    public static void scheduleChromeReevaluation() {
        for (ChromeTracker tracker : CHROME_TRACKERS.values()) {
            if (tracker == null || tracker.isDisposed()) continue;
            try {
                tracker.scheduleEvaluate();
            } catch (Throwable t) {
                LOG.debug("[OpenCode] Could not schedule chrome re-evaluation: " + t.getMessage());
            }
        }
    }

    private static List<FullBleedEngine.Group> collectChromeGroups(Project project) {
        List<FullBleedEngine.Group> out = new ArrayList<>();
        try {
            FileEditorManagerEx manager = FileEditorManagerEx.getInstanceEx(project);
            EditorWindow[] windows = manager.getWindows();
            if (windows == null) return out;
            for (EditorWindow window : windows) {
                if (window == null) continue;
                try {
                    if (window.isDisposed()) continue;
                    Object owner = window.getOwner();
                    if (!(owner instanceof JComponent)) continue;
                    VirtualFile selected = window.getSelectedFile();
                    boolean selectedOpenCode = selected instanceof OpenCodeTerminalVirtualFile;
                    JComponent tabs = editorTabsFor(window);
                    out.add(new FullBleedEngine.Group(
                            (JComponent) owner, window, selected, selectedOpenCode, tabs));
                } catch (Throwable t) {
                    LOG.debug("[OpenCode] Could not inspect editor window for chrome: " + t.getMessage());
                }
            }
        } catch (Throwable t) {
            LOG.debug("[OpenCode] Could not collect editor groups for chrome: " + t.getMessage());
        }
        return out;
    }

    private static List<JComponent> collectSplitters(Project project, List<FullBleedEngine.Group> groups) {
        List<JComponent> out = new ArrayList<>();
        if (groups != null) {
            for (FullBleedEngine.Group group : groups) {
                if (group != null && group.splitters != null && !out.contains(group.splitters)) {
                    out.add(group.splitters);
                }
            }
        }
        try {
            FileEditorManagerEx manager = FileEditorManagerEx.getInstanceEx(project);
            Object main = manager.getSplitters();
            if (main instanceof JComponent && !out.contains(main)) out.add((JComponent) main);
        } catch (Throwable t) {
            LOG.debug("[OpenCode] Could not resolve main splitters: " + t.getMessage());
        }
        return out;
    }

    private static List<Object> collectOpenCodeFilesForProject(Project project) {
        List<Object> out = new ArrayList<>();
        if (project == null) return out;
        for (Session session : SESSIONS.values()) {
            if (session != null && session.project == project && session.editorFile != null) {
                if (!out.contains(session.editorFile)) out.add(session.editorFile);
            }
        }
        try {
            VirtualFile[] open = FileEditorManager.getInstance(project).getOpenFiles();
            if (open != null) {
                for (VirtualFile file : open) {
                    if (file instanceof OpenCodeTerminalVirtualFile && !out.contains(file)) {
                        out.add(file);
                    }
                }
            }
        } catch (Throwable t) {
            LOG.debug("[OpenCode] Could not list OpenCode editor files: " + t.getMessage());
        }
        return out;
    }

    private static List<JComponent> collectTabsComponents(List<FullBleedEngine.Group> groups) {
        List<JComponent> out = new ArrayList<>();
        if (groups == null) return out;
        for (FullBleedEngine.Group group : groups) {
            if (group != null && group.tabs != null && !out.contains(group.tabs)) {
                out.add(group.tabs);
            }
        }
        return out;
    }

    private static JComponent editorTabsFor(EditorWindow window) {
        try {
            Object tabbedPane = invokeCompatible(window, "getTabbedPane");
            if (tabbedPane == null) return null;
            Object tabs = invokeCompatible(tabbedPane, "getTabs");
            if (tabs instanceof JComponent) return (JComponent) tabs;
            if (tabs != null) {
                Object component = invokeCompatible(tabs, "getComponent");
                if (component instanceof JComponent) return (JComponent) component;
            }
            Object component = invokeCompatible(tabbedPane, "getComponent");
            if (component instanceof JComponent) return (JComponent) component;
        } catch (Throwable t) {
            LOG.debug("[OpenCode] Could not resolve EditorTabs for window: " + t.getMessage());
        }
        return null;
    }

    private static Object invokeCompatible(Object target, String namePrefix, Object... args) {
        if (target == null) return null;
        for (Method m : target.getClass().getMethods()) {
            String name = m.getName();
            if ((name.equals(namePrefix) || name.startsWith(namePrefix + "$") || name.startsWith(namePrefix))
                    && m.getParameterCount() == args.length) {
                try {
                    m.setAccessible(true);
                    return m.invoke(target, args);
                } catch (Throwable ignored) {
                    // Try the next candidate.
                }
            }
        }
        return null;
    }

    /** EDT-only lifecycle owner for the project's editor chrome leases. */
    private static final class ChromeTracker {
        private final Project project;
        private final Disposable disposable;
        private final FullBleedEngine engine =
                new FullBleedEngine(FullBleedEngine::createPlatformNoopBorderPainter,
                        message -> LOG.debug("[OpenCode] " + message));
        private final OpenCodeTabLabelAligner labelAligner =
                new OpenCodeTabLabelAligner(message -> LOG.debug("[OpenCode] " + message));
        private final Map<Container, ContainerListener> watchedContainers = new LinkedHashMap<>();
        private final Map<Component, HierarchyListener> watchedComponents = new LinkedHashMap<>();
        private volatile boolean disposed;
        private boolean evaluateScheduled;

        ChromeTracker(final Project project) {
            this.project = project;
            this.disposable = Disposer.newDisposable("OpenCode.FullBleedChrome");
            Disposer.register(project, disposable);
            Disposer.register(disposable, (Disposable) this::onProjectDisposed);
            project.getMessageBus().connect(disposable).subscribe(
                    FileEditorManagerListener.FILE_EDITOR_MANAGER,
                    new FileEditorManagerListener() {
                        @Override
                        public void fileOpened(FileEditorManager source, VirtualFile file) {
                            scheduleEvaluate();
                        }

                        @Override
                        public void fileClosed(FileEditorManager source, VirtualFile file) {
                            scheduleEvaluate();
                        }

                        @Override
                        public void selectionChanged(FileEditorManagerEvent event) {
                            scheduleEvaluate();
                        }
                    });
        }

        boolean isDisposed() {
            return disposed;
        }

        void scheduleEvaluate() {
            synchronized (this) {
                if (disposed || evaluateScheduled) return;
                evaluateScheduled = true;
            }
            try {
                ApplicationManager.getApplication().invokeLater(() -> {
                    synchronized (this) {
                        evaluateScheduled = false;
                    }
                    evaluateNow();
                });
            } catch (Throwable t) {
                synchronized (this) {
                    evaluateScheduled = false;
                }
                LOG.debug("[OpenCode] Could not schedule editor chrome evaluation: " + t.getMessage());
            }
        }

        void evaluateNow() {
            if (disposed || project.isDisposed()) return;
            if (!SwingUtilities.isEventDispatchThread()) {
                scheduleEvaluate();
                return;
            }
            try {
                List<FullBleedEngine.Group> groups = collectChromeGroups(project);
                List<JComponent> splitters = collectSplitters(project, groups);
                engine.evaluate(groups, splitters);
                updateTopologyWatchers(groups, splitters);
                labelAligner.sync(collectOpenCodeFilesForProject(project), collectTabsComponents(groups));
            } catch (Throwable t) {
                LOG.debug("[OpenCode] Could not evaluate editor chrome: " + t.getMessage());
            }
        }

        private void updateTopologyWatchers(List<FullBleedEngine.Group> groups, List<JComponent> splitters) {
            Set<Container> targetContainers = new LinkedHashSet<>();
            Set<Component> targetComponents = new LinkedHashSet<>();
            for (JComponent splitter : splitters) {
                addWatchChain(splitter, splitter, targetContainers, targetComponents);
            }
            for (FullBleedEngine.Group group : groups) {
                if (group != null && group.tabs != null) {
                    addWatchChain(group.tabs, group.splitters, targetContainers, targetComponents);
                }
            }

            for (final Container container : targetContainers) {
                if (watchedContainers.containsKey(container)) continue;
                ContainerListener listener = new ContainerAdapter() {
                    @Override
                    public void componentAdded(ContainerEvent e) {
                        scheduleEvaluate();
                    }

                    @Override
                    public void componentRemoved(ContainerEvent e) {
                        scheduleEvaluate();
                    }
                };
                watchedContainers.put(container, listener);
                try {
                    container.addContainerListener(listener);
                } catch (Throwable t) {
                    watchedContainers.remove(container);
                }
            }
            for (final Component component : targetComponents) {
                if (watchedComponents.containsKey(component)) continue;
                HierarchyListener listener = e -> {
                    long flags = e.getChangeFlags();
                    if ((flags & (HierarchyEvent.PARENT_CHANGED | HierarchyEvent.DISPLAYABILITY_CHANGED)) != 0) {
                        scheduleEvaluate();
                    }
                };
                watchedComponents.put(component, listener);
                try {
                    component.addHierarchyListener(listener);
                } catch (Throwable t) {
                    watchedComponents.remove(component);
                }
            }

            List<Container> staleContainers = new ArrayList<>();
            for (Container container : watchedContainers.keySet()) {
                if (!targetContainers.contains(container)) staleContainers.add(container);
            }
            for (Container container : staleContainers) {
                ContainerListener listener = watchedContainers.remove(container);
                if (listener != null) {
                    try {
                        container.removeContainerListener(listener);
                    } catch (Throwable ignored) {
                        // Component may already be disposed.
                    }
                }
            }
            List<Component> staleComponents = new ArrayList<>();
            for (Component component : watchedComponents.keySet()) {
                if (!targetComponents.contains(component)) staleComponents.add(component);
            }
            for (Component component : staleComponents) {
                HierarchyListener listener = watchedComponents.remove(component);
                if (listener != null) {
                    try {
                        component.removeHierarchyListener(listener);
                    } catch (Throwable ignored) {
                        // Component may already be disposed.
                    }
                }
            }
        }

        private static void addWatchChain(
                Component start,
                JComponent stopAt,
                Set<Container> containers,
                Set<Component> components) {
            if (start == null) return;
            Component current = start;
            int guard = 0;
            while (current != null && guard++ < 32) {
                components.add(current);
                if (current instanceof Container) containers.add((Container) current);
                if (current == stopAt) break;
                current = current.getParent();
            }
            if (stopAt != null) {
                components.add(stopAt);
                if (stopAt instanceof Container) containers.add((Container) stopAt);
            }
        }

        void disposeTracker(boolean restore) {
            synchronized (this) {
                if (disposed) return;
                disposed = true;
            }
            detachAllWatchers();
            try {
                labelAligner.releaseAll();
            } catch (Throwable t) {
                LOG.debug("[OpenCode] Could not release tab label alignment: " + t.getMessage());
            }
            try {
                engine.releaseAll(restore && !project.isDisposed());
            } catch (Throwable t) {
                LOG.debug("[OpenCode] Could not release editor chrome ownership: " + t.getMessage());
            }
            try {
                if (!Disposer.isDisposed(disposable)) Disposer.dispose(disposable);
            } catch (Throwable t) {
                LOG.debug("[OpenCode] Could not dispose chrome tracker registration: " + t.getMessage());
            }
            CHROME_TRACKERS.remove(project, this);
        }

        private void onProjectDisposed() {
            synchronized (this) {
                if (disposed) return;
                disposed = true;
            }
            detachAllWatchers();
            try {
                labelAligner.releaseAll();
            } catch (Throwable ignored) {
                // Project components are disposing.
            }
            try {
                engine.releaseAll(false);
            } catch (Throwable ignored) {
                // Project components are disposing.
            }
            CHROME_TRACKERS.remove(project, this);
        }

        private void detachAllWatchers() {
            List<Map.Entry<Container, ContainerListener>> containers =
                    new ArrayList<>(watchedContainers.entrySet());
            watchedContainers.clear();
            for (Map.Entry<Container, ContainerListener> entry : containers) {
                try {
                    entry.getKey().removeContainerListener(entry.getValue());
                } catch (Throwable ignored) {
                    // Component may already be disposed.
                }
            }
            List<Map.Entry<Component, HierarchyListener>> components =
                    new ArrayList<>(watchedComponents.entrySet());
            watchedComponents.clear();
            for (Map.Entry<Component, HierarchyListener> entry : components) {
                try {
                    entry.getKey().removeHierarchyListener(entry.getValue());
                } catch (Throwable ignored) {
                    // Component may already be disposed.
                }
            }
        }
    }

    /**
     * Editor chrome ownership engine. All methods run on the EDT. Shared splitters values are
     * leased per actual splitters component; local EditorTabs values are leased per actual tabs
     * component. Original values are saved only when this engine is the one writing them, and
     * restores only overwrite fields that still equal our written value.
     */
    static final class FullBleedEngine {
        static final class Group {
            final JComponent splitters;
            final Object windowKey;
            final Object selectedFileKey;
            final boolean selectedOpenCode;
            final JComponent tabs;

            Group(JComponent splitters, Object windowKey, Object selectedFileKey,
                  boolean selectedOpenCode, JComponent tabs) {
                this.splitters = splitters;
                this.windowKey = windowKey;
                this.selectedFileKey = selectedFileKey;
                this.selectedOpenCode = selectedOpenCode;
                this.tabs = tabs;
            }
        }

        private static final class TabsLease {
            final JComponent tabs;
            boolean borderOwned;
            Border savedBorder;
            boolean showBorderOwned;
            Boolean savedShowBorder;

            TabsLease(JComponent tabs) {
                this.tabs = tabs;
            }
        }

        private static final class SharedLease {
            final JComponent splitters;
            boolean borderOwned;
            Border savedBorder;
            boolean painterOwned;
            Object savedPainter;
            Object appliedPainter;

            SharedLease(JComponent splitters) {
                this.splitters = splitters;
            }
        }

        private final Map<JComponent, SharedLease> sharedLeases = new LinkedHashMap<>();
        private final Map<JComponent, TabsLease> tabsLeases = new LinkedHashMap<>();
        private final Map<JComponent, Set<Object>> sharedOwners = new LinkedHashMap<>();
        private final Supplier<Object> noopPainterSupplier;
        private final Consumer<String> log;

        FullBleedEngine() {
            this(FullBleedEngine::createPlatformNoopBorderPainter, null);
        }

        FullBleedEngine(Supplier<Object> noopPainterSupplier) {
            this(noopPainterSupplier, null);
        }

        FullBleedEngine(Supplier<Object> noopPainterSupplier, Consumer<String> log) {
            this.noopPainterSupplier = noopPainterSupplier;
            this.log = log;
        }

        void evaluate(List<Group> inputGroups, List<JComponent> explicitSplitters) {
            LinkedHashMap<JComponent, List<Group>> bySplitters = new LinkedHashMap<>();
            if (inputGroups != null) {
                for (Group group : inputGroups) {
                    if (group == null || group.splitters == null) continue;
                    bySplitters.computeIfAbsent(group.splitters, key -> new ArrayList<>()).add(group);
                }
            }
            if (explicitSplitters != null) {
                for (JComponent splitter : explicitSplitters) {
                    if (splitter != null) bySplitters.computeIfAbsent(splitter, key -> new ArrayList<>());
                }
            }

            Set<JComponent> openCodeTabs = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            for (Map.Entry<JComponent, List<Group>> entry : bySplitters.entrySet()) {
                LinkedHashSet<Object> owners = new LinkedHashSet<>();
                for (Group group : entry.getValue()) {
                    if (!group.selectedOpenCode) continue;
                    owners.add(group.selectedFileKey != null ? group.selectedFileKey : group.windowKey);
                    if (group.tabs != null) openCodeTabs.add(group.tabs);
                }
                sharedOwners.put(entry.getKey(), owners);
            }

            // Release old hosts first: any tabs lease no longer selected as OpenCode restores its
            // own fields and is dropped before new OpenCode hosts are applied.
            List<JComponent> staleTabs = new ArrayList<>();
            for (JComponent tabs : tabsLeases.keySet()) {
                if (!openCodeTabs.contains(tabs)) staleTabs.add(tabs);
            }
            for (JComponent tabs : staleTabs) {
                TabsLease lease = tabsLeases.remove(tabs);
                if (lease != null) restoreTabsLease(lease);
            }

            // Shared splitters ownership only survives while the splitters still exists.
            List<JComponent> staleShared = new ArrayList<>();
            for (JComponent splitters : sharedLeases.keySet()) {
                if (!bySplitters.containsKey(splitters)) staleShared.add(splitters);
            }
            for (JComponent splitters : staleShared) {
                SharedLease lease = sharedLeases.remove(splitters);
                if (lease != null) restoreSharedLease(lease);
            }
            for (JComponent splitters : new ArrayList<>(sharedOwners.keySet())) {
                if (!bySplitters.containsKey(splitters)) sharedOwners.remove(splitters);
            }

            for (Map.Entry<JComponent, List<Group>> entry : bySplitters.entrySet()) {
                JComponent splitters = entry.getKey();
                List<Group> groups = entry.getValue();
                boolean dedicated = !groups.isEmpty();
                for (Group group : groups) {
                    if (!group.selectedOpenCode) {
                        dedicated = false;
                        break;
                    }
                }
                if (dedicated) {
                    Set<Object> owners = sharedOwners.get(splitters);
                    if (owners == null) {
                        owners = new LinkedHashSet<>();
                        sharedOwners.put(splitters, owners);
                    }
                    applyShared(splitters, owners);
                } else {
                    sharedOwners.put(splitters, new LinkedHashSet<>());
                    restoreShared(splitters);
                }
            }

            // Local tabs de-seam applies whenever that group currently selects an OpenCode editor,
            // both in dedicated areas and in the OpenCode group of a mixed split.
            for (JComponent tabs : openCodeTabs) {
                applyTabs(tabs);
            }
        }

        void releaseAll(boolean restore) {
            if (restore) {
                List<TabsLease> tabLeases = new ArrayList<>(tabsLeases.values());
                tabsLeases.clear();
                for (TabsLease lease : tabLeases) restoreTabsLease(lease);
                List<SharedLease> shared = new ArrayList<>(sharedLeases.values());
                sharedLeases.clear();
                for (SharedLease lease : shared) restoreSharedLease(lease);
            } else {
                tabsLeases.clear();
                sharedLeases.clear();
            }
            sharedOwners.clear();
        }

        private void applyShared(JComponent splitters, Set<Object> owners) {
            SharedLease lease = sharedLeases.get(splitters);
            boolean changed = false;

            Border currentBorder = splitters.getBorder();
            if (lease != null && lease.borderOwned) {
                if (currentBorder == null) {
                    // Our written value; keep ownership.
                } else if (currentBorder == lease.savedBorder) {
                    // External code restored/aved the original; re-apply our seam removal.
                    if (splitters.getBorder() != null) {
                        splitters.setBorder(null);
                        changed = true;
                    }
                } else {
                    // A different border (IDE/theme takeover) appeared; lease it as new original.
                    lease.savedBorder = currentBorder;
                    splitters.setBorder(null);
                    changed = true;
                }
            } else if (currentBorder != null) {
                if (lease == null) {
                    lease = new SharedLease(splitters);
                    sharedLeases.put(splitters, lease);
                }
                Border saved = currentBorder;
                splitters.setBorder(null);
                lease.borderOwned = true;
                lease.savedBorder = saved;
                changed = true;
            }

            boolean hasPainterGetter = findCompatibleMethod(splitters, "getBorderPainter", 0) != null;
            boolean hasPainterSetter = findCompatibleMethod(splitters, "setBorderPainter", 1) != null;
            if (hasPainterGetter && hasPainterSetter) {
                Object currentPainter = invokeGetter(splitters, "getBorderPainter");
                boolean previouslyOwned = lease != null && lease.painterOwned;
                if (previouslyOwned && currentPainter == lease.appliedPainter) {
                    // Our no-op painter is still installed; keep ownership.
                } else if (isNoopBorderPainter(currentPainter)) {
                    if (previouslyOwned && lease != null) {
                        // Someone else installed a no-op painter; release our ownership record.
                        lease.painterOwned = false;
                        lease.savedPainter = null;
                        lease.appliedPainter = null;
                    }
                } else {
                    Object noop = lease != null && lease.appliedPainter != null
                            ? lease.appliedPainter
                            : (noopPainterSupplier != null ? noopPainterSupplier.get() : null);
                    if (noop != null) {
                        if (lease == null) {
                            lease = new SharedLease(splitters);
                            sharedLeases.put(splitters, lease);
                        }
                        Object savedPainter = currentPainter;
                        if (invokeSetter(splitters, "setBorderPainter", noop)) {
                            lease.savedPainter = savedPainter;
                            lease.appliedPainter = noop;
                            lease.painterOwned = true;
                            changed = true;
                        } else if (!previouslyOwned) {
                            lease.painterOwned = false;
                            lease.savedPainter = null;
                            lease.appliedPainter = null;
                        }
                    }
                }
            }

            if (lease != null && !lease.borderOwned && !lease.painterOwned) {
                sharedLeases.remove(splitters);
            }

            if (changed) {
                try {
                    splitters.revalidate();
                    splitters.repaint();
                } catch (Throwable t) {
                    log("revalidate/repaint failed: " + t);
                }
            }
        }

        private void restoreShared(JComponent splitters) {
            SharedLease lease = sharedLeases.remove(splitters);
            if (lease != null) restoreSharedLease(lease);
        }

        private void restoreSharedLease(SharedLease lease) {
            JComponent splitters = lease.splitters;
            boolean changed = false;
            if (lease.borderOwned) {
                if (splitters.getBorder() == null) {
                    try {
                        splitters.setBorder(lease.savedBorder);
                        changed = true;
                    } catch (Throwable t) {
                        log("border restore failed: " + t);
                    }
                }
                lease.borderOwned = false;
                lease.savedBorder = null;
            }
            if (lease.painterOwned) {
                boolean hasGetter = findCompatibleMethod(splitters, "getBorderPainter", 0) != null;
                boolean hasSetter = findCompatibleMethod(splitters, "setBorderPainter", 1) != null;
                Object current = hasGetter ? invokeGetter(splitters, "getBorderPainter") : null;
                if (hasGetter && hasSetter && current == lease.appliedPainter) {
                    if (invokeSetter(splitters, "setBorderPainter", lease.savedPainter)) {
                        changed = true;
                    }
                }
                lease.painterOwned = false;
                lease.savedPainter = null;
                lease.appliedPainter = null;
            }
            if (changed) {
                try {
                    splitters.revalidate();
                    splitters.repaint();
                } catch (Throwable t) {
                    log("revalidate/repaint failed: " + t);
                }
            }
        }

        private void applyTabs(JComponent tabs) {
            TabsLease lease = tabsLeases.get(tabs);
            boolean changed = false;

            Border currentBorder = tabs.getBorder();
            if (lease != null && lease.borderOwned) {
                if (currentBorder == null) {
                    // Our written value; keep ownership.
                } else if (currentBorder == lease.savedBorder) {
                    tabs.setBorder(null);
                    changed = true;
                } else {
                    lease.savedBorder = currentBorder;
                    tabs.setBorder(null);
                    changed = true;
                }
            } else if (currentBorder != null) {
                if (lease == null) {
                    lease = new TabsLease(tabs);
                    tabsLeases.put(tabs, lease);
                }
                Border saved = currentBorder;
                tabs.setBorder(null);
                lease.borderOwned = true;
                lease.savedBorder = saved;
                changed = true;
            }

            Boolean currentShow = getShowBorder(tabs);
            if (currentShow != null) {
                if (lease != null && lease.showBorderOwned) {
                    if (Boolean.FALSE.equals(currentShow)) {
                        // Our written value; keep ownership.
                    } else {
                        // External change; remember latest original and re-apply hidden border.
                        lease.savedShowBorder = currentShow;
                        if (setShowBorder(tabs, Boolean.FALSE)) changed = true;
                    }
                } else if (Boolean.TRUE.equals(currentShow)) {
                    if (lease == null) {
                        lease = new TabsLease(tabs);
                        tabsLeases.put(tabs, lease);
                    }
                    if (setShowBorder(tabs, Boolean.FALSE)) {
                        lease.showBorderOwned = true;
                        lease.savedShowBorder = Boolean.TRUE;
                        changed = true;
                    }
                }
            } else if (lease != null && lease.showBorderOwned) {
                // Getter disappeared; release record without touching the component.
                lease.showBorderOwned = false;
                lease.savedShowBorder = null;
            }

            if (lease != null && !lease.borderOwned && !lease.showBorderOwned) {
                tabsLeases.remove(tabs);
            }
            if (changed) {
                try {
                    tabs.revalidate();
                    tabs.repaint();
                } catch (Throwable t) {
                    log("revalidate/repaint failed: " + t);
                }
            }
        }

        private void restoreTabsLease(TabsLease lease) {
            JComponent tabs = lease.tabs;
            boolean changed = false;
            if (lease.borderOwned) {
                if (tabs.getBorder() == null) {
                    try {
                        tabs.setBorder(lease.savedBorder);
                        changed = true;
                    } catch (Throwable t) {
                        log("tabs border restore failed: " + t);
                    }
                }
                lease.borderOwned = false;
                lease.savedBorder = null;
            }
            if (lease.showBorderOwned) {
                Boolean currentShow = getShowBorder(tabs);
                if (Boolean.FALSE.equals(currentShow)) {
                    if (setShowBorder(tabs, lease.savedShowBorder)) changed = true;
                }
                lease.showBorderOwned = false;
                lease.savedShowBorder = null;
            }
            if (changed) {
                try {
                    tabs.revalidate();
                    tabs.repaint();
                } catch (Throwable t) {
                    log("revalidate/repaint failed: " + t);
                }
            }
        }

        private static Boolean getShowBorder(JComponent tabs) {
            Method method = findCompatibleMethod(tabs, "getShowBorder", 0);
            if (method == null) return null;
            try {
                Object value = method.invoke(tabs);
                return value instanceof Boolean ? (Boolean) value : null;
            } catch (Throwable t) {
                return null;
            }
        }

        private static boolean setShowBorder(JComponent tabs, Boolean value) {
            return invokeSetter(tabs, "setShowBorder", value);
        }

        private static Method findCompatibleMethod(Object target, String namePrefix, int parameterCount) {
            if (target == null) return null;
            for (Method method : target.getClass().getMethods()) {
                if (!matchesMethodName(method.getName(), namePrefix)) continue;
                if (method.getParameterCount() != parameterCount) continue;
                try {
                    method.setAccessible(true);
                } catch (Throwable ignored) {
                    // Invocation may still succeed for public methods.
                }
                return method;
            }
            return null;
        }

        private static boolean matchesMethodName(String name, String prefix) {
            return name.equals(prefix) || name.startsWith(prefix + "$") || name.startsWith(prefix);
        }

        private static Object invokeGetter(Object target, String namePrefix) {
            Method method = findCompatibleMethod(target, namePrefix, 0);
            if (method == null) return null;
            try {
                return method.invoke(target);
            } catch (Throwable t) {
                return null;
            }
        }

        private static boolean invokeSetter(Object target, String namePrefix, Object argument) {
            if (target == null) return false;
            for (Method method : target.getClass().getMethods()) {
                if (!matchesMethodName(method.getName(), namePrefix)) continue;
                if (method.getParameterCount() != 1) continue;
                try {
                    method.setAccessible(true);
                    method.invoke(target, argument);
                    return true;
                } catch (Throwable ignored) {
                    // Try the next overload candidate.
                }
            }
            return false;
        }

        private static boolean isNoopBorderPainter(Object painter) {
            return painter != null && painter.getClass().getName().endsWith("DefaultBorderPainter");
        }

        static Object createPlatformNoopBorderPainter() {
            try {
                Class<?> cls = Class.forName("com.intellij.ui.DefaultBorderPainter");
                return cls.getDeclaredConstructor().newInstance();
            } catch (Throwable ignored) {
                // Fall back to a dynamic no-op BorderPainter.
            }
            try {
                Class<?> iface = Class.forName("com.intellij.ui.BorderPainter");
                return java.lang.reflect.Proxy.newProxyInstance(
                        iface.getClassLoader(),
                        new Class<?>[]{iface},
                        (proxy, method, args) -> {
                            if ("isPaintingOrigin".equals(method.getName())) return Boolean.FALSE;
                            return null;
                        });
            } catch (Throwable ignored) {
                return null;
            }
        }

        private void log(String message) {
            if (log != null) log.accept(message);
        }
    }

    /**
     * One-shot watcher for the fixed replaceContent container of an OpenCode KetraTerm tab.
     *
     * Installs one direct componentAdded listener (and checks already-mounted children in the same
     * EDT turn), identifies the real KetraTerm pane by the fixed parent chain + paneForComponent
     * ownership + EAST JBScrollBar slot, hides that scrollbar in place before the pane first lays
     * out, then removes the listener. No recursive tree sweep or long-lived fallback is used.
     */
    static final class EmbeddedScrollbarHandler {
        private static final int NOT_PANE = 0;
        private static final int CONFIGURED = 1;
        private static final int MISMATCH = 2;

        private final Object terminalService;
        private final Component container;
        private final Object content;
        private final String initialContentTitle;
        private final Consumer<String> log;
        private ContainerListener listener;
        private Disposable projectRegistration;
        private boolean listening;
        private boolean resolved;
        private boolean released;
        private Component mountedPane;
        private Component targetScrollbar;

        EmbeddedScrollbarHandler(Object terminalService, Component container, Consumer<String> log) {
            this(terminalService, container, null, log);
        }

        EmbeddedScrollbarHandler(Object terminalService, Component container, Object content, Consumer<String> log) {
            this.terminalService = terminalService;
            this.container = container;
            this.content = content;
            this.initialContentTitle = content == null ? null : stringOrNull(invokeZeroArg(content, "getDisplayName"));
            this.log = log;
        }

        synchronized boolean start(Disposable projectParent) {
            if (resolved || released) return resolved;
            if (projectParent != null && projectRegistration == null) {
                try {
                    Disposable registration = new Disposable() {
                        @Override
                        public void dispose() {
                            onProjectDisposed();
                        }
                    };
                    Disposer.register(projectParent, registration);
                    projectRegistration = registration;
                } catch (Throwable t) {
                    projectRegistration = null;
                    log("project dispose registration failed: " + t);
                }
            }
            if (listening) return false;
            if (!(container instanceof Container)) {
                log("container is not a Swing Container; scrollbar watcher released");
                released = true;
                return false;
            }
            final Container fixedContainer = (Container) container;
            ContainerListener added = new ContainerAdapter() {
                @Override
                public void componentAdded(ContainerEvent e) {
                    if (e.getContainer() != fixedContainer) return;
                    Component child = e.getChild();
                    if (child == null || child.getParent() != fixedContainer) return;
                    onDirectChildAdded(child);
                }
            };
            listener = added;
            listening = true;
            try {
                fixedContainer.addContainerListener(added);
            } catch (Throwable t) {
                listening = false;
                listener = null;
                released = true;
                log("could not install container listener: " + t);
                return false;
            }
            // Check already-mounted direct children after the listener is armed (same EDT turn).
            try {
                Component[] children = fixedContainer.getComponents();
                for (Component child : children) {
                    if (child == null || child.getParent() != fixedContainer) continue;
                    int state = tryConfigure(child);
                    if (state == CONFIGURED) break;
                    if (state == MISMATCH) {
                        releaseFailedClosed("existing child is a structurally incompatible pane");
                        break;
                    }
                    // NOT_PANE: startup placeholder is not completion; keep waiting.
                }
            } catch (Throwable t) {
                log("existing-mount check failed: " + t);
            }
            return resolved;
        }

        private synchronized void onDirectChildAdded(Component child) {
            if (resolved || released) {
                removeListener();
                return;
            }
            int state = tryConfigure(child);
            if (state == CONFIGURED) return;
            if (state == NOT_PANE) {
                // The fixed container also hosts startup/failure placeholder views. A late
                // starting placeholder must not abort the one-shot watcher; only a host-state
                // change known to signal startup failure (content title rewritten by
                // showStartupFailure) releases it. When that model signal is unavailable, keep
                // waiting until close/detach/project dispose rather than risking a false release.
                if (hostTitleChanged()) {
                    releaseFailedClosed("added non-pane content after host moved to failure title");
                } else {
                    log("added startup placeholder is not completion; keep waiting for real pane");
                }
            } else {
                releaseFailedClosed("added pane did not match fixed parent-chain/ownership/EAST slot");
            }
        }

        private boolean hostTitleChanged() {
            if (content == null || initialContentTitle == null) return false;
            String current = stringOrNull(invokeZeroArg(content, "getDisplayName"));
            return current != null && !initialContentTitle.equals(current);
        }

        private static String stringOrNull(Object value) {
            return value instanceof String ? (String) value : null;
        }

        private int tryConfigure(Component child) {
            Object pane = findPaneForComponent(terminalService, child);
            if (pane == null) return NOT_PANE;
            if (!isSessionPane(pane, child)) {
                log("paneForComponent returned a pane not owned by this container/chain");
                return MISMATCH;
            }
            if (!(child instanceof Container)) {
                log("pane component is not a Container");
                return MISMATCH;
            }
            Container paneComponent = (Container) child;
            if (!(paneComponent.getLayout() instanceof BorderLayout)) {
                log("pane component layout is not BorderLayout");
                return MISMATCH;
            }
            Component east = ((BorderLayout) paneComponent.getLayout())
                    .getLayoutComponent(BorderLayout.EAST);
            if (east == null || !isJbScrollBar(east) || east.getParent() != paneComponent) {
                log("pane EAST slot is not the expected JBScrollBar: "
                        + (east == null ? "null" : east.getClass().getName()));
                return MISMATCH;
            }
            try {
                // Structural removal: SwingScrollbarAdapter.publish() unconditionally calls
                // scrollbar.setVisible(true) on every viewport publish, which would otherwise
                // re-occupy the EAST 14px slot after a one-shot isVisible=false. Removing the
                // scrollbar keeps it out of BorderLayout regardless of later visibility writes,
                // matching the old v6 parent.remove(component) behaviour.
                paneComponent.remove(east);
                east.setVisible(false);
            } catch (Throwable t) {
                log("could not remove EAST scrollbar: " + t);
                return MISMATCH;
            }
            if (east.getParent() != null) {
                log("EAST scrollbar still attached after removal");
                return MISMATCH;
            }
            mountedPane = child;
            // Kept for diagnostics/model assertions only; the component is detached from the tree.
            targetScrollbar = east;
            resolved = true;
            removeListener();
            listening = false;
            closeProjectRegistration();
            try {
                child.revalidate();
                child.repaint();
            } catch (Throwable ignored) {
                // Best effort.
            }
            log("removed KetraTerm EAST scrollbar before first visible layout");
            return CONFIGURED;
        }

        private boolean isSessionPane(Object pane, Component child) {
            Object paneComponent = invokeZeroArg(pane, "getComponent");
            if (paneComponent != child) return false;
            if (child.getParent() != container) return false;
            if (!SwingUtilities.isDescendingFrom(child, container)) return false;
            Object tab = invokeZeroArg(pane, "getTab");
            if (tab == null) return false;
            Object session = invokeZeroArg(tab, "getSession");
            return session != null;
        }

        private static boolean isJbScrollBar(Component component) {
            return component != null && component.getClass().getName().endsWith("JBScrollBar");
        }

        private void releaseFailedClosed(String reason) {
            log(reason + "; one-shot watcher stopped without fallback");
            removeListener();
            listening = false;
            released = true;
            closeProjectRegistration();
        }

        private void onProjectDisposed() {
            synchronized (this) {
                if (resolved || released) return;
                released = true;
                removeListener();
                listening = false;
            }
        }

        synchronized void release() {
            if (released) return;
            released = true;
            removeListener();
            listening = false;
            closeProjectRegistration();
        }

        private void removeListener() {
            ContainerListener current = listener;
            listener = null;
            if (current != null && container instanceof Container) {
                try {
                    ((Container) container).removeContainerListener(current);
                } catch (Throwable ignored) {
                    // Component may already be disposed.
                }
            }
        }

        private void closeProjectRegistration() {
            Disposable registration = projectRegistration;
            projectRegistration = null;
            if (registration != null) {
                try {
                    if (!Disposer.isDisposed(registration)) Disposer.dispose(registration);
                } catch (Throwable ignored) {
                    // Project may already be disposing.
                }
            }
        }

        synchronized boolean isListening() {
            return listening;
        }

        synchronized boolean isResolved() {
            return resolved;
        }

        synchronized boolean isReleased() {
            return released;
        }

        synchronized Component getMountedPane() {
            return mountedPane;
        }

        synchronized Component getTargetScrollbar() {
            return targetScrollbar;
        }

        private void log(String message) {
            if (log != null) log.accept(message);
        }

        private static Object findPaneForComponent(Object terminalService, Component component) {
            if (terminalService == null || component == null) return null;
            try {
                for (Method method : terminalService.getClass().getMethods()) {
                    String name = method.getName();
                    if (!name.startsWith("paneForComponent")) continue;
                    if (method.getParameterCount() != 1) continue;
                    if (method.getParameterTypes()[0] != Component.class) continue;
                    try {
                        method.setAccessible(true);
                        Object pane = method.invoke(terminalService, component);
                        if (pane != null) return pane;
                    } catch (Throwable ignored) {
                        // Try the next candidate.
                    }
                }
            } catch (Throwable ignored) {
                // Fail closed.
            }
            return null;
        }

        private static Object invokeZeroArg(Object target, String methodName) {
            if (target == null) return null;
            try {
                for (Method method : target.getClass().getMethods()) {
                    if (!method.getName().equals(methodName)) continue;
                    if (method.getParameterCount() != 0) continue;
                    try {
                        method.setAccessible(true);
                        return method.invoke(target);
                    } catch (Throwable ignored) {
                        // Try the next candidate.
                    }
                }
            } catch (Throwable ignored) {
                // Fail closed.
            }
            return null;
        }
    }
}
