package ai.opencode.ide.jetbrains.ui;

import ai.opencode.ide.jetbrains.ketraterm.KetraTermBridge;
import com.intellij.ide.ui.LafManager;
import com.intellij.ide.ui.LafManagerListener;
import com.intellij.ide.ui.UISettings;
import com.intellij.ide.ui.UISettingsListener;
import com.intellij.ide.ui.laf.UIThemeLookAndFeelInfo;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx;
import com.intellij.openapi.fileEditor.impl.EditorWindow;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManager;
import com.intellij.util.messages.MessageBusConnection;
import com.intellij.util.ui.JBInsets;
import java.beans.PropertyChangeListener;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Set;
import javax.swing.JComponent;
import javax.swing.SwingUtilities;
import javax.swing.UIDefaults;
import javax.swing.UIManager;

/**
 * Application-wide owner of the compact editor-tab insets override.
 *
 * A single application-level instance applies {@code UIManager.put("EditorTabs.tabInsets",
 * new JBInsets(-2, 6, -2, 4))} only while the IDE runs the New UI with an Islands/expUI theme.
 * It records whether the key existed and its original value, and restores only when the current
 * value is still the exact object written by this plugin (never writes an old theme's value into
 * a new theme, and does not fight other plugins). Theme, UI-settings and user-scale notifications
 * are coalesced into one deferred EDT re-evaluation; existing editor tabs are refreshed locally
 * per EditorTabs instance without calling {@code LafManager.updateUI()} and without touching
 * EditorTabs border/showBorder state (that remains owned by KetraTermBridge's FullBleedEngine).
 */
public final class CompactEditorTabsService implements Disposable {
    static final String TAB_INSETS_KEY = "EditorTabs.tabInsets";
    private static final int COMPACT_TOP = -2;
    private static final int COMPACT_LEFT = 6;
    private static final int COMPACT_BOTTOM = -2;
    private static final int COMPACT_RIGHT = 4;

    private static final Logger LOG = Logger.getInstance(CompactEditorTabsService.class);

    private final Object lock = new Object();
    private boolean started;
    private boolean disposed;
    private boolean reapplyScheduled;
    private boolean yieldedToOtherWriter;
    private DefaultsLease lease;
    private MessageBusConnection connection;
    private PropertyChangeListener scaleListener;

    public static CompactEditorTabsService getInstance() {
        return ApplicationManager.getApplication().getService(CompactEditorTabsService.class);
    }

    /** Installs listeners once for the whole application; safe to call from any project startup. */
    public void ensureStarted() {
        synchronized (lock) {
            if (started || disposed) return;
            started = true;
        }
        try {
            connection = ApplicationManager.getApplication().getMessageBus().connect(this);
            connection.subscribe(LafManagerListener.TOPIC, new LafManagerListener() {
                @Override
                public void lookAndFeelChanged(LafManager manager) {
                    onThemeChanged();
                }
            });
            connection.subscribe(UISettingsListener.TOPIC, new UISettingsListener() {
                @Override
                public void uiSettingsChanged(UISettings settings) {
                    scheduleReapply("ui-settings");
                }
            });
        } catch (Throwable t) {
            LOG.debug("[OpenCode] Could not subscribe compact editor tabs listeners: " + t.getMessage());
        }
        try {
            scaleListener = event -> scheduleReapply("user-scale");
            addUserScaleChangeListener(scaleListener);
        } catch (Throwable t) {
            scaleListener = null;
            LOG.debug("[OpenCode] Could not subscribe user scale listener: " + t.getMessage());
        }
        scheduleReapply("startup");
    }

    private void onThemeChanged() {
        scheduleReapply("theme");
        // One deferred pass in case the platform installs the new theme defaults after firing the
        // listener. It is coalesced and only writes/refreshes when the effective value changes.
        try {
            SwingUtilities.invokeLater(() -> scheduleReapply("theme-settled"));
        } catch (Throwable ignored) {
            // Best effort.
        }
    }

    private void scheduleReapply(String reason) {
        synchronized (lock) {
            if (disposed || reapplyScheduled) return;
            reapplyScheduled = true;
        }
        try {
            SwingUtilities.invokeLater(() -> {
                synchronized (lock) {
                    reapplyScheduled = false;
                }
                runReapply(reason);
            });
        } catch (Throwable t) {
            synchronized (lock) {
                reapplyScheduled = false;
            }
            LOG.debug("[OpenCode] Could not schedule compact editor tabs evaluation: " + t.getMessage());
        }
    }

