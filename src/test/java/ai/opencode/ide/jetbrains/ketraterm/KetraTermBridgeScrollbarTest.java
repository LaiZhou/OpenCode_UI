package ai.opencode.ide.jetbrains.ketraterm;

import com.intellij.openapi.Disposable;
import com.intellij.openapi.util.Disposer;
import org.junit.Test;

import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollBar;
import javax.swing.SwingUtilities;
import java.awt.BorderLayout;
import java.awt.Component;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class KetraTermBridgeScrollbarTest {

    /** Test scrollbar whose simple class name ends in JBScrollBar. */
    public static final class FakeJBScrollBar extends JScrollBar {
        public FakeJBScrollBar() {
            super(JScrollBar.VERTICAL);
        }
    }

    public static final class FakeContent {
        private String title;

        public FakeContent(String title) {
            this.title = title;
        }

        public String getDisplayName() {
            return title;
        }

        void setDisplayName(String title) {
            this.title = title;
        }
    }

    public static final class FakeTab {
        private final Object session = new Object();

        public Object getSession() {
            return session;
        }
    }

    public static final class FakePane {
        private final Component component;
        private final Object tab;

        public FakePane(Component component, Object tab) {
            this.component = component;
            this.tab = tab;
        }

        public Component getComponent() {
            return component;
        }

        public Object getTab() {
            return tab;
        }
    }

    /** Mirrors KetraTerm's Kotlin internal mangled method name. */
    public static final class FakeTerminalService {
        private Component expectedChild;
        private Object pane;

        void map(Component child, Object pane) {
            this.expectedChild = child;
            this.pane = pane;
        }

        public Object paneForComponent$fake_service(Component component) {
            return component == expectedChild ? pane : null;
        }
    }

    private static final class PaneFixture {
        final JPanel container = new JPanel(new BorderLayout());
        final JPanel paneComponent = new JPanel(new BorderLayout());
        final FakeJBScrollBar scrollBar = new FakeJBScrollBar();
        final FakePane pane;
        final FakeTerminalService service = new FakeTerminalService();

        PaneFixture() {
            paneComponent.add(new JPanel(), BorderLayout.CENTER);
            paneComponent.add(scrollBar, BorderLayout.EAST);
            pane = new FakePane(paneComponent, new FakeTab());
            service.map(paneComponent, pane);
        }

        void addStartingPlaceholder() {
            container.add(new JLabel("Starting terminal..."), BorderLayout.CENTER);
        }
    }

    private static void onEdt(Runnable action) throws Exception {
        if (SwingUtilities.isEventDispatchThread()) {
            action.run();
        } else {
            SwingUtilities.invokeAndWait(action);
        }
    }

    private static void assertScrollbarRemoved(java.awt.Container paneComponent, JScrollBar scrollBar) {
        assertNull("EAST scrollbar must be detached from the pane tree", scrollBar.getParent());
        assertEquals("pane keeps only the CENTER terminal area", 1, paneComponent.getComponentCount());
        assertEquals(paneComponent, paneComponent.getComponent(0).getParent());
        assertFalse(java.util.Arrays.asList(paneComponent.getComponents()).contains(scrollBar));
    }

    @Test
    public void delayedMountRemovesEastScrollbarBeforeLayoutAndKeepsModel() throws Exception {
        final PaneFixture f = new PaneFixture();
        f.addStartingPlaceholder();
        final KetraTermBridge.EmbeddedScrollbarHandler handler =
                new KetraTermBridge.EmbeddedScrollbarHandler(f.service, f.container, message -> {});

        onEdt(() -> {
            // Placeholder alone is not completion; watcher keeps listening.
            assertFalse(handler.start(null));
            assertTrue(handler.isListening());
            assertFalse(handler.isResolved());

            // Simulate replaceContent(container, pane.component) on EDT.
            f.container.removeAll();
            f.container.add(f.paneComponent, BorderLayout.CENTER);

            assertTrue(handler.isResolved());
            assertFalse(handler.isListening());
            assertScrollbarRemoved(f.paneComponent, f.scrollBar);
            assertFalse(f.scrollBar.isVisible());
            assertEquals(f.paneComponent, handler.getMountedPane());
            assertEquals(f.scrollBar, handler.getTargetScrollbar());
        });
    }

    @Test
    public void alreadyMountedPaneIsHandledImmediately() throws Exception {
        final PaneFixture f = new PaneFixture();
        f.container.add(f.paneComponent, BorderLayout.CENTER);
        final KetraTermBridge.EmbeddedScrollbarHandler handler =
                new KetraTermBridge.EmbeddedScrollbarHandler(f.service, f.container, message -> {});

        onEdt(() -> {
            assertTrue(handler.start(null));
            assertTrue(handler.isResolved());
            assertFalse(handler.isListening());
            assertScrollbarRemoved(f.paneComponent, f.scrollBar);
            assertEquals(f.scrollBar, handler.getTargetScrollbar());
        });
    }

    @Test
    public void focusReentryWhileListeningIsIdempotent() throws Exception {
        final PaneFixture f = new PaneFixture();
        f.addStartingPlaceholder();
        final KetraTermBridge.EmbeddedScrollbarHandler handler =
                new KetraTermBridge.EmbeddedScrollbarHandler(f.service, f.container, message -> {});

        onEdt(() -> {
            handler.start(null);
            handler.start(null); // focus re-entry / registerEmbeddedComponent repeat
            assertTrue(handler.isListening());
            f.container.removeAll();
            f.container.add(f.paneComponent, BorderLayout.CENTER);
            assertTrue(handler.isResolved());
            assertScrollbarRemoved(f.paneComponent, f.scrollBar);

            // Re-entering after resolution and detach/reattach of the same pane is a no-op.
            assertTrue(handler.start(null));
            f.container.remove(f.paneComponent);
            f.container.add(f.paneComponent, BorderLayout.CENTER);
            assertTrue(handler.isResolved());
            assertScrollbarRemoved(f.paneComponent, f.scrollBar);
            assertEquals(f.paneComponent, handler.getMountedPane());
        });
    }

    @Test
    public void startupFailureContentIsNotMistakenForPaneAndWatcherStops() throws Exception {
        final PaneFixture f = new PaneFixture();
        f.addStartingPlaceholder();
        final FakeContent content = new FakeContent("OpenCode");
        final KetraTermBridge.EmbeddedScrollbarHandler handler =
                new KetraTermBridge.EmbeddedScrollbarHandler(f.service, f.container, content, message -> {});

        onEdt(() -> {
            handler.start(null);
            assertTrue(handler.isListening());

            // showStartupFailure rewrites the host content title and swaps in a failure view.
            content.setDisplayName("OpenCode failed");
            JPanel failure = new JPanel(new BorderLayout());
            failure.add(new JLabel("Terminal failed"), BorderLayout.NORTH);
            f.container.removeAll();
            f.container.add(failure, BorderLayout.CENTER);

            assertFalse(handler.isResolved());
            assertFalse(handler.isListening());
            assertTrue(handler.isReleased());
            assertNull(handler.getTargetScrollbar());

            // Fail-closed: a later pane mount is not handled by a lingering/recursive fallback.
            f.container.removeAll();
            f.container.add(f.paneComponent, BorderLayout.CENTER);
            assertFalse(handler.isResolved());
            assertSame(f.paneComponent, f.scrollBar.getParent());
            assertTrue(f.scrollBar.isVisible());
            assertEquals(2, f.paneComponent.getComponentCount());
        });
    }

    @Test
    public void lateStartupPlaceholderDoesNotAbortWatcherAndPaneMountsWithoutEastBeforeFirstLayout()
            throws Exception {
        final PaneFixture f = new PaneFixture();
        // Container starts empty (handler armed before placeholder is added asynchronously).
        final FakeContent content = new FakeContent("OpenCode");
        final KetraTermBridge.EmbeddedScrollbarHandler handler =
                new KetraTermBridge.EmbeddedScrollbarHandler(f.service, f.container, content, message -> {});
        final boolean[] firstLayoutSawRemoved = new boolean[1];
        final boolean[] layoutSeen = new boolean[1];
        final javax.swing.BoundedRangeModel rangeModel = f.scrollBar.getModel();
        rangeModel.setMaximum(500);
        rangeModel.setExtent(40);
        rangeModel.setValue(120);

        final JPanel center = new JPanel();
        final JPanel paneComponent = new JPanel(new BorderLayout()) {
            @Override
            public void doLayout() {
                if (!layoutSeen[0]) {
                    layoutSeen[0] = true;
                    firstLayoutSawRemoved[0] = f.scrollBar.getParent() == null
                            && ((BorderLayout) getLayout()).getLayoutComponent(BorderLayout.EAST) == null;
                }
                super.doLayout();
            }
        };
        paneComponent.add(center, BorderLayout.CENTER);
        paneComponent.add(f.scrollBar, BorderLayout.EAST);
        final FakePane pane = new FakePane(paneComponent, new FakeTab());
        f.service.map(paneComponent, pane);

        onEdt(() -> {
            assertSame(paneComponent, f.scrollBar.getParent());
            assertFalse(handler.start(null));
            assertTrue(handler.isListening());

            // Late startup placeholder (same structural view as KetraTermTerminalStartupView.starting).
            JPanel placeholder = new JPanel(new BorderLayout());
            placeholder.add(new JLabel("Starting OpenCode..."), BorderLayout.NORTH);
            placeholder.add(new JLabel("Preparing local terminal session."), BorderLayout.CENTER);
            f.container.add(placeholder, BorderLayout.CENTER);

            assertFalse(handler.isResolved());
            assertFalse(handler.isReleased());
            assertTrue(handler.isListening());
            assertSame(paneComponent, f.scrollBar.getParent());
            assertTrue(f.scrollBar.isVisible());

            // Real KetraTerm pane replaces the placeholder asynchronously.
            f.container.removeAll();
            f.container.add(paneComponent, BorderLayout.CENTER);

            assertTrue(handler.isResolved());
            assertFalse(handler.isListening());
            assertFalse(handler.isReleased());
            assertScrollbarRemoved(paneComponent, f.scrollBar);
            assertSame(rangeModel, f.scrollBar.getModel());
            assertEquals(500, f.scrollBar.getModel().getMaximum());
            assertEquals(120, f.scrollBar.getModel().getValue());
            assertNull(((BorderLayout) paneComponent.getLayout()).getLayoutComponent(BorderLayout.EAST));

            // First layout already observes no EAST slot; CENTER takes the full width.
            assertFalse(layoutSeen[0]);
            paneComponent.setSize(300, 200);
            paneComponent.doLayout();
            assertTrue(layoutSeen[0]);
            assertTrue("EAST scrollbar must be removed before the pane's first layout",
                    firstLayoutSawRemoved[0]);
            assertNull(f.scrollBar.getParent());
            assertEquals(300, center.getWidth());
            assertEquals(1, paneComponent.getComponentCount());
        });
    }

    @Test
    public void removedEastScrollbarStaysOutOfLayoutWhenViewportPublishSetsVisibleAgain()
            throws Exception {
        final PaneFixture f = new PaneFixture();
        final JPanel center = new JPanel();
        f.paneComponent.removeAll();
        f.paneComponent.add(center, BorderLayout.CENTER);
        f.paneComponent.add(f.scrollBar, BorderLayout.EAST);
        f.service.map(f.paneComponent, f.pane);
        f.container.add(f.paneComponent, BorderLayout.CENTER);
        final KetraTermBridge.EmbeddedScrollbarHandler handler =
                new KetraTermBridge.EmbeddedScrollbarHandler(f.service, f.container, message -> {});

        onEdt(() -> {
            assertTrue(handler.start(null));
            assertScrollbarRemoved(f.paneComponent, f.scrollBar);

            // Emulate SwingScrollbarAdapter.publish(): unconditionally flips isVisible back to true
            // and revalidates/re-lays out the pane. A detached scrollbar cannot re-occupy EAST.
            f.scrollBar.setVisible(true);
            assertTrue(f.scrollBar.isVisible());
            f.paneComponent.revalidate();
            f.paneComponent.setSize(300, 200);
            f.paneComponent.doLayout();

            assertScrollbarRemoved(f.paneComponent, f.scrollBar);
            assertNull(((BorderLayout) f.paneComponent.getLayout())
                    .getLayoutComponent(BorderLayout.EAST));
            assertEquals(300, center.getWidth());
            assertEquals(200, center.getHeight());
            assertSame(f.scrollBar, handler.getTargetScrollbar());
        });
    }

    @Test
    public void nonPaneContentWithUnknownHostStateKeepsWaitingUntilRelease() throws Exception {
        final PaneFixture f = new PaneFixture();
        final KetraTermBridge.EmbeddedScrollbarHandler handler =
                new KetraTermBridge.EmbeddedScrollbarHandler(f.service, f.container, message -> {});

        onEdt(() -> {
            handler.start(null);
            f.container.add(new JLabel("Starting..."), BorderLayout.CENTER);
            // Without a distinguishable host-state change, keep waiting (no false early release).
            assertTrue(handler.isListening());
            assertFalse(handler.isReleased());
            assertFalse(handler.isResolved());
            assertSame(f.paneComponent, f.scrollBar.getParent());
            assertTrue(f.scrollBar.isVisible());

            handler.release();
            assertFalse(handler.isListening());
            assertTrue(handler.isReleased());
            assertSame(f.paneComponent, f.scrollBar.getParent());
        });
    }

    @Test
    public void structurallyIncompatiblePaneStopsWatcherFailClosed() throws Exception {
        final PaneFixture f = new PaneFixture();
        f.addStartingPlaceholder();
        // EAST slot is a plain JScrollBar, not KetraTerm's JBScrollBar.
        final JPanel wrongPane = new JPanel(new BorderLayout());
        wrongPane.add(new JPanel(), BorderLayout.CENTER);
        final JScrollBar plainBar = new JScrollBar(JScrollBar.VERTICAL);
        wrongPane.add(plainBar, BorderLayout.EAST);
        final FakeTerminalService wrongService = new FakeTerminalService();
        wrongService.map(wrongPane, new FakePane(wrongPane, new FakeTab()));
        final KetraTermBridge.EmbeddedScrollbarHandler handler =
                new KetraTermBridge.EmbeddedScrollbarHandler(wrongService, f.container, message -> {});

        onEdt(() -> {
            handler.start(null);
            f.container.removeAll();
            f.container.add(wrongPane, BorderLayout.CENTER);
            assertFalse(handler.isResolved());
            assertTrue(handler.isReleased());
            assertFalse(handler.isListening());
            assertSame(wrongPane, plainBar.getParent());
            assertTrue(plainBar.isVisible());
        });
    }

    @Test
    public void paneForComponentMismatchOrMissingSessionStopsWatcher() throws Exception {
        final PaneFixture f = new PaneFixture();
        f.addStartingPlaceholder();
        final FakeTerminalService noSessionService = new FakeTerminalService();
        // Pane reports a different component than the direct child.
        JPanel otherComponent = new JPanel();
        Object foreignPane = new FakePane(otherComponent, new FakeTab());
        noSessionService.map(f.paneComponent, foreignPane);
        final KetraTermBridge.EmbeddedScrollbarHandler handler =
                new KetraTermBridge.EmbeddedScrollbarHandler(noSessionService, f.container, message -> {});

        onEdt(() -> {
            handler.start(null);
            f.container.removeAll();
            f.container.add(f.paneComponent, BorderLayout.CENTER);
            assertFalse(handler.isResolved());
            assertTrue(handler.isReleased());
            assertSame(f.paneComponent, f.scrollBar.getParent());
            assertTrue(f.scrollBar.isVisible());
        });
    }

    @Test
    public void closeReleaseStopsListenerBeforePaneMount() throws Exception {
        final PaneFixture f = new PaneFixture();
        f.addStartingPlaceholder();
        final KetraTermBridge.EmbeddedScrollbarHandler handler =
                new KetraTermBridge.EmbeddedScrollbarHandler(f.service, f.container, message -> {});

        onEdt(() -> {
            handler.start(null);
            handler.release(); // close()/detach()
            assertFalse(handler.isListening());
            assertTrue(handler.isReleased());
            f.container.removeAll();
            f.container.add(f.paneComponent, BorderLayout.CENTER);
            assertFalse(handler.isResolved());
            assertSame(f.paneComponent, f.scrollBar.getParent());
            assertTrue(f.scrollBar.isVisible());
        });
    }

    @Test
    public void projectDisposeReleasesListener() throws Exception {
        final PaneFixture f = new PaneFixture();
        f.addStartingPlaceholder();
        final KetraTermBridge.EmbeddedScrollbarHandler handler =
                new KetraTermBridge.EmbeddedScrollbarHandler(f.service, f.container, message -> {});

        final Disposable projectParent = Disposer.newDisposable("test-project");
        onEdt(() -> {
            handler.start(projectParent);
            assertTrue(handler.isListening());
            Disposer.dispose(projectParent);
            assertFalse(handler.isListening());
            assertTrue(handler.isReleased());
            f.container.removeAll();
            f.container.add(f.paneComponent, BorderLayout.CENTER);
            assertFalse(handler.isResolved());
            assertSame(f.paneComponent, f.scrollBar.getParent());
            assertTrue(f.scrollBar.isVisible());
        });
    }

    @Test
    public void ordinaryPaneInAnotherContainerIsNeverTouched() throws Exception {
        final PaneFixture watched = new PaneFixture();
        watched.addStartingPlaceholder();
        final PaneFixture ordinary = new PaneFixture();
        final KetraTermBridge.EmbeddedScrollbarHandler handler =
                new KetraTermBridge.EmbeddedScrollbarHandler(watched.service, watched.container, message -> {});

        onEdt(() -> {
            handler.start(null);
            // An ordinary KetraTerm pane mounted in its own container is outside this one-shot watch.
            ordinary.container.add(ordinary.paneComponent, BorderLayout.CENTER);
            assertSame(ordinary.paneComponent, ordinary.scrollBar.getParent());
            assertTrue(ordinary.scrollBar.isVisible());
            assertFalse(handler.isResolved());
            assertNull(handler.getTargetScrollbar());

            // Nested (non-direct) placement is not accepted as the fixed direct mount chain either.
            watched.container.removeAll();
            JPanel wrapper = new JPanel(new BorderLayout());
            wrapper.add(watched.paneComponent, BorderLayout.CENTER);
            watched.container.add(wrapper, BorderLayout.CENTER);
            assertFalse(handler.isResolved());
            assertSame(watched.paneComponent, watched.scrollBar.getParent());
            assertTrue(watched.scrollBar.isVisible());
            assertNotNull(ordinary.container.getComponent(0));
        });
    }
}
