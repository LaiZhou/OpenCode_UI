package ai.opencode.ide.jetbrains.ketraterm;

import ai.opencode.ide.jetbrains.OpenCodeService;
import com.intellij.ide.plugins.IdeaPluginDescriptor;
import com.intellij.ide.plugins.PluginManagerCore;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.extensions.PluginId;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectCloseListener;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowAnchor;
import com.intellij.openapi.wm.ToolWindowManager;
import com.intellij.openapi.wm.ex.ToolWindowManagerEx;
import com.intellij.openapi.wm.ex.ToolWindowManagerListener;
import com.intellij.openapi.wm.ex.ToolWindowManagerListener.ToolWindowManagerEventType;
import com.intellij.ui.content.Content;
import com.intellij.ui.content.ContentManager;
import com.intellij.ui.content.ContentManagerEvent;
import com.intellij.ui.content.ContentManagerListener;
import com.intellij.util.messages.MessageBusConnection;

import javax.swing.SwingUtilities;
import java.awt.Component;
import java.awt.Window;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.ComponentListener;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs the OpenCode TUI inside the KetraTerm IntelliJ plugin's embedded terminal tool window.
 *
 * The KetraTerm API is accessed reflectively so the OpenCode UI plugin still works when
 * KetraTerm is not installed (falling back to the original embedded terminal path).
 */
public final class KetraTermBridge {
    private static final Logger LOG = Logger.getInstance(KetraTermBridge.class);
    private static final String TOOL_WINDOW_ID = "KetraTerm";
    private static final String SERVICE_CLASS = "io.github.ketraterm.intellij.services.KetraTermProjectTerminalService";
    private static final String PROFILE_CLASS = "io.github.ketraterm.workspace.TerminalProfile";
    private static final String PROFILE_KIND_CLASS = "io.github.ketraterm.workspace.TerminalProfileKind";
    private static final String SHELL_ENV_CLASS = "io.github.ketraterm.workspace.TerminalShellEnvironment";
    private static final String STARTUP_COMMAND_CLASS = "io.github.ketraterm.session.TerminalStartupCommand";
    private static final String VERSION_ERROR = "KetraTerm 0.4+ (Kitty graphics) is required";
    private static final String OPENCODE_TOOL_WINDOW_ID = "OpenCode";
    /** Weights above this are stretch leftovers from a maximized session, not user-chosen sizes. */
    private static final float MAX_SANE_WEIGHT = 0.7f;
    private static final float FALLBACK_KETRA_TERM_WEIGHT = 0.33f;

    private static final Map<OpenCodeService, Session> SESSIONS = new ConcurrentHashMap<>();
    private static final Map<Project, MessageBusConnection> LAYOUT_CONNECTIONS = new ConcurrentHashMap<>();
    private static final Map<ToolWindow, Component> HIDDEN_HEADERS = new ConcurrentHashMap<>();
    private static final Map<ToolWindow, Map<Component, javax.swing.border.Border>> PATH_BORDERS = new ConcurrentHashMap<>();
    private static final Map<ToolWindow, List<DetachedScrollbar>> HIDDEN_SCROLLBARS = new ConcurrentHashMap<>();

    private static final class DetachedScrollbar {
        final Component scrollbar;
        final java.awt.Container parent;

        DetachedScrollbar(Component scrollbar, java.awt.Container parent) {
            this.scrollbar = scrollbar;
            this.parent = parent;
        }
    }
    private static final Map<Project, Window> FRAME_WINDOWS = new ConcurrentHashMap<>();
    private static final Map<Project, ComponentListener> FRAME_LISTENERS = new ConcurrentHashMap<>();
    private static final Map<Project, javax.swing.Timer> RESIZE_TIMERS = new ConcurrentHashMap<>();
    private static Integer savedSplitterMinSize;
    private static volatile boolean splitterMinOverridden = false;
    private static volatile boolean restoringLayout = false;
    private static volatile boolean maximizingLayout = false;
    private static volatile boolean fullscreenSession = false;
    private static final Map<Project, javax.swing.Timer> REMAXIMIZE_TIMERS = new ConcurrentHashMap<>();
    private static final Map<ToolWindow, Float> SAVED_WEIGHTS = new ConcurrentHashMap<>();

    private KetraTermBridge() {}

    private static final class Session {
        final OpenCodeService service;
        final Project project;
        final Object terminalService;
        final ToolWindow toolWindow;
        final Content content;
        final ContentManagerListener closeListener;
        volatile boolean closing;
        volatile boolean detached;

