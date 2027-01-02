package ai.opencode.ide.jetbrains.ketraterm;

import java.awt.Component;
import java.awt.Container;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.ComponentListener;
import java.awt.event.HierarchyEvent;
import java.awt.event.HierarchyListener;
import java.beans.PropertyChangeEvent;
import java.beans.PropertyChangeListener;
import java.beans.PropertyChangeSupport;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import javax.swing.Icon;
import javax.swing.JComponent;
import javax.swing.SwingUtilities;

/**
 * Left-aligns only the OpenCode editor tab labels.
 *
 * Tracking is keyed by (OpenCode VirtualFile, EditorTabs component) instead of by label
 * identity, because the platform may rebuild/replace the actual {@code TabLabel} when windows or
 * tool windows resize. Every coalesced EDT verification task re-runs
 * {@code JBTabsImpl.findInfo(file) -> getTabLabel(info)} to obtain the CURRENT label, swaps
 * listeners when the label identity changes, and only then applies the left alignment to the
 * current label.
 *
 * All alignment writes happen in one deferred EDT task scheduled via {@link SwingUtilities#invokeLater}.
 * Component/Hierarchy listener callbacks (installed on the actual OpenCode EditorTabs and on the
 * current label) only call {@link #scheduleVerification()}; they never call
 * {@code setAlignmentToCenter}, revalidate, repaint or any layout API synchronously.
 *
 * After calling the public {@code setAlignmentToCenter(false)} the private
 * {@code TabLabel.isCentered} field is set to {@code true} so later platform
 * {@code setAlignmentToCenter(true)} calls become no-ops while the placeholder stays VERTICAL.
 * If that field is missing/unusable, or the platform repeatedly re-centers the label, corrections
 * are attempted at most {@value #MAX_CORRECTIONS_PER_LABEL} times per label identity and then
 * that label is disabled; a newly created label resets the counter and is handled again.
 */
final class OpenCodeTabLabelAligner {
    private static final int MAX_CORRECTIONS_PER_LABEL = 3;
    private static final String EMPTY_ICON_CLASS = "com.intellij.util.ui.EmptyIcon";
    private static final String LAYERED_ICON_CLASS = "com.intellij.ui.LayeredIcon";
    private static final String ICON_PROPERTY_NAME = "icon";

    private static final class TargetKey {
        final Object file;
        final JComponent tabs;

