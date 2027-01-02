package ai.opencode.ide.jetbrains.ketraterm;

import org.junit.Test;

import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import java.awt.event.ComponentEvent;
import java.awt.event.ComponentListener;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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

        CenterizerType type() {
            return type;
        }
    }

    /** Mirrors platform TabLabel: private isCentered field + placeholder Wrapper loading Centerizer. */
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

    /** Mirrors a future TabLabel without a readable isCentered field (lock unavailable). */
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

    private static void fireComponentListener(JComponent component, int eventId) {
        for (ComponentListener listener : component.getComponentListeners()) {
            if (eventId == ComponentEvent.COMPONENT_RESIZED) {
                listener.componentResized(new ComponentEvent(component, eventId));
            } else if (eventId == ComponentEvent.COMPONENT_MOVED) {
                listener.componentMoved(new ComponentEvent(component, eventId));
            } else if (eventId == ComponentEvent.COMPONENT_SHOWN) {
                listener.componentShown(new ComponentEvent(component, eventId));
            }
        }
    }

    @Test
    public void findsAndAlignsOnlyOpenCodeLabelThroughFindInfoChain() throws Exception {
        final FakeEditorTabs openCodeTabs = new FakeEditorTabs();
        final FakeTabLabel openCodeLabel = new FakeTabLabel(true);
        openCodeTabs.putLabel("OpenCode(4096)", openCodeLabel);

        final FakeEditorTabs ordinaryTabs = new FakeEditorTabs();
        final FakeTabLabel ordinaryLabel = new FakeTabLabel(true);
        ordinaryTabs.putLabel("README.md", ordinaryLabel);
        final ComponentListener userListener = new java.awt.event.ComponentAdapter() {};
        ordinaryLabel.addComponentListener(userListener);

        final OpenCodeTabLabelAligner aligner = new OpenCodeTabLabelAligner();

        onEdt(() -> {
            aligner.sync(
                    Collections.singletonList("OpenCode(4096)"),
                    Arrays.asList(openCodeTabs, ordinaryTabs));
            // sync() only queues one deferred EDT verification; no synchronous alignment write.
            assertFalse(openCodeLabel.leftAligned);
            assertEquals(0, openCodeLabel.setAlignmentCalls);
        });
        flushEdt();

        // Deferred verification aligned only the OpenCode label and locked its scoped flag.
        onEdt(() -> {
            assertTrue(openCodeLabel.leftAligned);
            assertEquals(1, openCodeLabel.setAlignmentCalls);
            assertTrue(openCodeLabel.isCenteredField());
            assertEquals(1, aligner.trackedCount());
            assertTrue(aligner.isTracked(openCodeLabel));
            assertEquals(1, openCodeLabel.componentListenerCount());

            // The platform may call setAlignmentToCenter(true) on every layout; the lock makes it
            // a no-op so the label stays left aligned without additional writes.
            openCodeLabel.setAlignmentToCenter(true);
            assertTrue(openCodeLabel.leftAligned);
            assertEquals(1, openCodeLabel.setAlignmentCalls);

            // Ordinary labels are never touched and keep their own listeners.
            assertFalse(ordinaryLabel.leftAligned);
            assertEquals(0, ordinaryLabel.setAlignmentCalls);
            assertFalse(aligner.isTracked(ordinaryLabel));
            assertEquals(1, ordinaryLabel.componentListenerCount());
            assertSame(userListener, ordinaryLabel.getComponentListeners()[0]);
        });
    }

    @Test
    public void componentListenerOnlySchedulesCoalescedTaskAndRechecksOwnership() throws Exception {
        final FakeEditorTabs tabs = new FakeEditorTabs();
        final FakeTabLabel label = new FakeTabLabel(true);
        tabs.putLabel("OpenCode(4096)", label);
        final OpenCodeTabLabelAligner aligner = new OpenCodeTabLabelAligner();

        onEdt(() -> aligner.sync(Collections.singletonList("OpenCode(4096)"), Collections.singletonList(tabs)));
        flushEdt();
        final int callsAfterInitial = label.setAlignmentCalls;

        // Simulate platform replacing the placeholder with centered content and firing events
        // multiple times. Listener callbacks must not write alignment synchronously.
        onEdt(() -> {
            label.forceCenteredContent();
            int callsBeforeEvents = label.setAlignmentCalls;
            fireComponentListener(label, ComponentEvent.COMPONENT_RESIZED);
            fireComponentListener(label, ComponentEvent.COMPONENT_MOVED);
            fireComponentListener(label, ComponentEvent.COMPONENT_SHOWN);
            assertFalse(label.leftAligned);
            assertEquals("listener callbacks must not write alignment synchronously",
                    callsBeforeEvents, label.setAlignmentCalls);
        });
        flushEdt();
        onEdt(() -> {
            assertTrue("one coalesced verification fixes the label", label.leftAligned);
            assertEquals(callsAfterInitial + 1, label.setAlignmentCalls);
            assertEquals(2, aligner.correctionCount(label));
        });

        // Once the file is no longer mapped to this label (tab moved/recreated), the deferred
        // task must drop tracking and remove our listener instead of writing to it.
        final int callsBeforeMove = label.setAlignmentCalls;
        onEdt(() -> {
            tabs.labels.remove("OpenCode(4096)");
            label.forceCenteredContent();
            fireComponentListener(label, ComponentEvent.COMPONENT_RESIZED);
        });
        flushEdt();
        onEdt(() -> {
            assertFalse(aligner.isTracked(label));
            assertEquals(0, aligner.trackedCount());
            assertEquals(callsBeforeMove, label.setAlignmentCalls);
        });
    }

    @Test
    public void cleanupRemovesOnlyAlignerListenersAndInvalidatesPendingTask() throws Exception {
        final FakeEditorTabs tabs = new FakeEditorTabs();
        final FakeTabLabel label = new FakeTabLabel(true);
        tabs.putLabel("OpenCode(4096)", label);
        final OpenCodeTabLabelAligner aligner = new OpenCodeTabLabelAligner();

        onEdt(() -> {
            // releaseAll before the queued verification executes invalidates pending work.
            aligner.sync(Collections.singletonList("OpenCode(4096)"), Collections.singletonList(tabs));
            aligner.releaseAll();
        });
        flushEdt();
        onEdt(() -> {
            assertFalse(aligner.isTracked(label));
            assertEquals(0, label.setAlignmentCalls);
            assertFalse(label.leftAligned);
            assertEquals(0, label.componentListenerCount());
        });

        // Normal sync then close: listener removed when label leaves the OpenCode set.
        onEdt(() -> aligner.sync(Collections.singletonList("OpenCode(4096)"), Collections.singletonList(tabs)));
        flushEdt();
        onEdt(() -> {
            assertTrue(aligner.isTracked(label));
            assertEquals(1, label.componentListenerCount());
            aligner.sync(Collections.emptyList(), Collections.singletonList(tabs));
        });
        flushEdt();
        onEdt(() -> {
            assertFalse(aligner.isTracked(label));
            assertEquals(0, label.componentListenerCount());
        });
    }

    @Test
    public void repeatedPlatformRecenteringDisablesPathAfterCapWithoutPolling() throws Exception {
        final FakeEditorTabs tabs = new FakeEditorTabs();
        final FakeUnlockableTabLabel label = new FakeUnlockableTabLabel();
        tabs.putLabel("OpenCode(4096)", label);
        final OpenCodeTabLabelAligner aligner = new OpenCodeTabLabelAligner();

        onEdt(() -> aligner.sync(Collections.singletonList("OpenCode(4096)"), Collections.singletonList(tabs)));
        flushEdt();
        onEdt(() -> {
            assertTrue(label.leftAligned);
            assertEquals(1, aligner.correctionCount(label));
            assertEquals(1, label.setAlignmentCalls);
        });

        // Simulate repeated platform re-centering with no readable lock field. The aligner
        // corrects up to the cap and then disables this label (not a polling/forced relayout path).
        for (int i = 0; i < 3; i++) {
            onEdt(() -> {
                label.forceCenteredContent();
                fireComponentListener(label, ComponentEvent.COMPONENT_RESIZED);
            });
            flushEdt();
        }
        onEdt(() -> {
            assertFalse("path must disable instead of fighting forever", aligner.isTracked(label));
            assertFalse(label.leftAligned);
            assertEquals(3, label.setAlignmentCalls);
            assertEquals(0, label.componentListenerCount());
        });
    }
}
