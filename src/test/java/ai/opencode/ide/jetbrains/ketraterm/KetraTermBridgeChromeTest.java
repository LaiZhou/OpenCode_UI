package ai.opencode.ide.jetbrains.ketraterm;

import org.junit.Test;

import javax.swing.JPanel;
import javax.swing.border.Border;
import javax.swing.border.EmptyBorder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class KetraTermBridgeChromeTest {

    static class FakeSplitters extends JPanel {
        Object painter = new Object();
        int borderSetCalls;
        int revalidateCalls;
        int repaintCalls;

        @Override
        public void setBorder(Border border) {
            borderSetCalls++;
            super.setBorder(border);
        }

        @Override
        public void revalidate() {
            revalidateCalls++;
            super.revalidate();
        }

        @Override
        public void repaint() {
            repaintCalls++;
            super.repaint();
        }

        public Object getBorderPainter() {
            return painter;
        }

        public void setBorderPainter(Object painter) {
            this.painter = painter;
        }
    }

    static class FakeEditorTabs extends JPanel {
        boolean showBorder;
        int borderSetCalls;
        int showBorderSetCalls;
        int revalidateCalls;
        int repaintCalls;

        FakeEditorTabs(boolean showBorder) {
            this.showBorder = showBorder;
        }

        @Override
        public void setBorder(Border border) {
            borderSetCalls++;
            super.setBorder(border);
        }

        @Override
        public void revalidate() {
            revalidateCalls++;
            super.revalidate();
        }

        @Override
        public void repaint() {
            repaintCalls++;
            super.repaint();
        }

        public Boolean getShowBorder() {
            return showBorder;
        }

        public void setShowBorder(Boolean show) {
            showBorderSetCalls++;
            this.showBorder = show != null && show;
        }
    }

    private static final class Fixture {
        final FakeSplitters splitters = new FakeSplitters();
        final Object originalBorder = new Object();
        final Object originalPainter = new Object();
        final Object noopPainter = new Object();
        final Border splittersBorder = new EmptyBorder(2, 2, 2, 2);
        final Border tabsBorder = new EmptyBorder(1, 1, 1, 1);
        final KetraTermBridge.FullBleedEngine engine = new KetraTermBridge.FullBleedEngine(() -> noopPainter);

        Fixture() {
            splitters.setBorder(splittersBorder);
            splitters.painter = originalPainter;
            splitters.borderSetCalls = 0;
            splitters.revalidateCalls = 0;
            splitters.repaintCalls = 0;
        }

        FakeEditorTabs tabs(boolean showBorder) {
            FakeEditorTabs tabs = new FakeEditorTabs(showBorder);
            tabs.setBorder(tabsBorder);
            tabs.borderSetCalls = 0;
            return tabs;
        }

        KetraTermBridge.FullBleedEngine.Group group(
                Object windowKey, Object fileKey, boolean openCode, FakeEditorTabs tabs) {
            return new KetraTermBridge.FullBleedEngine.Group(splitters, windowKey, fileKey, openCode, tabs);
        }

        void evaluate(List<KetraTermBridge.FullBleedEngine.Group> groups) {
            engine.evaluate(groups, Collections.singletonList(splitters));
        }
    }

    @Test
    public void dedicatedOpenCodeAreaStripsSharedAndLocalChromeOnce() {
        Fixture f = new Fixture();
        FakeEditorTabs tabs = f.tabs(true);
        f.evaluate(Collections.singletonList(f.group("w1", "opencode-A", true, tabs)));

        assertNull(f.splitters.getBorder());
        assertSame(f.noopPainter, f.splitters.painter);
        assertNull(tabs.getBorder());
        assertFalse(tabs.showBorder);
        assertEquals(1, f.splitters.borderSetCalls);
        assertTrue(f.splitters.revalidateCalls >= 1);
        assertTrue(f.splitters.repaintCalls >= 1);
        assertEquals(1, tabs.borderSetCalls);
        assertEquals(1, tabs.showBorderSetCalls);
        assertTrue(tabs.revalidateCalls >= 1);
        assertTrue(tabs.repaintCalls >= 1);

        int splitterBorderCalls = f.splitters.borderSetCalls;
        int splitterRevalidate = f.splitters.revalidateCalls;
        int splitterRepaint = f.splitters.repaintCalls;
        int tabsBorderCalls = tabs.borderSetCalls;
        int tabsShowCalls = tabs.showBorderSetCalls;
        int tabsRevalidate = tabs.revalidateCalls;
        int tabsRepaint = tabs.repaintCalls;

        // Idle re-evaluation with unchanged state performs no writes and no repaint.
        f.evaluate(Collections.singletonList(f.group("w1", "opencode-A", true, tabs)));
        assertEquals(splitterBorderCalls, f.splitters.borderSetCalls);
        assertEquals(splitterRevalidate, f.splitters.revalidateCalls);
        assertEquals(splitterRepaint, f.splitters.repaintCalls);
        assertEquals(tabsBorderCalls, tabs.borderSetCalls);
        assertEquals(tabsShowCalls, tabs.showBorderSetCalls);
        assertEquals(tabsRevalidate, tabs.revalidateCalls);
        assertEquals(tabsRepaint, tabs.repaintCalls);
    }

    @Test
    public void mixedSplitKeepsSharedFrameAndOnlyStripsOpenCodeTabs() {
        Fixture f = new Fixture();
        FakeEditorTabs openCodeTabs = f.tabs(true);
        FakeEditorTabs normalTabs = f.tabs(true);
        List<KetraTermBridge.FullBleedEngine.Group> mixed = Arrays.asList(
                f.group("w1", "opencode-A", true, openCodeTabs),
                f.group("w2", "README.md", false, normalTabs));

        // Mixed from the start: shared frame untouched; only OpenCode's own tabs change.
        f.evaluate(mixed);
        assertSame(f.splittersBorder, f.splitters.getBorder());
        assertSame(f.originalPainter, f.splitters.painter);
        assertEquals(0, f.splitters.borderSetCalls);
        assertNull(openCodeTabs.getBorder());
        assertFalse(openCodeTabs.showBorder);
        assertSame(f.tabsBorder, normalTabs.getBorder());
        assertTrue(normalTabs.showBorder);
        assertEquals(0, normalTabs.borderSetCalls);
        assertEquals(0, normalTabs.showBorderSetCalls);

        // Both groups show OpenCode -> dedicated, shared stripped.
        f.evaluate(Arrays.asList(
                f.group("w1", "opencode-A", true, openCodeTabs),
                f.group("w2", "opencode-B", true, normalTabs)));
        assertNull(f.splitters.getBorder());
        assertSame(f.noopPainter, f.splitters.painter);
        assertNull(normalTabs.getBorder());
        assertFalse(normalTabs.showBorder);

        // Back to mixed -> shared original values restored; OpenCode group stays de-seamed.
        f.evaluate(mixed);
        assertSame(f.splittersBorder, f.splitters.getBorder());
        assertSame(f.originalPainter, f.splitters.painter);
        assertNull(openCodeTabs.getBorder());
        assertFalse(openCodeTabs.showBorder);
        // The former OpenCode group's tabs restore because it now selects an ordinary tab.
        assertSame(f.tabsBorder, normalTabs.getBorder());
        assertTrue(normalTabs.showBorder);
    }

    @Test
    public void openCodeToNormalToOpenCodeRestoresAndReappliesLocalState() {
        Fixture f = new Fixture();
        FakeEditorTabs tabs = f.tabs(true);

        f.evaluate(Collections.singletonList(f.group("w1", "opencode-A", true, tabs)));
        assertNull(tabs.getBorder());
        assertFalse(tabs.showBorder);

        f.evaluate(Collections.singletonList(f.group("w1", "notes.txt", false, tabs)));
        assertSame(f.tabsBorder, tabs.getBorder());
        assertTrue(tabs.showBorder);

        f.evaluate(Collections.singletonList(f.group("w1", "opencode-A", true, tabs)));
        assertNull(tabs.getBorder());
        assertFalse(tabs.showBorder);
    }

    @Test
    public void restoreDoesNotOverwriteLaterIdeOrThemeTakeover() {
        Fixture f = new Fixture();
        FakeEditorTabs tabs = f.tabs(true);
        f.evaluate(Collections.singletonList(f.group("w1", "opencode-A", true, tabs)));
        assertNull(tabs.getBorder());
        assertFalse(tabs.showBorder);

        // IDE/theme takes over both shared frame and local tabs while OpenCode is still selected.
        Border foreignSplittersBorder = new EmptyBorder(5, 5, 5, 5);
        Object foreignPainter = new Object();
        f.splitters.setBorder(foreignSplittersBorder);
        f.splitters.painter = foreignPainter;
        Border foreignTabsBorder = new EmptyBorder(3, 3, 3, 3);
        tabs.setBorder(foreignTabsBorder);
        tabs.showBorder = true;

        // Transition to ordinary tab: fields no longer equal our written values -> leave them.
        f.evaluate(Collections.singletonList(f.group("w1", "notes.txt", false, tabs)));
        assertSame(foreignSplittersBorder, f.splitters.getBorder());
        assertSame(foreignPainter, f.splitters.painter);
        assertSame(foreignTabsBorder, tabs.getBorder());
        assertTrue(tabs.showBorder);

        // Re-entering OpenCode re-leases the new originals and restores those later.
        f.evaluate(Collections.singletonList(f.group("w1", "opencode-A", true, tabs)));
        assertNull(f.splitters.getBorder());
        assertSame(f.noopPainter, f.splitters.painter);
        assertNull(tabs.getBorder());
        assertFalse(tabs.showBorder);
        f.evaluate(Collections.singletonList(f.group("w1", "notes.txt", false, tabs)));
        assertSame(foreignSplittersBorder, f.splitters.getBorder());
        assertSame(foreignPainter, f.splitters.painter);
        assertSame(foreignTabsBorder, tabs.getBorder());
        assertTrue(tabs.showBorder);
    }

    @Test
    public void closingOneOpenCodeOwnerKeepsSharedLeaseForRemainingOwner() {
        Fixture f = new Fixture();
        FakeEditorTabs tabsA = f.tabs(true);
        FakeEditorTabs tabsB = f.tabs(true);

        f.evaluate(Arrays.asList(
                f.group("w1", "opencode-A", true, tabsA),
                f.group("w2", "opencode-B", true, tabsB)));
        assertNull(f.splitters.getBorder());
        assertSame(f.noopPainter, f.splitters.painter);

        // Close owner A (its window/tabs disappear); owner B still selects OpenCode.
        f.evaluate(Collections.singletonList(f.group("w2", "opencode-B", true, tabsB)));
        assertNull(f.splitters.getBorder());
        assertSame(f.noopPainter, f.splitters.painter);
        assertNull(tabsB.getBorder());
        assertFalse(tabsB.showBorder);

        // Last owner leaves OpenCode -> shared original restored.
        f.evaluate(Collections.singletonList(f.group("w2", "README.md", false, tabsB)));
        assertSame(f.splittersBorder, f.splitters.getBorder());
        assertSame(f.originalPainter, f.splitters.painter);

        // Tabs A (closed host) restored its own lease when it left the OpenCode set.
        assertSame(f.tabsBorder, tabsA.getBorder());
        assertTrue(tabsA.showBorder);
    }

    @Test
    public void noOwnerRestoresSharedAndUncontrollableTabsAreSkipped() {
        Fixture f = new Fixture();
        FakeEditorTabs uncontrollable = null;
        f.evaluate(Collections.singletonList(f.group("w1", "opencode-A", true, uncontrollable)));
        assertNull(f.splitters.getBorder());
        assertSame(f.noopPainter, f.splitters.painter);

        // No groups / no owners -> shared restored.
        f.evaluate(Collections.emptyList());
        assertSame(f.splittersBorder, f.splitters.getBorder());
        assertSame(f.originalPainter, f.splitters.painter);

        // Sibling ordinary tabs are never modified when an OpenCode tab is uncontrollable.
        FakeEditorTabs normalTabs = f.tabs(true);
        f.evaluate(Arrays.asList(
                f.group("w1", "opencode-A", true, null),
                f.group("w2", "notes.txt", false, normalTabs)));
        assertSame(f.splittersBorder, f.splitters.getBorder());
        assertSame(f.tabsBorder, normalTabs.getBorder());
        assertTrue(normalTabs.showBorder);
    }

    @Test
    public void releaseAllRestoresOwnedSharedAndLocalFields() {
        Fixture f = new Fixture();
        FakeEditorTabs tabs = f.tabs(true);
        f.evaluate(Collections.singletonList(f.group("w1", "opencode-A", true, tabs)));
        assertNull(f.splitters.getBorder());
        assertNull(tabs.getBorder());

        f.engine.releaseAll(true);
        assertSame(f.splittersBorder, f.splitters.getBorder());
        assertSame(f.originalPainter, f.splitters.painter);
        assertSame(f.tabsBorder, tabs.getBorder());
        assertTrue(tabs.showBorder);
        // Idempotent second release does nothing further.
        f.engine.releaseAll(true);
        assertSame(f.splittersBorder, f.splitters.getBorder());
        assertSame(f.tabsBorder, tabs.getBorder());
    }
}