        Session(OpenCodeService service, Project project, Object terminalService, ToolWindow toolWindow,
                Content content, ContentManagerListener closeListener) {
            this.service = service;
            this.project = project;
            this.terminalService = terminalService;
            this.toolWindow = toolWindow;
            this.content = content;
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

    /** True when KetraTerm is installed, the tool window exists, and the startup-command API is available. */
    public static boolean shouldUseKetraTerm(Project project) {
        if (project == null || project.isDisposed()) return false;
        if (System.getenv("OPENCODE_UI_DISABLE_KETRATERM") != null) return false;
        try {
            ToolWindow tw = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID);
            if (tw == null) return false;
            Class<?> serviceClass = ketraClass(SERVICE_CLASS);
            Object service = project.getService(serviceClass);
            if (service == null) return false;
            // Require the 1.0.x profile + startup-command API (KetraTerm 0.4+ carries Kitty graphics).
            Class<?> profileClass = ketraClass(PROFILE_CLASS);
            Class<?> startupClass = ketraClass(STARTUP_COMMAND_CLASS);
            serviceClass.getMethod("openProfileTab", ToolWindow.class, profileClass);
            ketraClass(SHELL_ENV_CLASS);
            ketraClass(PROFILE_KIND_CLASS);
            startupClass.getConstructor(String.class);
            return true;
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

    /**
     * Open a KetraTerm tab with a one-line startup command that starts/attaches the OpenCode TUI.
     * Returns false if KetraTerm could not be invoked so the caller can fall back to the built-in terminal.
     */
    public static boolean open(OpenCodeService service, Project project, int port, String opencodeCommand,
                               String customBasePath) {
        if (service == null || project == null || project.isDisposed() || opencodeCommand == null) return false;
        close(service);
        try {
            ToolWindow tw = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID);
            if (tw == null) return false;
            Class<?> serviceClass = ketraClass(SERVICE_CLASS);
            Object terminalService = project.getService(serviceClass);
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

            Class<?> profileClass = ketraClass(PROFILE_CLASS);
            Class<?> kindClass = ketraClass(PROFILE_KIND_CLASS);
            Class<?> shellEnvClass = ketraClass(SHELL_ENV_CLASS);
            Class<?> startupClass = ketraClass(STARTUP_COMMAND_CLASS);

            Object kind = kindClass.getMethod("valueOf", String.class).invoke(null, "ZSH");
            Object shellEnvCompanion = shellEnvClass.getField("Companion").get(null);
            Object emptyShellEnv = shellEnvCompanion.getClass().getMethod("getEmpty").invoke(shellEnvCompanion);
            Object startup = startupClass.getConstructor(String.class).newInstance("export OPENTUI_IMAGE_PROTOCOL=kitty; " + opencodeCommand);
            Object profile = profileClass
                    .getConstructor(String.class, String.class, List.class, Map.class, Path.class,
                            kindClass, shellEnvClass, startupClass)
                    .newInstance("opencode-" + port, "OpenCode", command, environment, wd, kind, emptyShellEnv, startup);

            clearSavedKetraTermTabs(project);
            clearExistingKetraTermTabs(tw);
            Method openProfileTab = serviceClass.getMethod("openProfileTab", ToolWindow.class, profileClass);
            Object result = null;
            try {
                result = openProfileTab.invoke(terminalService, tw, profile);
            } catch (Throwable openError) {
                LOG.debug("[OpenCode] openProfileTab before show failed: " + openError.getMessage());
            }
            if (!(result instanceof Content)) {
                tw.show();
                result = openProfileTab.invoke(terminalService, tw, profile);
            } else {
                tw.show();
            }
            if (!(result instanceof Content)) return false;
            Content content = (Content) result;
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
                        if (!session.project.isDisposed()) {
                            try {
                                session.service.onTerminalDisposed();
                            } catch (Exception e) {
                                LOG.warn("[OpenCode] Error handling KetraTerm tab close", e);
                            }
                        }
                    });
                }
            };
            Session session = new Session(service, project, terminalService, tw, content, listener);
            holder[0] = session;
            SESSIONS.put(service, session);
            manager.addContentManagerListener(listener);
            manager.setSelectedContent(content);

            installLayoutListener(project);
            LOG.info("[OpenCode] Opened KetraTerm tab for port " + port);
            ApplicationManager.getApplication().invokeLater(() -> {
                if (!project.isDisposed()) {
                    try {
                        maximizeKetraTerm(project, tw, content);
                    } catch (Exception e) {
                        LOG.warn("[OpenCode] Could not maximize KetraTerm", e);
                    }
                }
            });
            scheduleRemaximize(project, tw, content, 400);
            scheduleRemaximize(project, tw, content, 1200);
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

