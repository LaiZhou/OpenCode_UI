package ai.opencode.ide.jetbrains.ketraterm;

import org.junit.Test;

import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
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

    static final class FakeEditorTabs extends JPanel {
        final Map<Object, JComponent> labels = new HashMap<>();

        void putLabel(Object file, JComponent label) {
            labels.put(file, label);
        }

        public Object findInfo(Object file) {
            return labels.containsKey(file) ? file : null;
        }

        public Object getTabLabel(Object info) {
            return labels.get(info);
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
}