    private void runReapply(String reason) {
        if (!SwingUtilities.isEventDispatchThread()) {
            scheduleReapply(reason);
            return;
        }
        boolean changed;
        boolean eligible;
        boolean themeRefresh = reason != null && reason.startsWith("theme");
        synchronized (lock) {
            if (disposed) return;
            UIDefaults defaults = UIManager.getDefaults();
            if (lease != null && lease.defaults != defaults) {
                // The platform replaced its defaults table; the old table and its lease are gone.
                lease = null;
                yieldedToOtherWriter = false;
            }
            if (lease == null) lease = new DefaultsLease(defaults, TAB_INSETS_KEY);
            eligible = isEligibleNow();
            if (eligible) {
                if (themeRefresh) yieldedToOtherWriter = false;
                if (lease.isOwned()) {
                    if (lease.currentIsApplied()) {
                        changed = false;
                    } else if (themeRefresh) {
                        // Theme changed under our lease: record the new theme's original and apply.
                        changed = lease.apply(compactInsets());
                    } else {
                        // Another writer took over while the theme stayed the same; yield instead
                        // of fighting it on UI-settings/scale notifications.
                        lease.yieldOwnership();
                        yieldedToOtherWriter = true;
                        changed = false;
                    }
                } else if (yieldedToOtherWriter && !themeRefresh) {
                    changed = false;
                } else {
                    changed = lease.apply(compactInsets());
                    yieldedToOtherWriter = false;
                }
            } else {
                yieldedToOtherWriter = false;
                changed = lease.restore();
            }
        }
        if (!changed && !themeRefresh) return;
        if (changed) {
            try {
                refreshOpenEditorTabs();
            } catch (Throwable t) {
                LOG.debug("[OpenCode] Could not refresh editor tabs for compact insets: " + t.getMessage());
            }
        }
        try {
            // Let KetraTermBridge's ChromeTracker re-evaluate its FullBleedEngine leases through
            // its normal controlled path instead of touching border/showBorder from this service.
            // Theme changes trigger this even when tabInsets itself needed no rewrite.
            KetraTermBridge.scheduleChromeReevaluation();
        } catch (Throwable t) {
            LOG.debug("[OpenCode] Could not schedule chrome re-evaluation after tab refresh: " + t.getMessage());
        }
        if (changed) {
            LOG.info("[OpenCode] Compact editor tabs " + (eligible ? "applied" : "restored") + " (" + reason + ")");
        }
    }

    static JBInsets compactInsets() {
        return new JBInsets(COMPACT_TOP, COMPACT_LEFT, COMPACT_BOTTOM, COMPACT_RIGHT);
    }

    static boolean isNewUi() {
        try {
            Class<?> experimental = Class.forName("com.intellij.ui.ExperimentalUI");
            Method isNewUI = experimental.getMethod("isNewUI");
            Object value = isNewUI.invoke(null);
            if (value instanceof Boolean) return (Boolean) value;
        } catch (Throwable ignored) {
            // Try the older NewUI helper below.
        }
        try {
            Class<?> newUi = Class.forName("com.intellij.ui.NewUI");
            Method isEnabled = newUi.getMethod("isEnabled");
            Object value = isEnabled.invoke(null);
            if (value instanceof Boolean) return (Boolean) value;
        } catch (Throwable ignored) {
            // Fall through to false.
        }
        return false;
    }