    /** Focus the existing KetraTerm tab and maximize KetraTerm while hiding other tool windows. */
    public static boolean focus(OpenCodeService service) {
        Session session = SESSIONS.get(service);
        if (session == null || !isContentOpen(session)) return false;
        try {
            ToolWindow tw = session.toolWindow;
            tw.show();
            tw.getContentManager().setSelectedContent(session.content);
            maximizeKetraTerm(session.project, tw, session.content);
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
            Object pane = findPane(session.terminalService, session.content.getComponent());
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
            ContentManager manager = session.toolWindow.getContentManager();
            if (manager.getIndexOfContent(session.content) >= 0) {
                manager.removeContent(session.content, true);
            }
        } catch (Exception e) {
            LOG.warn("[OpenCode] Could not close KetraTerm tab", e);
        }
        restoreKetraTermLayout(session.project);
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
        restoreKetraTermLayout(session.project);
        javax.swing.Timer resizeTimer = RESIZE_TIMERS.remove(session.project);
        if (resizeTimer != null) {
            try {
                resizeTimer.stop();
            } catch (Exception ignored) {
                // Best effort.
            }
        }
        Window frame = FRAME_WINDOWS.remove(session.project);
        ComponentListener frameListener = FRAME_LISTENERS.remove(session.project);
        if (frame != null && frameListener != null) {
            try {
                frame.removeComponentListener(frameListener);
            } catch (Exception ignored) {
                // Best effort.
            }
        }
        MessageBusConnection connection = LAYOUT_CONNECTIONS.remove(session.project);
        if (connection != null) {
            try {
                connection.disconnect();
            } catch (Exception ignored) {
                // Best effort.
            }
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

    private static void scheduleRemaximize(Project project, ToolWindow tw, Content content, int delayMs) {
        try {
            javax.swing.Timer timer = new javax.swing.Timer(delayMs, event -> {
                try {
                    if (project.isDisposed()) return;
                    if (tw.getContentManager().getIndexOfContent(content) < 0) return;
                    if (!tw.isVisible()) return;
                    ToolWindowManagerEx manager = ToolWindowManagerEx.Companion.getInstanceEx(project);
                    if (!manager.isMaximized(tw)) {
                        maximizeKetraTerm(project, tw, content);
                    } else {
                        hideKetraTermHeader(tw);
                        removeIslandPadding(tw);
                        hideTerminalScrollbars(tw);
                    }
                } catch (Throwable ignored) {
                    // Best effort layout adjustment.
                }
            });
            timer.setRepeats(false);
            timer.start();
        } catch (Throwable ignored) {
            // Best effort.
        }
    }

    private static void installLayoutListener(Project project) {
        try {
            LAYOUT_CONNECTIONS.computeIfAbsent(project, p -> {
                try {
                    MessageBusConnection connection = p.getMessageBus().connect();
                    connection.subscribe(ToolWindowManagerListener.TOPIC, new ToolWindowManagerListener() {
                        @Override
                        public void stateChanged(ToolWindowManager manager, ToolWindow toolWindow, ToolWindowManagerEventType changeType) {
                            handleLayoutStateChanged(p, toolWindow, changeType);
                        }

                        @Override
                        public void stateChanged(ToolWindowManager manager, ToolWindowManagerEventType changeType) {
                            handleLayoutStateChanged(p, null, changeType);
                        }

                        @Override
                        public void stateChanged(ToolWindowManager manager) {
                            handleLayoutStateChanged(p, null, null);
                        }
                    });
                    connection.subscribe(ProjectCloseListener.TOPIC, new ProjectCloseListener() {
                        @Override
                        public void projectClosingBeforeSave(Project project) {
                            fullscreenSession = false;
                            restoreKetraTermLayout(project);
                        }

                        @Override
                        public void projectClosing(Project project) {
                            fullscreenSession = false;
                            restoreKetraTermLayout(project);
                        }
                    });
                    return connection;
                } catch (Throwable t) {
                    LOG.debug("[OpenCode] Could not install KetraTerm layout listener: " + t.getMessage());
                    return null;
                }
            });
        } catch (Throwable ignored) {
            // Best effort.
        }
    }

    /**
     * Keeps KetraTerm's fullscreen layout from trapping the other tool windows: while KetraTerm is
     * maximized the bottom tool window occupies the whole tool-window pane and collapses the
     * editor/side area to zero height, so a tool window activated from a side stripe would be
     * added at zero height and stay invisible. Leave the fullscreen layout before such a window
     * is shown and whenever KetraTerm itself is no longer visible.
     */
    private static void handleLayoutStateChanged(Project project, ToolWindow changedWindow, ToolWindowManagerEventType changeType) {
        if (restoringLayout || maximizingLayout || project == null || project.isDisposed()) return;
        try {
            ToolWindow kt = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID);
            if (kt == null) {
                if (splitterMinOverridden || fullscreenSession) {
                    fullscreenSession = false;
                    restoreKetraTermLayout(project);
                }
                return;
            }
            ToolWindowManagerEx manager = ToolWindowManagerEx.Companion.getInstanceEx(project);
            boolean ketraTermMaximized = manager.isMaximized(kt);
            boolean ketraTermVisible = kt.isVisible();
            String changedId = changedWindow == null ? null : changedWindow.getId();
            boolean changedIsKetraTerm = TOOL_WINDOW_ID.equals(changedId);
            if (changedIsKetraTerm && !ketraTermVisible) {
                // The user closed KetraTerm itself; stop treating the session as fullscreen.
                fullscreenSession = false;
            }
            boolean inFullscreenSession = fullscreenSession || splitterMinOverridden || ketraTermMaximized;
            // The OpenCode tool window is a headless trigger (it hides itself and focuses KetraTerm),
            // so it must not kick KetraTerm out of fullscreen.
            boolean anotherWindowOpened = changedWindow != null && !changedIsKetraTerm
                    && !OPENCODE_TOOL_WINDOW_ID.equals(changedId)
                    && (changeType == ToolWindowManagerEventType.ActivateToolWindow
                            || changeType == ToolWindowManagerEventType.ShowToolWindow);
            boolean otherWindowHidden = changedWindow != null && !changedIsKetraTerm
                    && changeType == ToolWindowManagerEventType.HideToolWindow;
            if (anotherWindowOpened && inFullscreenSession) {
                accommodateOpenedWindow(project, changedWindow, kt, manager);
            } else if (changedIsKetraTerm && ketraTermVisible && fullscreenSession && !ketraTermMaximized) {
                // KetraTerm was brought back manually while a fullscreen session is still active.
                remaximizeKetraTerm(project);
            } else if (otherWindowHidden && inFullscreenSession) {
                restoreKetraTermWeight(kt);
                if (!ketraTermMaximized) {
                    remaximizeKetraTerm(project);
                } else {
                    // A window that shared KetraTerm's stripe was closed: re-fill the stripe.
                    stretchMaximizedWindow(project, kt);
                }
            } else if (inFullscreenSession && !ketraTermVisible) {
                fullscreenSession = false;
                restoreKetraTermLayout(project);
            }
        } catch (Throwable ignored) {
            // Best effort.
        }
    }

    /**
     * Makes room for a tool window opened while KetraTerm is fullscreen without hiding KetraTerm:
     * LEFT/RIGHT windows live in the editor-area splitter, so KetraTerm is softly un-maximized
     * (it stays visible at the bottom); TOP/BOTTOM windows share KetraTerm's stripe, which is
     * re-stretched to full height so the new window simply squeezes in next to KetraTerm.
     */
    private static void accommodateOpenedWindow(Project project, ToolWindow opened, ToolWindow ketraTerm, ToolWindowManagerEx manager) {
        if (opened == null || ketraTerm == null || manager == null) return;
        try {
            Object type = null;
            try {
                type = opened.getClass().getMethod("getType").invoke(opened);
            } catch (Throwable ignored) {
                // Type API may be internal; treat as docked.
            }
            if (type != null && !String.valueOf(type).contains("DOCKED")) return;
            if (!manager.isMaximized(ketraTerm)) return;
            ToolWindowAnchor anchor = opened.getAnchor();
            boolean sharesKetraTermStripe = anchor == ToolWindowAnchor.TOP || anchor == ToolWindowAnchor.BOTTOM;
            if (sharesKetraTermStripe) {
                stretchMaximizedWindow(project, ketraTerm);
            } else {
                manager.setMaximized(ketraTerm, false);
                // The pane-level "pre-maximize" proportion can itself be a stretch leftover when
                // KetraTerm was maximized while already stretched; re-apply the remembered weight
                // so the opened tool window gets its normal size instead of a sliver.
                resizeKetraTermToWeight(ketraTerm, manager);
                validateToolWindowPanes(project);
            }
        } catch (Throwable ignored) {
            // Best effort.
        }
    }

    /**
     * Returns to the KetraTerm fullscreen layout after the tool window that replaced it is closed,
     * as long as no other tool window is visible.
     */
    private static void remaximizeKetraTerm(final Project project) {
        if (project == null || project.isDisposed() || maximizingLayout || restoringLayout) return;
        try {
            javax.swing.Timer timer = REMAXIMIZE_TIMERS.computeIfAbsent(project, k -> {
                javax.swing.Timer t = new javax.swing.Timer(150, event -> {
                    try {
                        if (project.isDisposed() || maximizingLayout || restoringLayout) return;
                        ToolWindow kt = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID);
                        if (kt == null || !fullscreenSession) return;
                        ToolWindowManagerEx manager = ToolWindowManagerEx.Companion.getInstanceEx(project);
                        if (manager.isMaximized(kt)) {
                            stretchMaximizedWindow(project, kt);
                            return;
                        }
                        for (ToolWindow other : manager.getToolWindows()) {
                            String id = other == null ? null : other.getId();
                            if (id == null || TOOL_WINDOW_ID.equals(id) || OPENCODE_TOOL_WINDOW_ID.equals(id)) continue;
                            if (other.isVisible()) return;
                        }
                        ContentManager contentManager = kt.getContentManager();
                        Content content = contentManager != null ? contentManager.getSelectedContent() : null;
                        if (content == null) return;
                        maximizeKetraTerm(project, kt, content);
                    } catch (Throwable ignored) {
                        // Best effort.
                    }
                });
                t.setRepeats(false);
                return t;
            });
            timer.restart();
        } catch (Throwable ignored) {
            // Best effort.
        }
    }

