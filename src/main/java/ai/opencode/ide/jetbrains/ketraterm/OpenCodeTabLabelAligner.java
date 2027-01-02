package ai.opencode.ide.jetbrains.ketraterm;

import java.awt.Component;
import java.awt.Container;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.ComponentListener;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import javax.swing.JComponent;
import javax.swing.SwingUtilities;

/**
 * Left-aligns only the OpenCode editor tab labels.
 *
 * Platform {@code TabLabel} centers its content by default and
 * {@code SingleRowLayout.applyTabLayout()} re-applies
 * {@code setAlignmentToCenter(tabs.isEditorTabs() && strategy.isToCenterTextWhenStretched())}
 * on later layouts. This helper locates each OpenCode label through
 * {@code JBTabsImpl.findInfo(file) -> getTabLabel(info)} from the existing {@code ChromeTracker}
 * evaluation flow and reconciles the tracked label set.
 *
 * All alignment writes happen in one coalesced deferred EDT task (scheduled with
 * {@link SwingUtilities#invokeLater}), never synchronously inside ComponentListener callbacks.
 * Before writing, the task re-verifies that the label still belongs to the current OpenCode
 * file/tab component, and that its placeholder content is not already left aligned. After
 * writing {@code setAlignmentToCenter(false)} the per-label private {@code TabLabel.isCentered}
 * flag is locked to {@code true} so later platform {@code setAlignmentToCenter(true)} calls are
 * no-ops while the placeholder stays VERTICAL. If the field lock is unavailable and the platform
 * repeatedly re-centers the label, corrections are capped; after the cap the label is untracked
 * (path disabled, no polling, no forced relayout). Only labels discovered for OpenCode files are
 * tracked and cleaned up.
 */
final class OpenCodeTabLabelAligner {
    private static final int MAX_CORRECTIONS_PER_LABEL = 3;

    private static final class LabelTarget {
        final Object file;
        final JComponent tabs;

        LabelTarget(Object file, JComponent tabs) {
            this.file = file;
            this.tabs = tabs;
        }
    }

    private static final class TrackedLabel {
        final JComponent label;
        ComponentListener listener;
        int corrections;

        TrackedLabel(JComponent label) {
            this.label = label;
        }
    }

    private final Map<JComponent, TrackedLabel> tracked = new IdentityHashMap<>();
    private final Map<JComponent, LabelTarget> targets = new IdentityHashMap<>();
    private List<Object> currentFiles = Collections.emptyList();
    private long generation;
    private boolean verificationScheduled;
    private final Consumer<String> log;

    OpenCodeTabLabelAligner() {
        this(null);
    }

    OpenCodeTabLabelAligner(Consumer<String> log) {
        this.log = log;
    }

    /**
     * Reconciles tracked labels with the current OpenCode files and editor tab components.
     * Must be called on the EDT from the existing chrome evaluation flow. No alignment write or
     * layout request is performed synchronously here; one coalesced verification task is queued.
     */
    synchronized void sync(List<?> openCodeFiles, List<?> tabsComponents) {
        IdentityHashMap<JComponent, LabelTarget> found = new IdentityHashMap<>();
        List<Object> files = new ArrayList<>();
        if (openCodeFiles != null) {
            files.addAll(openCodeFiles);
            if (tabsComponents != null) {
                for (Object tabsObject : tabsComponents) {
                    if (!(tabsObject instanceof JComponent)) continue;
                    JComponent tabs = (JComponent) tabsObject;
                    for (Object file : openCodeFiles) {
                        if (file == null) continue;
                        JComponent label = findLabel(tabs, file);
                        if (label == null) continue;
                        if (!found.containsKey(label)) {
                            found.put(label, new LabelTarget(file, tabs));
                        }
                    }
                }
            }
        }

        currentFiles = files;
        targets.clear();
        targets.putAll(found);

        for (JComponent label : found.keySet()) {
            ensureTracked(label);
        }

        List<JComponent> stale = new ArrayList<>();
        for (JComponent label : tracked.keySet()) {
            if (!found.containsKey(label)) stale.add(label);
        }
        for (JComponent label : stale) {
            untrack(label);
            log("stopped aligning closed/moved OpenCode tab label");
        }

        if (!tracked.isEmpty()) {
            scheduleVerification();
        }
    }

