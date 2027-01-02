package ai.opencode.ide.jetbrains.ketraterm;

import org.junit.Test;
import com.intellij.ui.LayeredIcon;
import com.intellij.util.ui.EmptyIcon;

import javax.swing.Icon;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import java.awt.Component;
import java.awt.Graphics;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.ComponentListener;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class OpenCodeTabLabelAlignerTest {

    enum CenterizerType {
        BOTH,
        HORIZONTAL,
        VERTICAL
    }

    /** Class simple name ends with Centerizer, mirroring com.intellij.util.ui.Centerizer. */
    static final class FakeCenterizer extends JPanel {
        private CenterizerType type;

        FakeCenterizer(CenterizerType type) {
            this.type = type;
        }
    }

    /** Mirrors platform TabLabel: private isCentered field + placeholder Wrapper with Centerizer. */
    static class FakeTabLabel extends JPanel {
        private boolean isCentered;
        private final JPanel labelPlaceholder = new JPanel();
        FakeCenterizer centerizer;
        int setAlignmentCalls;
        boolean leftAligned;

        FakeTabLabel(boolean centered) {
            centerizer = new FakeCenterizer(centered ? CenterizerType.BOTH : CenterizerType.VERTICAL);
            labelPlaceholder.add(centerizer);
            isCentered = centered;
            leftAligned = !centered;
        }

        public void setAlignmentToCenter(boolean toCenter) {
            if (isCentered != toCenter) {
                setAlignmentCalls++;
                isCentered = toCenter;
                leftAligned = !toCenter;
                replaceCenterizer(toCenter);
            }
        }

        private void replaceCenterizer(boolean centered) {
            labelPlaceholder.removeAll();
            centerizer = new FakeCenterizer(centered ? CenterizerType.BOTH : CenterizerType.VERTICAL);
            labelPlaceholder.add(centerizer);
        }

        /** Simulates a platform/SingleRowLayout that replaced the placeholder with centered content. */
        void forceCenteredContent() {
            replaceCenterizer(true);
            isCentered = true;
            leftAligned = false;
        }

        boolean isCenteredField() {
            return isCentered;
        }

        int componentListenerCount() {
            return getComponentListeners().length;
        }
    }

    /** Mirrors a TabLabel without a readable/writable isCentered field (lock unavailable). */
    static final class FakeUnlockableTabLabel extends JPanel {
        private boolean centeredState;
        private final JPanel labelPlaceholder = new JPanel();
        FakeCenterizer centerizer;
        int setAlignmentCalls;
        boolean leftAligned;

        FakeUnlockableTabLabel() {
            centerizer = new FakeCenterizer(CenterizerType.BOTH);
            labelPlaceholder.add(centerizer);
            centeredState = true;
            leftAligned = false;
        }

        public void setAlignmentToCenter(boolean toCenter) {
            if (centeredState != toCenter) {
                setAlignmentCalls++;
                centeredState = toCenter;
                leftAligned = !toCenter;
                replaceCenterizer(toCenter);
            }
        }

        private void replaceCenterizer(boolean centered) {
            labelPlaceholder.removeAll();
            centerizer = new FakeCenterizer(centered ? CenterizerType.BOTH : CenterizerType.VERTICAL);
            labelPlaceholder.add(centerizer);
        }

        void forceCenteredContent() {
            replaceCenterizer(true);
            centeredState = true;
            leftAligned = false;
        }

        int componentListenerCount() {
            return getComponentListeners().length;
        }
    }

    static final class FakeTabInfo {
        final Object file;
        final JComponent label;
        Icon icon;
        final boolean propagateIconToLabel;
        final java.beans.PropertyChangeSupport changeSupport = new java.beans.PropertyChangeSupport(this);
        int setIconCalls;

        FakeTabInfo(Object file, JComponent label, Icon icon, boolean propagateIconToLabel) {
            this.file = file;
            this.label = label;
            this.icon = icon;
            this.propagateIconToLabel = propagateIconToLabel;
        }

        public java.beans.PropertyChangeSupport getChangeSupport() {
            return changeSupport;
        }

        public Icon getIcon() {
            return icon;
        }

        public void setIcon(Icon icon) {
            Icon old = this.icon;
            if (java.util.Objects.equals(old, icon)) return;
            setIconCalls++;
            this.icon = icon;
            if (propagateIconToLabel && label instanceof IconFakeTabLabel) {
                ((IconFakeTabLabel) label).setIcon(icon);
            }
            changeSupport.firePropertyChange("icon", old, icon);
        }
    }

    static final class FakeColoredComponent extends JComponent {
        private Icon icon;
        int setIconCalls;

        public Icon getIcon() {
            return icon;
        }

        public void setIcon(Icon icon) {
            setIconCalls++;
            this.icon = icon;
        }
    }

    static final class IconFakeTabLabel extends FakeTabLabel {
        final FakeColoredComponent labelComponent = new FakeColoredComponent();
        int tabLabelSetIconCalls;

        IconFakeTabLabel(boolean centered, Icon displayedIcon) {
            super(centered);
            labelComponent.icon = displayedIcon;
        }

        public JComponent getLabelComponent() {
            return labelComponent;
        }

        public void setIcon(Icon icon) {
            tabLabelSetIconCalls++;
            labelComponent.setIcon(icon);
        }
    }

    static final class FakeEditorTabs extends JPanel {
        final Map<Object, FakeTabInfo> infos = new HashMap<>();

        void putLabel(Object file, JComponent label) {
            infos.put(file, new FakeTabInfo(file, label, null, true));
        }

        void putLabelWithIcon(Object file, JComponent label, Icon icon, boolean propagate) {
            infos.put(file, new FakeTabInfo(file, label, icon, propagate));
        }

        public Object findInfo(Object file) {
            return infos.get(file);
        }

        public Object getTabLabel(Object info) {
            return info instanceof FakeTabInfo ? ((FakeTabInfo) info).label : null;
        }

        int componentListenerCount() {
            return getComponentListeners().length;
        }

        int hierarchyListenerCount() {
            return getHierarchyListeners().length;
        }
    }

    private static void onEdt(Runnable action) throws Exception {
        if (SwingUtilities.isEventDispatchThread()) {
            action.run();
        } else {
            SwingUtilities.invokeAndWait(action);
        }
    }

    private static void flushEdt() throws Exception {
        SwingUtilities.invokeAndWait(() -> {});
    }

    private static void fireComponent(JComponent component, int eventId) {
        for (ComponentListener listener : component.getComponentListeners()) {
            if (eventId == ComponentEvent.COMPONENT_RESIZED) {
                listener.componentResized(new ComponentEvent(component, eventId));
            } else if (eventId == ComponentEvent.COMPONENT_MOVED) {
                listener.componentMoved(new ComponentEvent(component, eventId));
            } else if (eventId == ComponentEvent.COMPONENT_SHOWN) {
                listener.componentShown(new ComponentEvent(component, eventId));
            } else if (eventId == ComponentEvent.COMPONENT_HIDDEN) {
                listener.componentHidden(new ComponentEvent(component, eventId));
            }
        }
    }

    @Test
    public void alignsOnceLocksAndDoesNotRewriteWhenAlreadyLeft() throws Exception {
        final Object file = "OpenCode(4096)";
        final FakeEditorTabs tabs = new FakeEditorTabs();
        final FakeTabLabel label = new FakeTabLabel(true);
        tabs.putLabel(file, label);
        final OpenCodeTabLabelAligner aligner = new OpenCodeTabLabelAligner();

        onEdt(() -> {
            aligner.sync(Collections.singletonList(file), Collections.singletonList(tabs));
            // sync only queues one deferred EDT verification; no synchronous write.
            assertFalse(label.leftAligned);
            assertEquals(0, label.setAlignmentCalls);
            assertEquals(1, aligner.trackedTargetCount());
            assertEquals(1, aligner.tabsListenerCount(tabs));
            assertTrue(tabs.componentListenerCount() >= 1);
            assertTrue(tabs.hierarchyListenerCount() >= 1);
        });
        flushEdt();

        onEdt(() -> {
            assertTrue(label.leftAligned);
            assertEquals(1, label.setAlignmentCalls);
            assertTrue(label.isCenteredField());
            assertTrue(aligner.isLabelTracked(label));
            assertEquals(1, aligner.labelListenerCount(label));
            assertEquals(1, label.componentListenerCount());
            assertEquals(1, aligner.correctionCount(file, tabs));
            assertEquals(1, aligner.verificationRuns());

            // Repeat verification triggered by label and tabs events: already left -> no rewrite.
            fireComponent(label, ComponentEvent.COMPONENT_RESIZED);
            fireComponent(tabs, ComponentEvent.COMPONENT_RESIZED);
        });
        flushEdt();

        onEdt(() -> {
            assertTrue(label.leftAligned);
            assertEquals(1, label.setAlignmentCalls);
            assertEquals(1, aligner.correctionCount(file, tabs));
            assertEquals(2, aligner.verificationRuns());

            // Platform setAlignmentToCenter(true) on later layout is a no-op because of the lock.
            label.setAlignmentToCenter(true);
            assertTrue(label.leftAligned);
            assertEquals(1, label.setAlignmentCalls);
        });
    }

    @Test
    public void alreadyLeftAlignedOnlyFillsLockFieldWithoutCallingSetAlignment() throws Exception {
        final Object file = "OpenCode(4096)";
        final FakeEditorTabs tabs = new FakeEditorTabs();
        final FakeTabLabel label = new FakeTabLabel(false); // VERTICAL but isCentered=false
        tabs.putLabel(file, label);
        final OpenCodeTabLabelAligner aligner = new OpenCodeTabLabelAligner();

        onEdt(() -> aligner.sync(Collections.singletonList(file), Collections.singletonList(tabs)));
        flushEdt();

        onEdt(() -> {
            assertTrue(label.leftAligned);
            assertEquals(0, label.setAlignmentCalls);
            assertTrue(label.isCenteredField());
            assertEquals(0, aligner.correctionCount(file, tabs));
            assertTrue(aligner.isLabelTracked(label));
        });
    }

    @Test
    public void tabsResizeEventsCoalesceIntoOneDeferredVerificationWithoutSynchronousWrite()
            throws Exception {
        final Object file = "OpenCode(4096)";
        final FakeEditorTabs tabs = new FakeEditorTabs();
        final FakeTabLabel label = new FakeTabLabel(true);
        tabs.putLabel(file, label);
        final OpenCodeTabLabelAligner aligner = new OpenCodeTabLabelAligner();

        onEdt(() -> aligner.sync(Collections.singletonList(file), Collections.singletonList(tabs)));
        flushEdt();
        final int runsAfterInitial = aligner.verificationRuns();
        final int callsAfterInitial = label.setAlignmentCalls;

        onEdt(() -> {
            label.forceCenteredContent();
            fireComponent(tabs, ComponentEvent.COMPONENT_RESIZED);
            fireComponent(tabs, ComponentEvent.COMPONENT_MOVED);
            fireComponent(tabs, ComponentEvent.COMPONENT_SHOWN);
            fireComponent(tabs, ComponentEvent.COMPONENT_HIDDEN);
            // Listener callbacks must not write alignment or run verification synchronously.
            assertFalse(label.leftAligned);
            assertEquals(callsAfterInitial, label.setAlignmentCalls);
            assertEquals(runsAfterInitial, aligner.verificationRuns());
        });
        flushEdt();

        onEdt(() -> {
            assertTrue(label.leftAligned);
            assertEquals(callsAfterInitial + 1, label.setAlignmentCalls);
            assertEquals("multiple resize events coalesce into one verification run",
                    runsAfterInitial + 1, aligner.verificationRuns());
        });
    }

    @Test
    public void replacedLabelSwapsListenerAndAlignsNewLabel() throws Exception {
        final Object file = "OpenCode(4096)";
        final FakeEditorTabs tabs = new FakeEditorTabs();
        final FakeTabLabel oldLabel = new FakeTabLabel(true);
        tabs.putLabel(file, oldLabel);
        final OpenCodeTabLabelAligner aligner = new OpenCodeTabLabelAligner();

        onEdt(() -> aligner.sync(Collections.singletonList(file), Collections.singletonList(tabs)));
        flushEdt();
        onEdt(() -> {
            assertTrue(oldLabel.leftAligned);
            assertEquals(1, oldLabel.setAlignmentCalls);
            assertTrue(aligner.isLabelTracked(oldLabel));
            assertEquals(1, oldLabel.componentListenerCount());
            assertEquals(1, aligner.trackedTargetCount());
        });

        // Platform rebuilds the OpenCode tab label; tabs still reports the same file.
        final FakeTabLabel newLabel = new FakeTabLabel(true);
        onEdt(() -> {
            tabs.putLabel(file, newLabel);
            fireComponent(tabs, ComponentEvent.COMPONENT_RESIZED);
            assertEquals("old label untouched until deferred verification",
                    1, oldLabel.setAlignmentCalls);
            assertEquals(0, newLabel.setAlignmentCalls);
        });
        flushEdt();

        onEdt(() -> {
            // Old label listener removed; new label listener installed and left-aligned once.
            assertFalse(aligner.isLabelTracked(oldLabel));
            assertEquals(0, oldLabel.componentListenerCount());
            assertTrue(aligner.isLabelTracked(newLabel));
            assertEquals(1, newLabel.componentListenerCount());
            assertTrue(newLabel.leftAligned);
            assertEquals(1, newLabel.setAlignmentCalls);
            assertTrue(newLabel.isCenteredField());
            assertEquals(1, aligner.trackedTargetCount());
            assertEquals(1, aligner.tabsListenerCount(tabs));
            // Old label's content was not rewritten again.
            assertEquals(1, oldLabel.setAlignmentCalls);
        });
    }

    @Test
    public void repeatedRecenteringDisablesOnlyThatLabelAndNewLabelResetsCounter() throws Exception {
        final Object file = "OpenCode(4096)";
        final FakeEditorTabs tabs = new FakeEditorTabs();
        final FakeUnlockableTabLabel oldLabel = new FakeUnlockableTabLabel();
        tabs.putLabel(file, oldLabel);
        final List<String> logs = new ArrayList<>();
        final OpenCodeTabLabelAligner aligner = new OpenCodeTabLabelAligner(logs::add);

        onEdt(() -> aligner.sync(Collections.singletonList(file), Collections.singletonList(tabs)));
        flushEdt();
        onEdt(() -> {
            assertTrue(oldLabel.leftAligned);
            assertEquals(1, oldLabel.setAlignmentCalls);
            assertEquals(1, aligner.correctionCount(file, tabs));
            assertEquals(1, oldLabel.componentListenerCount());
        });

        // Repeated platform re-centering with no lock field: cap -> disable this label.
        for (int i = 0; i < 3; i++) {
            onEdt(() -> {
                oldLabel.forceCenteredContent();
                fireComponent(tabs, ComponentEvent.COMPONENT_RESIZED);
            });
            flushEdt();
        }
        onEdt(() -> {
            assertFalse(aligner.isLabelTracked(oldLabel));
            assertEquals(0, oldLabel.componentListenerCount());
            assertFalse(oldLabel.leftAligned);
            assertEquals(3, oldLabel.setAlignmentCalls);
            assertEquals(1, aligner.tabsListenerCount(tabs));
            assertTrue(logs.stream().anyMatch(s -> s.contains("disabled for this label")));

            // A disabled label is not rewritten by further tabs events.
            fireComponent(tabs, ComponentEvent.COMPONENT_SHOWN);
        });
        flushEdt();
        onEdt(() -> assertEquals(3, oldLabel.setAlignmentCalls));

        // Rebuilt label instance: counters reset and the new label is aligned again.
        final FakeUnlockableTabLabel newLabel = new FakeUnlockableTabLabel();
        onEdt(() -> {
            tabs.putLabel(file, newLabel);
            fireComponent(tabs, ComponentEvent.COMPONENT_RESIZED);
        });
        flushEdt();
        onEdt(() -> {
            assertTrue(newLabel.leftAligned);
            assertEquals(1, newLabel.setAlignmentCalls);
            assertEquals(1, newLabel.componentListenerCount());
            assertTrue(aligner.isLabelTracked(newLabel));
            assertEquals(1, aligner.correctionCount(file, tabs));
            assertEquals(3, oldLabel.setAlignmentCalls);
        });
    }

    @Test
    public void closeReleaseAndStaleSyncRemoveOnlyOwnListenersAndInvalidatePendingTask()
            throws Exception {
        final Object file = "OpenCode(4096)";
        final FakeEditorTabs tabs = new FakeEditorTabs();
        final FakeTabLabel label = new FakeTabLabel(true);
        tabs.putLabel(file, label);
        final ComponentListener userTabsListener = new ComponentAdapter() {};
        tabs.addComponentListener(userTabsListener);
        final OpenCodeTabLabelAligner aligner = new OpenCodeTabLabelAligner();

        onEdt(() -> {
            aligner.sync(Collections.singletonList(file), Collections.singletonList(tabs));
            // releaseAll before the queued verification executes invalidates the pending task.
            aligner.releaseAll();
        });
        flushEdt();
        onEdt(() -> {
            assertFalse(label.leftAligned);
            assertEquals(0, label.setAlignmentCalls);
            assertEquals(0, label.componentListenerCount());
            assertEquals(0, aligner.trackedTargetCount());
            assertEquals(0, aligner.tabsListenerCount(tabs));
            assertEquals(0, aligner.verificationRuns());
            // User-installed listener on tabs is preserved.
            assertEquals(1, tabs.componentListenerCount());
            assertSame(userTabsListener, tabs.getComponentListeners()[0]);
        });

        // Normal sync, then open file/tabs removed: stale cleanup removes label/tabs listeners.
        onEdt(() -> aligner.sync(Collections.singletonList(file), Collections.singletonList(tabs)));
        flushEdt();
        onEdt(() -> {
            assertTrue(aligner.isLabelTracked(label));
            assertTrue(label.leftAligned);
            assertEquals(1, label.componentListenerCount());
            assertEquals(1, aligner.tabsListenerCount(tabs));
            aligner.sync(Collections.emptyList(), Collections.emptyList());
        });
        flushEdt();
        onEdt(() -> {
            assertFalse(aligner.isLabelTracked(label));
            assertEquals(0, label.componentListenerCount());
            assertEquals(0, aligner.trackedTargetCount());
            assertEquals(0, aligner.tabsListenerCount(tabs));
            assertEquals("only user tabs listener remains", 1, tabs.componentListenerCount());
            assertSame(userTabsListener, tabs.getComponentListeners()[0]);
        });
    }

    @Test
    public void ordinaryLabelsAreNeverTouched() throws Exception {
        final Object openCodeFile = "OpenCode(4096)";
        final Object ordinaryFile = "README.md";
        final FakeEditorTabs tabs = new FakeEditorTabs();
        final FakeTabLabel openCodeLabel = new FakeTabLabel(true);
        final FakeTabLabel ordinaryLabel = new FakeTabLabel(true);
        tabs.putLabel(openCodeFile, openCodeLabel);
        tabs.putLabel(ordinaryFile, ordinaryLabel);
        final ComponentListener ordinaryUserListener = new ComponentAdapter() {};
        ordinaryLabel.addComponentListener(ordinaryUserListener);
        final OpenCodeTabLabelAligner aligner = new OpenCodeTabLabelAligner();

        onEdt(() -> aligner.sync(
                Collections.singletonList(openCodeFile),
                Arrays.asList(tabs)));
        flushEdt();

        onEdt(() -> {
            assertTrue(openCodeLabel.leftAligned);
            assertEquals(1, openCodeLabel.setAlignmentCalls);
            assertEquals(1, openCodeLabel.componentListenerCount());

            assertFalse(ordinaryLabel.leftAligned);
            assertEquals(0, ordinaryLabel.setAlignmentCalls);
            assertFalse(aligner.isLabelTracked(ordinaryLabel));
            assertEquals(0, aligner.labelListenerCount(ordinaryLabel));
            assertEquals(1, ordinaryLabel.componentListenerCount());
            assertSame(ordinaryUserListener, ordinaryLabel.getComponentListeners()[0]);
        });
    }

    static final class RealIcon implements Icon {
        private final int width;
        private final int height;

        RealIcon(int width, int height) {
            this.width = width;
            this.height = height;
        }

        @Override
        public void paintIcon(Component c, Graphics g, int x, int y) {
            // Test icon; never painted in headless tests.
        }

        @Override
        public int getIconWidth() {
            return width;
        }

        @Override
        public int getIconHeight() {
            return height;
        }
    }

    @Test
    public void emptyPlaceholderIconDetectionOnlyMatchesEmptyOrEmptyLayeredIcons() {
        RealIcon real = new RealIcon(16, 16);
        assertTrue(OpenCodeTabLabelAligner.isEmptyPlaceholderIcon(EmptyIcon.ICON_16));
        assertTrue(OpenCodeTabLabelAligner.isEmptyPlaceholderIcon(new LayeredIcon(EmptyIcon.ICON_16)));
        assertTrue(OpenCodeTabLabelAligner.isEmptyPlaceholderIcon(
                new LayeredIcon(new Icon[]{EmptyIcon.ICON_16, null})));
        assertTrue(OpenCodeTabLabelAligner.isEmptyPlaceholderIcon(
                new LayeredIcon(new Icon[]{EmptyIcon.ICON_16, EmptyIcon.ICON_16})));

        assertFalse(OpenCodeTabLabelAligner.isEmptyPlaceholderIcon(
                new LayeredIcon(EmptyIcon.ICON_16, real)));
        assertFalse(OpenCodeTabLabelAligner.isEmptyPlaceholderIcon(real));
        assertFalse(OpenCodeTabLabelAligner.isEmptyPlaceholderIcon(null));
    }

    @Test
    public void clearsEmptyTabInfoAndLabelIconOnceAndIsIdempotentWhenNull() throws Exception {
        final Object file = "OpenCode(4097)";
        final FakeEditorTabs tabs = new FakeEditorTabs();
        final IconFakeTabLabel label =
                new IconFakeTabLabel(true, new LayeredIcon(EmptyIcon.ICON_16));
        tabs.putLabelWithIcon(file, label, EmptyIcon.ICON_16, true);
        final FakeTabInfo info = tabs.infos.get(file);
        final List<String> logs = new ArrayList<>();
        final OpenCodeTabLabelAligner aligner = new OpenCodeTabLabelAligner(logs::add);

        onEdt(() -> aligner.sync(Collections.singletonList(file), Collections.singletonList(tabs)));
        flushEdt();

        onEdt(() -> {
            // TabInfo.setIcon(null) drives the platform property update which clears the label.
            assertNull(info.getIcon());
            assertEquals(1, info.setIconCalls);
            assertNull(label.labelComponent.getIcon());
            assertEquals(1, label.tabLabelSetIconCalls);
            assertEquals("fallback direct label clear must not run when platform already updated",
                    1, label.tabLabelSetIconCalls);
            assertTrue(label.leftAligned);
            assertEquals(1, label.setAlignmentCalls);
            assertTrue(logs.stream().anyMatch(s -> s.contains("cleared empty icon placeholder")));

            // Icon already null: further verifications must not write the icon again.
            fireComponent(tabs, ComponentEvent.COMPONENT_RESIZED);
        });
        flushEdt();

        onEdt(() -> {
            assertNull(info.getIcon());
            assertEquals(1, info.setIconCalls);
            assertNull(label.labelComponent.getIcon());
            assertEquals(1, label.tabLabelSetIconCalls);
            assertEquals(1, label.setAlignmentCalls);
        });
    }

    @Test
    public void fallsBackToLabelSetIconWhenTabInfoDoesNotPropagate() throws Exception {
        final Object file = "OpenCode(4097)";
        final FakeEditorTabs tabs = new FakeEditorTabs();
        final IconFakeTabLabel label =
                new IconFakeTabLabel(true, new LayeredIcon(EmptyIcon.ICON_16));
        tabs.putLabelWithIcon(file, label, EmptyIcon.ICON_16, false);
        final FakeTabInfo info = tabs.infos.get(file);
        final OpenCodeTabLabelAligner aligner = new OpenCodeTabLabelAligner();

        onEdt(() -> aligner.sync(Collections.singletonList(file), Collections.singletonList(tabs)));
        flushEdt();

        onEdt(() -> {
            assertNull(info.getIcon());
            assertEquals(1, info.setIconCalls);
            assertNull(label.labelComponent.getIcon());
            assertEquals(1, label.tabLabelSetIconCalls);
            assertTrue(label.leftAligned);
        });
    }

    @Test
    public void realIconOrLayeredRealIconIsNeverCleared() throws Exception {
        final Object file = "OpenCode(4097)";
        final FakeEditorTabs tabs = new FakeEditorTabs();
        final RealIcon real = new RealIcon(16, 16);
        final Icon realLayered = new LayeredIcon(EmptyIcon.ICON_16, real);
        final IconFakeTabLabel label = new IconFakeTabLabel(true, realLayered);
        tabs.putLabelWithIcon(file, label, realLayered, true);
        final FakeTabInfo info = tabs.infos.get(file);
        final OpenCodeTabLabelAligner aligner = new OpenCodeTabLabelAligner();

        onEdt(() -> aligner.sync(Collections.singletonList(file), Collections.singletonList(tabs)));
        flushEdt();

        onEdt(() -> {
            assertSame(realLayered, info.getIcon());
            assertEquals(0, info.setIconCalls);
            assertSame(realLayered, label.labelComponent.getIcon());
            assertEquals(0, label.tabLabelSetIconCalls);
            // Alignment still applies independently.
            assertTrue(label.leftAligned);
        });

        // Stale EmptyIcon in TabInfo must not clear a label that already displays a real icon.
        final Object file2 = "OpenCode(4098)";
        final IconFakeTabLabel label2 = new IconFakeTabLabel(true, realLayered);
        tabs.putLabelWithIcon(file2, label2, EmptyIcon.ICON_16, true);
        final FakeTabInfo info2 = tabs.infos.get(file2);
        onEdt(() -> aligner.sync(Arrays.asList(file, file2), Collections.singletonList(tabs)));
        flushEdt();
        onEdt(() -> {
            assertSame(EmptyIcon.ICON_16, info2.getIcon());
            assertEquals(0, info2.setIconCalls);
            assertSame(realLayered, label2.labelComponent.getIcon());
            assertEquals(0, label2.tabLabelSetIconCalls);
        });
    }

    @Test
    public void repeatedEmptyIconRestorationIsClearedEveryTime() throws Exception {
        final Object file = "OpenCode(4097)";
        final FakeEditorTabs tabs = new FakeEditorTabs();
        final IconFakeTabLabel label =
                new IconFakeTabLabel(true, new LayeredIcon(EmptyIcon.ICON_16));
        tabs.putLabelWithIcon(file, label, EmptyIcon.ICON_16, true);
        final FakeTabInfo info = tabs.infos.get(file);
        final List<String> logs = new ArrayList<>();
        final OpenCodeTabLabelAligner aligner = new OpenCodeTabLabelAligner(logs::add);

        onEdt(() -> aligner.sync(Collections.singletonList(file), Collections.singletonList(tabs)));
        flushEdt();
        onEdt(() -> {
            assertNull(info.getIcon());
            assertNull(label.labelComponent.getIcon());
            assertEquals(1, info.setIconCalls);
        });

        // Platform legitimately recomputes EmptyIcon again and again (5+ times); every recurrence
        // must be cleared idempotently and never permanently disable icon clearing.
        for (int i = 0; i < 5; i++) {
            final int expectedInfoSetsBefore = info.setIconCalls;
            final int expectedVerificationRunsBefore = aligner.verificationRuns();
            onEdt(() -> {
                info.icon = EmptyIcon.ICON_16;
                label.setIcon(new LayeredIcon(EmptyIcon.ICON_16));
                info.changeSupport.firePropertyChange("icon", null, EmptyIcon.ICON_16);
                // Property change callback only schedules a coalesced EDT task.
                assertEquals(expectedVerificationRunsBefore, aligner.verificationRuns());
                assertNotNull(label.labelComponent.getIcon());
            });
            flushEdt();
            onEdt(() -> {
                assertNull(info.getIcon());
                assertNull(label.labelComponent.getIcon());
                assertEquals(expectedInfoSetsBefore + 1, info.setIconCalls);
                assertEquals(expectedVerificationRunsBefore + 1, aligner.verificationRuns());
                assertFalse(logs.stream().anyMatch(s -> s.contains("icon clearing disabled")));
            });
        }
        // No further pending verification runs after our own clear (self icon events suppressed).
        final int runsAfterClears = aligner.verificationRuns();
        flushEdt();
        onEdt(() -> {
            assertEquals(runsAfterClears, aligner.verificationRuns());
            assertNull(info.getIcon());
            assertNull(label.labelComponent.getIcon());
        });

        // Label/TabInfo rebuild is also handled.
        final IconFakeTabLabel newLabel =
                new IconFakeTabLabel(true, new LayeredIcon(EmptyIcon.ICON_16));
        onEdt(() -> {
            tabs.putLabelWithIcon(file, newLabel, EmptyIcon.ICON_16, true);
            fireComponent(tabs, ComponentEvent.COMPONENT_RESIZED);
        });
        flushEdt();
        onEdt(() -> {
            FakeTabInfo newInfo = tabs.infos.get(file);
            assertNull(newInfo.getIcon());
            assertNull(newLabel.labelComponent.getIcon());
            assertEquals(1, newInfo.setIconCalls);
            assertTrue(newLabel.leftAligned);
        });
    }

    @Test
    public void iconPropertyChangeSchedulesCoalescedVerificationAndDisposeStopsIt()
            throws Exception {
        final Object file = "OpenCode(4097)";
        final FakeEditorTabs tabs = new FakeEditorTabs();
        final IconFakeTabLabel label =
                new IconFakeTabLabel(true, new LayeredIcon(EmptyIcon.ICON_16));
        tabs.putLabelWithIcon(file, label, EmptyIcon.ICON_16, true);
        final FakeTabInfo info = tabs.infos.get(file);
        final OpenCodeTabLabelAligner aligner = new OpenCodeTabLabelAligner();

        onEdt(() -> aligner.sync(Collections.singletonList(file), Collections.singletonList(tabs)));
        flushEdt();
        onEdt(() -> {
            assertNull(info.getIcon());
            assertNull(label.labelComponent.getIcon());
            assertEquals(1, info.changeSupport.getPropertyChangeListeners("icon").length);
            assertEquals(1, aligner.verificationRuns());
        });

        // Multiple platform icon writes before the EDT task runs coalesce into one verification.
        onEdt(() -> {
            label.setIcon(new LayeredIcon(EmptyIcon.ICON_16));
            info.icon = EmptyIcon.ICON_16;
            info.changeSupport.firePropertyChange("icon", null, EmptyIcon.ICON_16);
            info.icon = EmptyIcon.ICON_16;
            info.changeSupport.firePropertyChange("icon", null, EmptyIcon.ICON_16);
            assertEquals(1, aligner.verificationRuns());
            // Callback did not clear synchronously.
            assertNotNull(label.labelComponent.getIcon());
        });
        flushEdt();
        onEdt(() -> {
            assertEquals(2, aligner.verificationRuns());
            info.icon = null;
            label.setIcon(null);
            // Now restore EmptyIcon to test next-cycle event scheduling after a real clear.
            info.icon = EmptyIcon.ICON_16;
            label.setIcon(new LayeredIcon(EmptyIcon.ICON_16));
            info.changeSupport.firePropertyChange("icon", null, EmptyIcon.ICON_16);
        });
        flushEdt();
        onEdt(() -> {
            assertEquals(3, aligner.verificationRuns());
            assertNull(info.getIcon());
            assertNull(label.labelComponent.getIcon());

            // Dispose/close removes the TabInfo icon listener and invalidates pending work.
            aligner.sync(Collections.emptyList(), Collections.emptyList());
            assertEquals(0, info.changeSupport.getPropertyChangeListeners("icon").length);
        });

        final int runsAfterDispose = aligner.verificationRuns();
        onEdt(() -> {
            info.icon = EmptyIcon.ICON_16;
            info.changeSupport.firePropertyChange("icon", null, EmptyIcon.ICON_16);
        });
        flushEdt();
        onEdt(() -> {
            assertEquals("removed TabInfo listener must not schedule verification",
                    runsAfterDispose, aligner.verificationRuns());
            assertSame(EmptyIcon.ICON_16, info.getIcon());
        });
    }
}