    /** Remembers the pre-maximize weight so leaving fullscreen restores the editor proportion. */
    private static void rememberKetraTermWeight(ToolWindow ketraTerm) {
        if (ketraTerm == null) return;
        try {
            Object info = ketraTerm.getClass().getMethod("getWindowInfo").invoke(ketraTerm);
            Object raw = info.getClass().getMethod("getWeight").invoke(info);
            if (raw instanceof Float) {
                float weight = (Float) raw;
                if (weight > 0.05f && weight <= MAX_SANE_WEIGHT) {
                    SAVED_WEIGHTS.put(ketraTerm, weight);
                } else if (!SAVED_WEIGHTS.containsKey(ketraTerm)) {
                    // Already-polluted weight (stretch leftover): fall back to a sane docked size.
                    SAVED_WEIGHTS.put(ketraTerm, FALLBACK_KETRA_TERM_WEIGHT);
                }
            }
        } catch (Throwable ignored) {
            // Best effort.
        }
    }

    /**
     * Sizes KetraTerm back to its remembered weight fraction of the frame after a soft un-maximize,
     * because ToolWindowPane.setMaximized(false) can only restore the (possibly stale) stretched size.
     */
    private static void resizeKetraTermToWeight(ToolWindow ketraTerm, ToolWindowManagerEx manager) {
        if (ketraTerm == null || manager == null) return;
        try {
            restoreKetraTermWeight(ketraTerm);
            Object info = ketraTerm.getClass().getMethod("getWindowInfo").invoke(ketraTerm);
            Object raw = info.getClass().getMethod("getWeight").invoke(info);
            if (!(raw instanceof Float)) return;
            float weight = (Float) raw;
            Component component = ketraTerm.getComponent();
            if (component == null) return;
            java.awt.Window window = javax.swing.SwingUtilities.getWindowAncestor(component);
            if (!(window instanceof javax.swing.RootPaneContainer)) return;
            java.awt.Container rootPane = ((javax.swing.RootPaneContainer) window).getRootPane();
            int total = rootPane != null ? rootPane.getHeight() : 0;
            int current = component.getHeight();
            if (total <= 0 || current <= 0) return;
            int target = Math.round(total * weight);
            int delta = target - current;
            if (delta == 0) return;
            Method stretch = null;
            for (Method method : manager.getClass().getMethods()) {
                if ("stretchHeight$intellij_platform_ide_impl".equals(method.getName()) && method.getParameterCount() == 2) {
                    stretch = method;
                    break;
                }
            }
            if (stretch != null) {
                stretch.invoke(manager, ketraTerm, delta);
                LOG.info("[OpenCode] KetraTerm resized by " + delta + " to weight " + weight);
            }
        } catch (Throwable ignored) {
            // Best effort.
        }
    }