    static boolean isEligibleNow() {
        if (!isNewUi()) return false;
        try {
            UIThemeLookAndFeelInfo theme = LafManager.getInstance().getCurrentUIThemeLookAndFeel();
            if (theme == null) return false;
            return isEligible(isNewUi(), theme.getName(), theme.getId());
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * New UI only; Islands/expUI theme families only. Classic themes (Darcula, IntelliJ,
     * IntelliJ Light, High Contrast, Classic Light/Dark) are excluded.
     */
    public static boolean isEligible(boolean newUi, String themeName, String themeId) {
        if (!newUi) return false;
        String name = normalize(themeName);
        String id = normalize(themeId);
        if (containsFamily(name) || containsFamily(id)) return true;
        return isExpUiDefaultName(name) || isExpUiDefaultName(id);
    }

    public static boolean isEligible(String themeName, String themeId) {
        return isEligible(true, themeName, themeId);
    }

    private static String normalize(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }

    private static boolean containsFamily(String value) {
        if (value.isEmpty()) return false;
        return value.contains("island") || value.contains("expui") || value.contains("experimental");
    }

    private static boolean isExpUiDefaultName(String value) {
        if (value.isEmpty()) return false;
        return value.equals("dark")
                || value.equals("light")
                || value.equals("light with light header")
                || value.equals("expui_dark")
                || value.equals("expui_light")
                || value.equals("expui_light_with_light_header");
    }

    /** Per-project EditorWindow tabs refresh; never touches borders/showBorder or updateUI(). */
    private static void refreshOpenEditorTabs() {
        Set<JComponent> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Project[] projects;
        try {
            projects = ProjectManager.getInstance().getOpenProjects();
        } catch (Throwable t) {
            return;
        }
        if (projects == null) return;
        for (Project project : projects) {
            if (project == null || project.isDisposed()) continue;
            try {
                FileEditorManagerEx manager = FileEditorManagerEx.getInstanceEx(project);
                EditorWindow[] windows = manager.getWindows();
                if (windows == null) continue;
                for (EditorWindow window : windows) {
                    if (window == null) continue;
                    try {
                        if (window.isDisposed()) continue;
                        JComponent tabs = editorTabsFor(window);
                        if (tabs != null && seen.add(tabs)) {
                            refreshTabsComponent(tabs);
                        }
                    } catch (Throwable t) {
                        LOG.debug("[OpenCode] Could not refresh editor tabs for window: " + t.getMessage());
                    }
                }
            } catch (Throwable t) {
                LOG.debug("[OpenCode] Could not inspect project editor windows: " + t.getMessage());
            }
        }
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
            LOG.debug("[OpenCode] Could not resolve EditorTabs: " + t.getMessage());
        }
        return null;
    }

    /**
     * Local refresh for one EditorTabs instance: re-applies its existing UiDecorator only when the
     * decorator can be read back unchanged (so the current decorator is not replaced and the
     * EditorTabs border/showBorder lease owned by FullBleedEngine is untouched), then requests one
     * forced relayout. Falls back to relayout/revalidateAndRepaint if no decorator is available.
     */
    static boolean refreshTabsComponent(JComponent tabs) {
        if (tabs == null) return false;
        boolean decorated = false;
        try {
            Object decorator = invokeCompatible(tabs, "getUiDecorator");
            if (decorator != null) {
                decorated = invokeSetter(tabs, "setUiDecorator", decorator);
            }
            if (!decorated) {
                if (hasCompatibleMethod(tabs, "relayout", 2)) {
                    invokeCompatible(tabs, "relayout", Boolean.TRUE, Boolean.TRUE);
                } else {
                    invokeCompatible(tabs, "revalidateAndRepaint", Boolean.TRUE);
                }
            }
            tabs.revalidate();
            tabs.repaint();
        } catch (Throwable t) {
            return decorated;
        }
        return decorated;
    }

    private static void addUserScaleChangeListener(PropertyChangeListener listener) {
        try {
            Class<?> scale = Class.forName("com.intellij.ui.scale.JBUIScale");
            Method add = scale.getMethod("addUserScaleChangeListener", PropertyChangeListener.class);
            add.invoke(null, listener);
        } catch (Throwable ignored) {
            // User scale listener is optional.
        }
    }

    private static void removeUserScaleChangeListener(PropertyChangeListener listener) {
        if (listener == null) return;
        try {
            Class<?> scale = Class.forName("com.intellij.ui.scale.JBUIScale");
            Method remove = scale.getMethod("removeUserScaleChangeListener", PropertyChangeListener.class);
            remove.invoke(null, listener);
        } catch (Throwable ignored) {
            // Best effort.
        }
    }

    @Override
    public void dispose() {
        final DefaultsLease toRestore;
        final MessageBusConnection toDisconnect;
        final PropertyChangeListener listener;
        synchronized (lock) {
            if (disposed) return;
            disposed = true;
            reapplyScheduled = false;
            yieldedToOtherWriter = false;
            toRestore = lease;
            lease = null;
            toDisconnect = connection;
            connection = null;
            listener = scaleListener;
            scaleListener = null;
        }
        // UIManager is Swing state owned on the EDT; restore only if our value is still current.
        Runnable restore = () -> {
            if (toRestore != null) {
                try {
                    toRestore.restore();
                } catch (Throwable t) {
                    LOG.debug("[OpenCode] Could not restore editor tab insets on dispose: " + t.getMessage());
                }
            }
        };
        try {
            if (SwingUtilities.isEventDispatchThread()) {
                restore.run();
            } else {
                SwingUtilities.invokeLater(restore);
            }
        } catch (Throwable ignored) {
            // Best effort during shutdown.
        }
        removeUserScaleChangeListener(listener);
        if (toDisconnect != null) {
            try {
                toDisconnect.dispose();
            } catch (Throwable ignored) {
                // Application may already be disposing the message bus.
            }
        }
    }

    /**
     * Single-owner UIManager defaults lease. Records whether the key existed and its original
     * value; restores only when the current value is still the exact object written by us.
     */
    static final class DefaultsLease {
        final UIDefaults defaults;
        final String key;
        private boolean owned;
        private boolean originalPresent;
        private Object original;
        private Object applied;

        DefaultsLease(UIDefaults defaults, String key) {
            this.defaults = defaults;
            this.key = key;
        }

        boolean currentIsApplied() {
            return owned && defaults.get(key) == applied;
        }

        void yieldOwnership() {
            owned = false;
            originalPresent = false;
            original = null;
            applied = null;
        }

        boolean apply(Object compact) {
            Object current = defaults.get(key);
            if (owned) {
                if (current == applied) return false;
                originalPresent = defaults.containsKey(key);
                original = current;
                applied = compact;
                defaults.put(key, compact);
                return true;
            }
            if (current == compact && defaults.containsKey(key)) return false;
            originalPresent = defaults.containsKey(key);
            original = current;
            applied = compact;
            owned = true;
            defaults.put(key, compact);
            return true;
        }

        boolean restore() {
            if (!owned) return false;
            Object current = defaults.get(key);
            boolean changed = false;
            if (current == applied) {
                if (originalPresent) {
                    defaults.put(key, original);
                } else {
                    defaults.remove(key);
                }
                changed = true;
            }
            owned = false;
            originalPresent = false;
            original = null;
            applied = null;
            return changed;
        }

        boolean isOwned() {
            return owned;
        }

        boolean originalPresent() {
            return originalPresent;
        }

        Object original() {
            return original;
        }

        Object applied() {
            return applied;
        }
    }

    private static Object invokeCompatible(Object target, String namePrefix, Object... args) {
        if (target == null) return null;
        for (Method method : target.getClass().getMethods()) {
            String name = method.getName();
            if (!(name.equals(namePrefix) || name.startsWith(namePrefix + "$") || name.startsWith(namePrefix))) {
                continue;
            }
            if (method.getParameterCount() != args.length) continue;
            try {
                method.setAccessible(true);
                return method.invoke(target, args);
            } catch (Throwable ignored) {
                // Try the next compatible candidate.
            }
        }
        return null;
    }

    private static boolean hasCompatibleMethod(Object target, String namePrefix, int parameterCount) {
        if (target == null) return false;
        for (Method method : target.getClass().getMethods()) {
            String name = method.getName();
            if (!(name.equals(namePrefix) || name.startsWith(namePrefix + "$") || name.startsWith(namePrefix))) {
                continue;
            }
            if (method.getParameterCount() == parameterCount) return true;
        }
        return false;
    }

    private static boolean invokeSetter(Object target, String namePrefix, Object argument) {
        if (target == null) return false;
        for (Method method : target.getClass().getMethods()) {
            String name = method.getName();
            if (!(name.equals(namePrefix) || name.startsWith(namePrefix + "$") || name.startsWith(namePrefix))) {
                continue;
            }
            if (method.getParameterCount() != 1) continue;
            try {
                method.setAccessible(true);
                method.invoke(target, argument);
                return true;
            } catch (Throwable ignored) {
                // Try the next compatible candidate.
            }
        }
        return false;
    }
}