    /** Removes only the ComponentListeners installed by this aligner and invalidates queued work. */
    synchronized void releaseAll() {
        generation++;
        verificationScheduled = false;
        targets.clear();
        currentFiles = Collections.emptyList();
        List<JComponent> labels = new ArrayList<>(tracked.keySet());
        for (JComponent label : labels) untrack(label);
    }

    synchronized int trackedCount() {
        return tracked.size();
    }

    synchronized boolean isTracked(JComponent label) {
        return label != null && tracked.containsKey(label);
    }

    synchronized int correctionCount(JComponent label) {
        TrackedLabel state = label == null ? null : tracked.get(label);
        return state == null ? 0 : state.corrections;
    }

    private void ensureTracked(JComponent label) {
        TrackedLabel state = tracked.get(label);
        if (state != null) return;
        state = new TrackedLabel(label);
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
        state.listener = listener;
        tracked.put(label, state);
        try {
            label.addComponentListener(listener);
        } catch (Throwable t) {
            log("could not install tab label component listener: " + t);
        }
    }

    private void untrack(JComponent label) {
        TrackedLabel state = tracked.remove(label);
        targets.remove(label);
        if (state == null || state.listener == null) return;
        try {
            label.removeComponentListener(state.listener);
        } catch (Throwable ignored) {
            // Label may already be disposed.
        }
    }

    /**
     * Registers at most one pending EDT verification task. Listener callbacks and sync() only call
     * this method; all alignment writes happen later inside {@link #runVerification(long)}.
     */
    private synchronized void scheduleVerification() {
        if (verificationScheduled) return;
        verificationScheduled = true;
        final long scheduledGeneration = generation;
        try {
            SwingUtilities.invokeLater(() -> runVerification(scheduledGeneration));
        } catch (Throwable t) {
            verificationScheduled = false;
            log("could not schedule tab label verification: " + t);
        }
    }

    private synchronized void runVerification(long scheduledGeneration) {
        if (scheduledGeneration != generation) return;
        verificationScheduled = false;
        if (tracked.isEmpty()) return;
        List<JComponent> labels = new ArrayList<>(tracked.keySet());
        for (JComponent label : labels) {
            TrackedLabel state = tracked.get(label);
            if (state == null) continue;
            LabelTarget target = targets.get(label);
            if (target == null || !containsCurrentFile(target.file)) {
                untrack(label);
                log("dropped alignment tracking for stale OpenCode label");
                continue;
            }
            if (findLabel(target.tabs, target.file) != label) {
                untrack(label);
                log("dropped alignment tracking for recreated/moved OpenCode label");
                continue;
            }
            enforceOnEdt(label, state);
        }
    }

    private boolean containsCurrentFile(Object file) {
        for (Object candidate : currentFiles) {
            if (candidate == file) return true;
            if (candidate != null && candidate.equals(file)) return true;
        }
        return false;
    }

    private void enforceOnEdt(JComponent label, TrackedLabel state) {
        Boolean leftAligned = isLeftAligned(label);
        boolean locked = Boolean.TRUE.equals(readCenteredFlag(label));
        if (Boolean.TRUE.equals(leftAligned)) {
            // Already the VERTICAL (left aligned) Centerizer: only keep the scoped field lock so
            // later platform setAlignmentToCenter(true) calls stay no-ops. No alignment write or
            // layout request is performed here.
            if (!locked) writeCenteredFlag(label, true);
            return;
        }
        if (locked && leftAligned == null) {
            // Field lock is active and the placeholder shape could not be inspected; keep the
            // lock without rewriting alignment on every event.
            return;
        }
        state.corrections++;
        if (state.corrections > MAX_CORRECTIONS_PER_LABEL) {
            untrack(label);
            log("OpenCode tab label was repeatedly re-centered; alignment path disabled");
            return;
        }
        if (setAlignmentToCenter(label, false)) {
            writeCenteredFlag(label, true);
        }
    }

    static JComponent findLabel(JComponent tabs, Object file) {
        if (tabs == null || file == null) return null;
        Object info = invokeCompatible(tabs, "findInfo", file);
        if (info == null) return null;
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
                // Try the next candidate.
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