    private static void restoreKetraTermWeight(ToolWindow ketraTerm) {
        if (ketraTerm == null) return;
        Float saved = SAVED_WEIGHTS.get(ketraTerm);
        if (saved == null) return;
        try {
            Object info = ketraTerm.getClass().getMethod("getWindowInfo").invoke(ketraTerm);
            info.getClass().getMethod("setWeight", float.class).invoke(info, saved);
        } catch (Throwable ignored) {
            // Best effort.
        }
    }

    /**
     * ToolWindowPane.setMaximized stretches the window only up to the main splitter's minimum
     * size for the remaining editor pane (ide.mainSplitter.min.size, 30 by default), leaving a
     * narrow editor welcome strip visible next to a "maximized" tool window. Temporarily set
     * that minimum to 0 so stretch fills the whole editor area; restore it when leaving.
     */
    private static void overrideSplitterMinSize(Project project) {
        try {
            Object registryValue = registryMinSizeValue();
            if (registryValue == null) return;
            Method asInteger = registryValue.getClass().getMethod("asInteger");
            if (!splitterMinOverridden) {
                Object current = asInteger.invoke(registryValue);
                if (current instanceof Integer) savedSplitterMinSize = (Integer) current;
                splitterMinOverridden = true;
            }
            Object current = asInteger.invoke(registryValue);
            if (current instanceof Integer && ((Integer) current).intValue() == 0) {
                return;
            }
            registryValue.getClass().getMethod("setValue", int.class).invoke(registryValue, 0);
            setPanesSplitterMinSize(project, 0);
            LOG.info("[OpenCode] main splitter min size set to 0 (was " + savedSplitterMinSize + ")");
        } catch (Throwable t) {
            LOG.debug("[OpenCode] Could not override main splitter min size: " + t.getMessage());
        }
    }

    private static void restoreSplitterMinSize(Project project) {
        if (!splitterMinOverridden) return;
        splitterMinOverridden = false;
        try {
            Object registryValue = registryMinSizeValue();
            if (registryValue != null && savedSplitterMinSize != null) {
                registryValue.getClass().getMethod("setValue", int.class)
                        .invoke(registryValue, savedSplitterMinSize);
                int scaled = savedSplitterMinSize;
                try {
                    Class<?> jbui = Class.forName("com.intellij.util.ui.JBUIScale");
                    Object result = jbui.getMethod("scale", int.class).invoke(null, savedSplitterMinSize);
                    if (result instanceof Integer) scaled = (Integer) result;
                } catch (Throwable ignored) {
                    // Use saved value as-is.
                }
                setPanesSplitterMinSize(project, scaled);
                LOG.info("[OpenCode] main splitter min size restored to " + savedSplitterMinSize);
            }
        } catch (Throwable t) {
            LOG.debug("[OpenCode] Could not restore main splitter min size: " + t.getMessage());
        }
    }

    private static void setPanesSplitterMinSize(Project project, int minSize) {
        if (project == null || project.isDisposed()) return;
        try {
            ToolWindowManagerEx manager = ToolWindowManagerEx.Companion.getInstanceEx(project);
            for (Object pane : toolWindowPanes(manager)) {
                for (String fieldName : new String[]{"verticalSplitter", "horizontalSplitter"}) {
                    try {
                        Field field = pane.getClass().getDeclaredField(fieldName);
                        field.setAccessible(true);
                        Object splitter = field.get(pane);
                        if (splitter != null) {
                            splitter.getClass().getMethod("setMinSize", int.class).invoke(splitter, minSize);
                        }
                    } catch (Throwable ignored) {
                        // Splitter field may differ.
                    }
                }
            }
        } catch (Throwable t) {
            LOG.debug("[OpenCode] Could not set pane splitter min size=" + minSize + ": " + t.getMessage());
        }
    }

    /**
     * ToolWindowManagerImpl exposes getToolWindowPanes$intellij_platform_ide_impl with two JVM
     * overloads that differ only by return type (LinkedHashMap and List). Class.getMethod() can
     * pick the List overload, so resolve the Map overload explicitly and accept either shape.
     */
    private static List<Object> toolWindowPanes(ToolWindowManagerEx manager) {
        List<Object> panes = new ArrayList<>();
        if (manager == null) return panes;
        try {
            Method mapGetter = null;
            Method fallbackGetter = null;
            for (Method method : manager.getClass().getMethods()) {
                if (!"getToolWindowPanes$intellij_platform_ide_impl".equals(method.getName())
                        || method.getParameterCount() != 0) {
                    continue;
                }
                if (Map.class.isAssignableFrom(method.getReturnType())) {
                    mapGetter = method;
                    break;
                }
                if (fallbackGetter == null) fallbackGetter = method;
            }
            Method getter = mapGetter != null ? mapGetter : fallbackGetter;
            if (getter == null) return panes;
            Object result = getter.invoke(manager);
            if (result instanceof Map) {
                for (Object pane : ((Map<?, ?>) result).values()) {
                    if (pane != null) panes.add(pane);
                }
            } else if (result instanceof Iterable) {
                for (Object pane : (Iterable<?>) result) {
                    if (pane != null) panes.add(pane);
                }
            }
        } catch (Throwable t) {
            LOG.debug("[OpenCode] Could not enumerate tool window panes: " + t.getMessage());
        }
        return panes;
    }

    private static Object registryMinSizeValue() throws Exception {
        Class<?> registry = Class.forName("com.intellij.openapi.util.registry.Registry");
        return registry.getMethod("get", String.class).invoke(null, "ide.mainSplitter.min.size");
    }