        TargetKey(Object file, JComponent tabs) {
            this.file = file;
            this.tabs = tabs;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof TargetKey)) return false;
            TargetKey that = (TargetKey) other;
            return file == that.file && tabs == that.tabs;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(file) * 31 + System.identityHashCode(tabs);
        }
    }

    private static final class TargetState {
        final Object file;
        final JComponent tabs;
        JComponent currentLabel;
        JComponent disabledLabel;
        int corrections;
        boolean readFailureLogged;
        boolean writeFailureLogged;
        Object currentInfo;
        PropertyChangeSupport currentInfoSupport;
        PropertyChangeListener infoIconListener;

        TargetState(Object file, JComponent tabs) {
            this.file = file;
            this.tabs = tabs;
        }
    }

    private static final class TabsBinding {
        ComponentListener componentListener;
        HierarchyListener hierarchyListener;
    }

    private final Map<TargetKey, TargetState> targets = new HashMap<>();
    private final Map<JComponent, TabsBinding> tabsBindings = new IdentityHashMap<>();
    private final Map<JComponent, ComponentListener> labelListeners = new IdentityHashMap<>();
    private final Map<JComponent, Integer> labelRefCounts = new IdentityHashMap<>();
    private List<Object> currentFiles = Collections.emptyList();
    private List<JComponent> currentTabs = Collections.emptyList();
    private long generation;
    private boolean verificationScheduled;
    private boolean suppressInfoIconEvents;
    private int verificationRuns;
    private final Consumer<String> log;

    OpenCodeTabLabelAligner() {
        this(null);
    }

    OpenCodeTabLabelAligner(Consumer<String> log) {
        this.log = log;
    }

    /**
     * Reconciles tracked (file, tabs) targets with the current OpenCode files and editor tab
     * components. Must be called on EDT from ChromeTracker. No alignment write or layout request
     * happens synchronously here; one coalesced verification task is queued when targets exist.
     */
    synchronized void sync(List<?> openCodeFiles, List<?> tabsComponents) {
        List<Object> files = new ArrayList<>();
        if (openCodeFiles != null) {
            for (Object file : openCodeFiles) {
                if (file != null && !containsIdentity(files, file)) files.add(file);
            }
        }
        List<JComponent> tabsList = new ArrayList<>();
        if (tabsComponents != null) {
            for (Object tabs : tabsComponents) {
                if (tabs instanceof JComponent && !containsIdentity(tabsList, tabs)) {
                    tabsList.add((JComponent) tabs);
                }
            }
        }
        currentFiles = files;
        currentTabs = tabsList;

        List<TargetKey> desired = new ArrayList<>();
        for (Object file : files) {
            for (JComponent tabs : tabsList) {
                TargetKey key = new TargetKey(file, tabs);
                desired.add(key);
                if (!targets.containsKey(key)) {
                    targets.put(key, new TargetState(file, tabs));
                }
            }
        }

        List<TargetKey> stale = new ArrayList<>();
        for (TargetKey key : targets.keySet()) {
            if (!desired.contains(key)) stale.add(key);
        }
        for (TargetKey key : stale) {
            untrackTarget(targets.remove(key));
        }

        for (JComponent tabs : tabsList) {
            ensureTabsBinding(tabs);
        }
        List<JComponent> staleTabs = new ArrayList<>();
        for (JComponent tabs : tabsBindings.keySet()) {
            if (!containsIdentity(tabsList, tabs)) staleTabs.add(tabs);
        }
        for (JComponent tabs : staleTabs) {
            removeTabsBinding(tabs);
        }

        if (!targets.isEmpty()) {
            scheduleVerification();
        }
    }

    /** Removes every listener installed by this aligner and invalidates pending work. */
    synchronized void releaseAll() {
        generation++;
        verificationScheduled = false;
        List<TargetState> states = new ArrayList<>(targets.values());
        targets.clear();
        for (TargetState state : states) {
            detachLabel(state.currentLabel);
            state.currentLabel = null;
            detachInfoListener(state);
        }
        labelListeners.clear();
        labelRefCounts.clear();
        List<JComponent> tabs = new ArrayList<>(tabsBindings.keySet());
        for (JComponent component : tabs) removeTabsBinding(component);
        currentFiles = Collections.emptyList();
        currentTabs = Collections.emptyList();
    }

    // Test / diagnostics hooks.
    synchronized int trackedTargetCount() {
        return targets.size();
    }

    synchronized boolean isLabelTracked(JComponent label) {
        return label != null && labelRefCounts.containsKey(label);
    }

    synchronized int correctionCount(Object file, JComponent tabs) {
        TargetState state = targets.get(new TargetKey(file, tabs));
        return state == null ? 0 : state.corrections;
    }

    synchronized int verificationRuns() {
        return verificationRuns;
    }

    synchronized int labelListenerCount(JComponent label) {
        return labelListeners.containsKey(label) ? 1 : 0;
    }

    synchronized int tabsListenerCount(JComponent tabs) {
        return tabsBindings.containsKey(tabs) ? 1 : 0;
    }

    private void ensureTabsBinding(JComponent tabs) {
        if (tabsBindings.containsKey(tabs)) return;
        TabsBinding binding = new TabsBinding();
        binding.componentListener = new ComponentAdapter() {
            @Override
            public void componentResized(ComponentEvent e) {
                scheduleVerification();
            }

            @Override
            public void componentMoved(ComponentEvent e) {
                scheduleVerification();
            }

            @Override
            public void componentShown(ComponentEvent e) {
                scheduleVerification();
            }

            @Override
            public void componentHidden(ComponentEvent e) {
                scheduleVerification();
            }
        };
        binding.hierarchyListener = event -> {
            long flags = event.getChangeFlags();
            if ((flags & (HierarchyEvent.PARENT_CHANGED
                    | HierarchyEvent.DISPLAYABILITY_CHANGED
                    | HierarchyEvent.SHOWING_CHANGED)) != 0) {
                scheduleVerification();
            }
        };
        try {
            tabs.addComponentListener(binding.componentListener);
            tabs.addHierarchyListener(binding.hierarchyListener);
            tabsBindings.put(tabs, binding);
        } catch (Throwable t) {
            log("could not install tabs re-sync listeners: " + t);
        }
    }

    private void removeTabsBinding(JComponent tabs) {
        TabsBinding binding = tabsBindings.remove(tabs);
        if (binding == null) return;
        try {
            tabs.removeComponentListener(binding.componentListener);
        } catch (Throwable ignored) {
            // Component may already be disposed.
        }
        try {
            tabs.removeHierarchyListener(binding.hierarchyListener);
        } catch (Throwable ignored) {
            // Component may already be disposed.
        }
    }

    private void attachLabel(JComponent label, TargetState state) {
        if (label == null || label == state.disabledLabel) return;
        Integer count = labelRefCounts.get(label);
        if (count == null) {
            ComponentListener listener = new ComponentAdapter() {
                @Override
                public void componentResized(ComponentEvent e) {
                    scheduleVerification();
                }

                @Override
                public void componentMoved(ComponentEvent e) {
                    scheduleVerification();
                }

                @Override
                public void componentShown(ComponentEvent e) {
                    scheduleVerification();
                }
            };
            try {
                label.addComponentListener(listener);
                labelListeners.put(label, listener);
            } catch (Throwable t) {
                log("could not install OpenCode label listener: " + t);
            }
            labelRefCounts.put(label, 1);
        } else {
            labelRefCounts.put(label, count + 1);
        }
    }

    private void detachLabel(JComponent label) {
        if (label == null) return;
        Integer count = labelRefCounts.get(label);
        if (count == null) return;
        if (count <= 1) {
            labelRefCounts.remove(label);
            ComponentListener listener = labelListeners.remove(label);
            if (listener != null) {
                try {
                    label.removeComponentListener(listener);
                } catch (Throwable ignored) {
                    // Label may already be disposed.
                }
            }
        } else {
            labelRefCounts.put(label, count - 1);
        }
    }

    private void untrackTarget(TargetState state) {
        if (state == null) return;
        detachLabel(state.currentLabel);
        state.currentLabel = null;
        state.disabledLabel = null;
        detachInfoListener(state);
    }

    private void updateInfoListener(TargetState state, Object info) {
        if (state.currentInfo == info) {
            if (info != null && state.infoIconListener == null) {
                attachInfoListener(state, info);
            }
            return;
        }
        detachInfoListener(state);
        state.currentInfo = info;
        if (info != null) {
            attachInfoListener(state, info);
        }
    }

    private void attachInfoListener(TargetState state, Object info) {
        if (info == null || state.infoIconListener != null) return;
        Object supportObject = invokeCompatible(info, "getChangeSupport");
        if (!(supportObject instanceof PropertyChangeSupport)) return;
        final PropertyChangeSupport support = (PropertyChangeSupport) supportObject;
        final PropertyChangeListener listener = event -> {
            if (event == null || !ICON_PROPERTY_NAME.equals(event.getPropertyName())) return;
            onInfoIconPropertyChanged();
        };
        try {
            support.addPropertyChangeListener(ICON_PROPERTY_NAME, listener);
            state.currentInfoSupport = support;
            state.infoIconListener = listener;
        } catch (Throwable ignored) {
            // TabInfo change support may be unavailable in some platform versions; silent fallback.
        }
    }

    private void detachInfoListener(TargetState state) {
        if (state == null) return;
        PropertyChangeSupport support = state.currentInfoSupport;
        PropertyChangeListener listener = state.infoIconListener;
        state.currentInfoSupport = null;
        state.infoIconListener = null;
        state.currentInfo = null;
        if (support == null || listener == null) return;
        try {
            support.removePropertyChangeListener(ICON_PROPERTY_NAME, listener);
        } catch (Throwable ignored) {
            // TabInfo may already be disposed.
        }
    }

    private synchronized void onInfoIconPropertyChanged() {
        if (suppressInfoIconEvents) return;
        scheduleVerification();
    }

    /**
     * Registers at most one pending EDT verification task. All Listener callbacks and sync()
     * only call this method; alignment writes happen later inside {@link #runVerification(long)}.
     */
    private synchronized void scheduleVerification() {
        if (verificationScheduled) return;
        verificationScheduled = true;
        long scheduledGeneration = generation;
        try {
            SwingUtilities.invokeLater(() -> runVerification(scheduledGeneration));
        } catch (Throwable t) {
            verificationScheduled = false;
            log("could not schedule OpenCode tab label verification: " + t);
        }
    }

    private synchronized void runVerification(long scheduledGeneration) {
        if (scheduledGeneration != generation) return;
        verificationScheduled = false;
        verificationRuns++;
        if (targets.isEmpty()) return;
        List<TargetState> states = new ArrayList<>(targets.values());
        for (TargetState state : states) {
            if (!containsIdentity(currentFiles, state.file)
                    || !containsIdentity(currentTabs, state.tabs)) {
                continue;
            }
            Object info = findInfo(state.tabs, state.file);
            JComponent label = labelFromInfo(state.tabs, info);
            updateInfoListener(state, info);
            if (state.disabledLabel != null && label != state.disabledLabel) {
                state.disabledLabel = null;
                state.corrections = 0;
                state.readFailureLogged = false;
                state.writeFailureLogged = false;
                log("new OpenCode tab label resets alignment counters");
            }
            if (label != state.currentLabel) {
                detachLabel(state.currentLabel);
                state.currentLabel = label;
                state.corrections = 0;
                state.readFailureLogged = false;
                state.writeFailureLogged = false;
                if (label != null && label != state.disabledLabel) {
                    attachLabel(label, state);
                }
            } else if (label != null && label != state.disabledLabel && !labelRefCounts.containsKey(label)) {
                // Ensure a label that lost its listener (e.g. after reattach) is tracked again.
                attachLabel(label, state);
            }
            if (label == null) continue;
            tryClearEmptyIconPlaceholder(info, label);
            if (label == state.disabledLabel) continue;
            enforceOnEdt(state, label);
        }
    }

    private void tryClearEmptyIconPlaceholder(Object info, JComponent label) {
        if (label == null) return;

        Icon infoIcon = getInfoIcon(info);
        Icon labelIcon = getLabelDisplayedIcon(label);
        boolean infoPlaceholder = isEmptyPlaceholderIcon(infoIcon);
        if (infoIcon != null && !infoPlaceholder) {
            // Real icon or decoration: never clear anything.
            return;
        }
        if (labelIcon != null && isEmptyPlaceholderIcon(labelIcon) == false) {
            // The displayed label already carries a real icon or alert decoration; preserve it
            // even if TabInfo still reports a stale empty placeholder.
            return;
        }
        boolean labelPlaceholder = isEmptyPlaceholderIcon(labelIcon);
        if (!infoPlaceholder && !labelPlaceholder) {
            // null/null or already real/none: nothing to write.
            return;
        }

        boolean changed = false;
        if (infoPlaceholder) {
            // Clear the OpenCode tab's own TabInfo icon first. Platform tabs property listener
            // updates this TabLabel's icon synchronously; re-read before falling back below.
            suppressInfoIconEvents = true;
            try {
                if (invokeSetterWithArg(info, "setIcon", null)) {
                    changed = true;
                    labelIcon = getLabelDisplayedIcon(label);
                }
            } finally {
                suppressInfoIconEvents = false;
            }
        }
        if (isEmptyPlaceholderIcon(labelIcon)) {
            if (clearLabelIcon(label)) {
                changed = true;
            }
        }
        if (changed) {
            log("cleared empty icon placeholder from OpenCode tab label");
        }
    }

    private static boolean clearLabelIcon(JComponent label) {
        if (label == null) return false;
        if (invokeSetterWithArg(label, "setIcon", null)) return true;
        Object labelComponent = invokeCompatible(label, "getLabelComponent");
        if (labelComponent != null) {
            return invokeSetterWithArg(labelComponent, "setIcon", null);
        }
        return false;
    }

    private static Icon getInfoIcon(Object info) {
        if (info == null) return null;
        Object icon = invokeCompatible(info, "getIcon");
        return icon instanceof Icon ? (Icon) icon : null;
    }

    private static Icon getLabelDisplayedIcon(JComponent label) {
        if (label == null) return null;
        Object labelComponent = invokeCompatible(label, "getLabelComponent");
        if (labelComponent == null) return null;
        Object icon = invokeCompatible(labelComponent, "getIcon");
        return icon instanceof Icon ? (Icon) icon : null;
    }

    /**
     * TRUE only for an EmptyIcon (or subclass) or a LayeredIcon whose non-null layers are all
     * EmptyIcons and which contains at least one EmptyIcon. Real icons and layered icons with
     * any real layer are never classified as placeholders.
     */
    static boolean isEmptyPlaceholderIcon(Icon icon) {
        return isEmptyPlaceholderIcon(icon, 0);
    }

    private static boolean isEmptyPlaceholderIcon(Icon icon, int depth) {
        if (icon == null || depth > 3) return false;
        if (isTypeInHierarchy(icon.getClass(), EMPTY_ICON_CLASS)) return true;
        if (!isTypeInHierarchy(icon.getClass(), LAYERED_ICON_CLASS)) return false;
        Icon[] layers = layeredIconLayers(icon);
        if (layers == null) return false;
        boolean sawEmpty = false;
        for (Icon layer : layers) {
            if (layer == null) continue;
            if (isEmptyPlaceholderIcon(layer, depth + 1)) {
                sawEmpty = true;
                continue;
            }
            return false;
        }
        return sawEmpty;
    }

    private static Icon[] layeredIconLayers(Icon icon) {
        Object allLayers = invokeCompatible(icon, "getAllLayers");
        if (allLayers instanceof Icon[]) return (Icon[]) allLayers;
        Object countObject = invokeCompatible(icon, "getIconCount");
        if (!(countObject instanceof Integer)) return null;
        int count = (Integer) countObject;
        Icon[] layers = new Icon[count];
        for (int i = 0; i < count; i++) {
            Object layer = invokeCompatible(icon, "getIcon", Integer.valueOf(i));
            if (!(layer instanceof Icon)) return null;
            layers[i] = (Icon) layer;
        }
        return layers;
    }

    private static boolean isTypeInHierarchy(Class<?> type, String expectedName) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            if (expectedName.equals(current.getName())) return true;
        }
        return false;
    }

    private static boolean invokeSetterWithArg(Object target, String namePrefix, Object argument) {
        if (target == null) return false;
        for (Method method : target.getClass().getMethods()) {
            String name = method.getName();
            if (!(name.equals(namePrefix) || name.startsWith(namePrefix + "$") || name.startsWith(namePrefix))) {
                continue;
            }
            if (method.getParameterCount() != 1) continue;
            try {
                method.setAccessible(true);
                method.invoke(target, new Object[]{argument});
                return true;
            } catch (Throwable ignored) {
                // Try the next compatible candidate.
            }
        }
        return false;
    }

    private void enforceOnEdt(TargetState state, JComponent label) {
        Boolean leftAligned = isLeftAligned(label);
        Boolean centeredFlag = readCenteredFlag(label);
        if (centeredFlag == null && !state.readFailureLogged) {
            state.readFailureLogged = true;
            log("could not read TabLabel.isCentered; using capped alignment fallback");
        }

        if (Boolean.TRUE.equals(leftAligned)) {
            // Already VERTICAL (left aligned): only fill the scoped lock field if needed; never
            // call setAlignmentToCenter again (avoids pointless placeholder/layout work).
            if (!Boolean.TRUE.equals(centeredFlag)) {
                if (!writeCenteredFlag(label, true) && !state.writeFailureLogged) {
                    state.writeFailureLogged = true;
                    log("could not write TabLabel.isCentered lock; using capped alignment fallback");
                }
            }
            return;
        }

        if (leftAligned == null && Boolean.TRUE.equals(centeredFlag)) {
            // Placeholder shape could not be inspected, but the scoped lock is already set.
            return;
        }

        state.corrections++;
        if (state.corrections > MAX_CORRECTIONS_PER_LABEL) {
            state.disabledLabel = label;
            detachLabel(label);
            log("OpenCode tab label repeatedly re-centered or could not be aligned; disabled for this label");
            return;
        }
        if (!setAlignmentToCenter(label, false)) {
            if (!state.writeFailureLogged) {
                state.writeFailureLogged = true;
                log("could not invoke TabLabel.setAlignmentToCenter(false)");
            }
            return;
        }
        if (!writeCenteredFlag(label, true) && !state.writeFailureLogged) {
            state.writeFailureLogged = true;
            log("could not write TabLabel.isCentered lock; using capped alignment fallback");
        }
    }

    static Object findInfo(JComponent tabs, Object file) {
        if (tabs == null || file == null) return null;
        return invokeCompatible(tabs, "findInfo", file);
    }

    static JComponent findLabel(JComponent tabs, Object file) {
        return labelFromInfo(tabs, findInfo(tabs, file));
    }

    private static JComponent labelFromInfo(JComponent tabs, Object info) {
        if (tabs == null || info == null) return null;
        Object label = invokeCompatible(tabs, "getTabLabel", info);
        if (label == null) label = invokeCompatible(info, "getTabLabel");
        return label instanceof JComponent ? (JComponent) label : null;
    }

    static boolean setAlignmentToCenter(Object label, boolean center) {
        if (label == null) return false;
        for (Method method : label.getClass().getMethods()) {
            if (!method.getName().equals("setAlignmentToCenter")) continue;
            if (method.getParameterCount() != 1) continue;
            try {
                method.setAccessible(true);
                method.invoke(label, center);
                return true;
            } catch (Throwable ignored) {
                // Try the next compatible candidate.
            }
        }
        return false;
    }

    /**
     * Returns TRUE for the left-aligned VERTICAL Centerizer, FALSE for centered
     * BOTH/HORIZONTAL content, or null when the placeholder layout cannot be inspected.
     */
    static Boolean isLeftAligned(Object label) {
        if (label == null) return null;
        Field placeholderField = findField(label.getClass(), "labelPlaceholder");
        if (placeholderField == null) return null;
        Object placeholder;
        try {
            placeholder = placeholderField.get(label);
        } catch (Throwable t) {
            return null;
        }
        if (!(placeholder instanceof Container)) return null;
        Component[] children;
        try {
            children = ((Container) placeholder).getComponents();
        } catch (Throwable t) {
            return null;
        }
        for (Component child : children) {
            if (child == null) continue;
            String className = child.getClass().getName();
            if (!className.endsWith("Centerizer")) continue;
            Field typeField = findField(child.getClass(), "type");
            if (typeField == null) continue;
            Object type;
            try {
                type = typeField.get(child);
            } catch (Throwable t) {
                continue;
            }
            if (!(type instanceof Enum)) continue;
            String typeName = ((Enum<?>) type).name();
            if ("VERTICAL".equals(typeName)) return Boolean.TRUE;
            if ("BOTH".equals(typeName) || "HORIZONTAL".equals(typeName)) return Boolean.FALSE;
        }
        return null;
    }

    static Boolean readCenteredFlag(Object label) {
        if (label == null) return null;
        Field field = findField(label.getClass(), "isCentered");
        if (field == null) return null;
        try {
            Object value = field.get(label);
            return value instanceof Boolean ? (Boolean) value : null;
        } catch (Throwable t) {
            return null;
        }
    }

    static boolean writeCenteredFlag(Object label, boolean value) {
        if (label == null) return false;
        Field field = findField(label.getClass(), "isCentered");
        if (field == null) return false;
        try {
            Class<?> type = field.getType();
            if (type == boolean.class) {
                field.setBoolean(label, value);
            } else if (type == Boolean.class) {
                field.set(label, Boolean.valueOf(value));
            } else {
                return false;
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean containsIdentity(List<?> list, Object value) {
        for (Object candidate : list) {
            if (candidate == value) return true;
        }
        return false;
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

    private static Field findField(Class<?> type, String name) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            try {
                Field field = current.getDeclaredField(name);
                try {
                    field.setAccessible(true);
                } catch (Throwable ignored) {
                    // Invocation may still succeed for public fields.
                }
                return field;
            } catch (NoSuchFieldException ignored) {
                // Walk up the hierarchy.
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private void log(String message) {
        if (log != null) log.accept(message);
    }
}