    /** Re-stretch KetraTerm when the PyCharm window is resized (e.g. macOS fullscreen toggle). */
    private static void installFrameResizeListener(Project project, ToolWindow tw) {
        try {
            if (FRAME_LISTENERS.containsKey(project)) return;
            Component content = tw.getComponent();
            if (content == null) return;
            Window frame = SwingUtilities.getWindowAncestor(content);
            if (frame == null) return;
            ComponentListener listener = new ComponentAdapter() {
                @Override
                public void componentResized(ComponentEvent e) {
                    if (!splitterMinOverridden) return;
                    javax.swing.Timer timer = RESIZE_TIMERS.computeIfAbsent(project, k -> {
                        javax.swing.Timer t = new javax.swing.Timer(180, ev -> {
                            try {
                                if (project.isDisposed() || !splitterMinOverridden) return;
                                ToolWindow kt = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID);
                                if (kt == null || !kt.isVisible()) return;
                                ToolWindowManagerEx manager = ToolWindowManagerEx.Companion.getInstanceEx(project);
                                overrideSplitterMinSize(project);
                                if (manager.isMaximized(kt)) {
                                    stretchMaximizedWindow(project, kt);
                                    LOG.debug("[OpenCode] KetraTerm re-stretched after window resize");
                                } else {
                                    manager.setMaximized(kt, true);
                                    LOG.info("[OpenCode] KetraTerm re-maximized after window resize");
                                }
                                hideKetraTermHeader(kt);
                                removeIslandPadding(kt);
                                hideTerminalScrollbars(kt);
                            } catch (Throwable ignored) {
                                // Best effort.
                            }
                        });
                        t.setRepeats(false);
                        return t;
                    });
                    timer.restart();
                }
            };
            frame.addComponentListener(listener);
            FRAME_WINDOWS.put(project, frame);
            FRAME_LISTENERS.put(project, listener);
        } catch (Throwable t) {
            LOG.debug("[OpenCode] Could not install frame resize listener: " + t.getMessage());
        }
    }

    /** Re-stretch an already maximized tool window without toggling maximize state (avoids layout flash). */
    private static void stretchMaximizedWindow(Project project, ToolWindow toolWindow) {
        if (project == null || project.isDisposed() || toolWindow == null) return;
        try {
            ToolWindowManagerEx manager = ToolWindowManagerEx.Companion.getInstanceEx(project);
            for (Object pane : toolWindowPanes(manager)) {
                try {
                    // stretchWidth and stretchHeight both delegate to the same stretch helper on
                    // ToolWindowPane; call one of them so setSize/doLayout is triggered at most once.
                    Method stretch;
                    try {
                        stretch = pane.getClass().getMethod("stretchWidth", ToolWindow.class, int.class);
                    } catch (NoSuchMethodException widthMissing) {
                        stretch = pane.getClass().getMethod("stretchHeight", ToolWindow.class, int.class);
                    }
                    stretch.invoke(pane, toolWindow, Short.MAX_VALUE);
                } catch (Throwable ignored) {
                    // Try other panes.
                }
            }
        } catch (Throwable t) {
            LOG.debug("[OpenCode] Could not stretch KetraTerm: " + t.getMessage());
        }
    }

    private static void restoreKetraTermLayout(Project project) {
        if (restoringLayout) return;
        restoringLayout = true;
        try {
            try {
                if (project != null && !project.isDisposed()) {
                    ToolWindow kt = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID);
                    ToolWindowManagerEx manager = ToolWindowManagerEx.Companion.getInstanceEx(project);
                    if (kt != null && manager.isMaximized(kt)) {
                        manager.setMaximized(kt, false);
                        if (manager.isMaximized(kt)) {
                            // The decorator may already be detached when the window was hidden;
                            // clear the stale pane maximized state so later shows lay out normally.
                            clearPaneMaximizedProportion(manager);
                        }
                    }
                    if (kt != null) {
                        showKetraTermHeader(kt);
                        restoreIslandPadding(kt);
                        restoreTerminalScrollbars(kt);
                        restoreKetraTermWeight(kt);
                        if (kt.isVisible()) kt.hide();
                    }
                    restoreSplitterMinSize(project);
                    validateToolWindowPanes(project);
                } else {
                    restoreSplitterMinSize(project);
                }
            } catch (Throwable ignored) {
                // Best effort.
            }
        } finally {
            restoringLayout = false;
        }
    }

    /** Fallback when ToolWindowPane.setMaximized cannot resolve a resizer for a detached window. */
    private static void clearPaneMaximizedProportion(ToolWindowManagerEx manager) {
        for (Object pane : toolWindowPanes(manager)) {
            try {
                Object paneState = field(pane, "state");
                if (paneState != null) {
                    for (Method method : paneState.getClass().getMethods()) {
                        if ("setMaximizedProportion".equals(method.getName()) && method.getParameterCount() == 1) {
                            method.invoke(paneState, (Object) null);
                            break;
                        }
                    }
                }
                if (pane instanceof javax.swing.JComponent) {
                    javax.swing.JComponent component = (javax.swing.JComponent) pane;
                    component.revalidate();
                    component.repaint();
                }
            } catch (Throwable ignored) {
                // Best effort per pane.
            }
        }
    }

    private static void validateToolWindowPanes(Project project) {
        if (project == null || project.isDisposed()) return;
        try {
            ToolWindowManagerEx manager = ToolWindowManagerEx.Companion.getInstanceEx(project);
            for (Object pane : toolWindowPanes(manager)) {
                if (pane instanceof javax.swing.JComponent) {
                    javax.swing.JComponent component = (javax.swing.JComponent) pane;
                    component.revalidate();
                    component.validate();
                    component.repaint();
                }
            }
        } catch (Throwable ignored) {
            // Best effort.
        }
    }

    /**
     * Remove all container borders/insets on the Swing hierarchy between the KetraTerm tool-window
     * frame and the terminal component (Islands XNextIslandHolder, DumbAware wrappers and content
     * panels) for full-bleed display; restore them when leaving fullscreen.
     */
    private static void removeIslandPadding(ToolWindow toolWindow) {
        try {
            Component content = toolWindow.getComponent();
            if (content == null) {
                LOG.warn("[OpenCode] KetraTerm content component is null");
                return;
            }
            Map<Component, javax.swing.border.Border> saved = PATH_BORDERS.computeIfAbsent(
                    toolWindow, k -> java.util.Collections.synchronizedMap(
                            new java.util.HashMap<Component, javax.swing.border.Border>()));
            Component terminal = null;
            try {
                terminal = findDescendantByClassName(content, "SwingTerminal", 12);
            } catch (Throwable ignored) {
                // Diagnostic only.
            }
            Component decorator = findHeaderDecorator(content, 0);
            StringBuilder log = new StringBuilder();
            boolean changed = false;
            java.util.Set<Component> visited = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            for (Component start : new Component[]{content, terminal}) {
                if (start == null) continue;
                Component c = start;
                int hops = 0;
                while (c != null && hops < 20 && c != decorator) {
                    boolean firstVisit = visited.add(c);
                    if (firstVisit && c instanceof javax.swing.JComponent && !saved.containsKey(c)) {
                        try {
                            javax.swing.JComponent jc = (javax.swing.JComponent) c;
                            javax.swing.border.Border original = jc.getBorder();
                            jc.setBorder(javax.swing.BorderFactory.createEmptyBorder());
                            saved.put(jc, original);
                            if (log.length() < 700) {
                                log.append(c.getClass().getSimpleName())
                                        .append(" insets=").append(jc.getInsets())
                                        .append("; ");
                            }
                            jc.revalidate();
                            jc.repaint();
                            changed = true;
                        } catch (Throwable inner) {
                            log.append("ERR(").append(c.getClass().getSimpleName()).append("):")
                                    .append(inner.getMessage()).append("; ");
                        }
                    }
                    if (!firstVisit && c == content) break;
                    if (!firstVisit && c == terminal) break;
                    c = c.getParent();
                    hops++;
                }
            }
            if (!changed) return;
            if (terminal != null) {
                try {
                    Object settings = field(terminal, "settings");
                    if (settings != null) {
                        Object padding = settings.getClass().getMethod("getPadding").invoke(settings);
                        Object altPadding = settings.getClass().getMethod("getAlternateScreenPadding").invoke(settings);
                        log.append(" padding=").append(padding).append(" alt=").append(altPadding);
                    }
                } catch (Throwable ignored) {
                    // Diagnostic only.
                }
            }
            LOG.info("[OpenCode] KetraTerm layout borders cleared: " + log);
        } catch (Throwable t) {
            LOG.warn("[OpenCode] Could not clear KetraTerm layout borders", t);
        }
    }

    private static void restoreIslandPadding(ToolWindow toolWindow) {
        Map<Component, javax.swing.border.Border> saved = PATH_BORDERS.remove(toolWindow);
        if (saved == null) return;
        for (Map.Entry<Component, javax.swing.border.Border> entry : saved.entrySet()) {
            if (entry.getKey() instanceof javax.swing.JComponent) {
                javax.swing.JComponent jc = (javax.swing.JComponent) entry.getKey();
                jc.setBorder(entry.getValue());
                jc.revalidate();
                jc.repaint();
            }
        }
        LOG.info("[OpenCode] KetraTerm layout borders restored");
    }

    /** KetraTerm always puts a vertical JScrollBar east of the terminal; hide it for full-bleed display. */
    private static void hideTerminalScrollbars(ToolWindow toolWindow) {
        try {
            Component content = toolWindow.getComponent();
            if (content == null) return;
            List<Component> found = new ArrayList<>();
            collectScrollbars(content, found, 16);
            if (found.isEmpty()) return;
            List<DetachedScrollbar> stored = HIDDEN_SCROLLBARS.computeIfAbsent(toolWindow, k -> new ArrayList<>());
            boolean changed = false;
            for (Component scrollbar : found) {
                java.awt.Container parent = scrollbar.getParent();
                if (parent == null) continue;
                boolean known = false;
                for (DetachedScrollbar entry : stored) {
                    if (entry.scrollbar == scrollbar || entry.parent == parent) {
                        known = true;
                        break;
                    }
                }
                if (!known) {
                    // Remove the scrollbar from its BorderLayout East slot so the terminal reclaims the width.
                    try {
                        parent.remove(scrollbar);
                        parent.revalidate();
                        parent.repaint();
                        stored.add(new DetachedScrollbar(scrollbar, parent));
                        changed = true;
                    } catch (Throwable ignored) {
                        // Best effort.
                    }
                }
            }
            if (changed) LOG.info("[OpenCode] KetraTerm scrollbar detached count=" + found.size());
        } catch (Throwable t) {
            LOG.debug("[OpenCode] Could not hide KetraTerm scrollbar: " + t.getMessage());
        }
    }

    private static void restoreTerminalScrollbars(ToolWindow toolWindow) {
        List<DetachedScrollbar> scrollbars = HIDDEN_SCROLLBARS.remove(toolWindow);
        if (scrollbars == null) return;
        for (DetachedScrollbar entry : scrollbars) {
            try {
                if (entry.scrollbar.getParent() == null) {
                    entry.parent.add(entry.scrollbar, java.awt.BorderLayout.EAST);
                }
                entry.scrollbar.setVisible(true);
                entry.parent.revalidate();
                entry.parent.repaint();
            } catch (Throwable ignored) {
                // Best effort.
            }
        }
    }

    private static void collectScrollbars(Component root, List<Component> out, int depth) {
        if (root == null || depth < 0) return;
        if (root instanceof javax.swing.JScrollBar && !out.contains(root)) {
            out.add(root);
        }
        if (root instanceof java.awt.Container) {
            for (Component child : ((java.awt.Container) root).getComponents()) {
                collectScrollbars(child, out, depth - 1);
            }
        }
    }

    private static Component findDescendantByClassName(Component root, String name, int depth) {
        if (root == null || depth < 0) return null;
        if (root.getClass().getName().endsWith(name)) return root;
        if (root instanceof java.awt.Container) {
            for (Component child : ((java.awt.Container) root).getComponents()) {
                Component found = findDescendantByClassName(child, name, depth - 1);
                if (found != null) return found;
            }
        }
        return null;
    }

    /** Hide the KetraTerm tool-window header bar while the terminal is fullscreen. */
    private static void hideKetraTermHeader(ToolWindow toolWindow) {
        try {
            Component component = toolWindow.getComponent();
            if (component == null) return;
            Component decorator = findHeaderDecorator(component, 0);
            if (decorator == null) {
                LOG.debug("[OpenCode] Could not find KetraTerm header decorator");
                return;
            }
            boolean alreadyKnown = HIDDEN_HEADERS.get(toolWindow) == decorator;
            boolean stateKnown = false;
            boolean alreadyHidden = false;
            try {
                Object visible = decorator.getClass().getMethod("isHeaderVisible").invoke(decorator);
                stateKnown = true;
                alreadyHidden = Boolean.FALSE.equals(visible);
            } catch (Throwable ignored) {
                // Fall back to the tracked state below.
            }
            if (alreadyHidden) {
                if (!alreadyKnown) HIDDEN_HEADERS.put(toolWindow, decorator);
                return;
            }
            if (!stateKnown && alreadyKnown) return;
            decorator.getClass().getMethod("setHeaderVisible", boolean.class).invoke(decorator, false);
            HIDDEN_HEADERS.put(toolWindow, decorator);
            decorator.revalidate();
            decorator.repaint();
            LOG.info("[OpenCode] KetraTerm header hidden");
        } catch (Throwable t) {
            LOG.debug("[OpenCode] Could not hide KetraTerm header: " + t.getMessage());
        }
    }

    private static void showKetraTermHeader(ToolWindow toolWindow) {
        try {
            Component decorator = HIDDEN_HEADERS.remove(toolWindow);
            if (decorator == null) return;
            decorator.getClass().getMethod("setHeaderVisible", boolean.class).invoke(decorator, true);
            decorator.revalidate();
            decorator.repaint();
            LOG.info("[OpenCode] KetraTerm header restored");
        } catch (Throwable t) {
            LOG.debug("[OpenCode] Could not restore KetraTerm header: " + t.getMessage());
        }
    }

    private static Component findHeaderDecorator(Component component, int depth) {
        Component current = component;
        int hops = 0;
        while (current != null && hops < 16) {
            try {
                current.getClass().getMethod("setHeaderVisible", boolean.class);
                return current;
            } catch (NoSuchMethodException ignored) {
                // Keep walking up to the InternalDecoratorImpl ancestor.
            } catch (Throwable ignored) {
                return null;
            }
            current = current.getParent();
            hops++;
        }
        return null;
    }

    private static void maximizeKetraTerm(Project project, ToolWindow ketraTerm, Content content) {
        maximizingLayout = true;
        try {
            rememberKetraTermWeight(ketraTerm);
            ketraTerm.show();
            ContentManager contentManager = ketraTerm.getContentManager();
            if (contentManager.getIndexOfContent(content) >= 0) {
                contentManager.setSelectedContent(content);
            }
            ketraTerm.activate(null);
            ToolWindowManagerEx manager = ToolWindowManagerEx.Companion.getInstanceEx(project);
            try {
                overrideSplitterMinSize(project);
                if (manager.isMaximized(ketraTerm)) {
                    stretchMaximizedWindow(project, ketraTerm);
                } else {
                    manager.setMaximized(ketraTerm, true);
                }
                LOG.info("[OpenCode] KetraTerm maximized=" + manager.isMaximized(ketraTerm));
                // Hide the remaining tool windows only after KetraTerm already covers the editor
                // area, so the transition does not flash an emptied editor.
                for (ToolWindow other : manager.getToolWindows()) {
                    String id = other.getId();
                    if (id == null || TOOL_WINDOW_ID.equals(id) || !other.isVisible()) continue;
                    try {
                        if (manager.isMaximized(other)) manager.setMaximized(other, false);
                        other.hide();
                    } catch (Exception e) {
                        LOG.debug("[OpenCode] Could not hide tool window " + id + ": " + e.getMessage());
                    }
                }
                hideKetraTermHeader(ketraTerm);
                removeIslandPadding(ketraTerm);
                hideTerminalScrollbars(ketraTerm);
                installFrameResizeListener(project, ketraTerm);
                fullscreenSession = true;
            } catch (Exception e) {
                LOG.debug("[OpenCode] Could not maximize KetraTerm: " + e.getMessage());
            }
        } catch (Exception e) {
            LOG.warn("[OpenCode] Could not adjust KetraTerm layout: " + e.getMessage());
        } finally {
            maximizingLayout = false;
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

    private static Object field(Object target, String name) {
        if (target == null) return null;
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException ignored) {
                type = type.getSuperclass();
            } catch (Throwable ignored) {
                return null;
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
