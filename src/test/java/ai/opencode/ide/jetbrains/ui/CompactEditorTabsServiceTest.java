package ai.opencode.ide.jetbrains.ui;

import com.intellij.util.ui.JBInsets;
import org.junit.Test;

import javax.swing.JPanel;
import javax.swing.UIDefaults;
import javax.swing.border.Border;
import java.awt.Insets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class CompactEditorTabsServiceTest {

    @Test
    public void eligibilityRequiresNewUiAndSupportedThemeFamily() {
        // New UI gating.
        assertFalse(CompactEditorTabsService.isEligible(false, "Islands Dark", "IslandsDark"));
        assertFalse(CompactEditorTabsService.isEligible(false, "Dark", null));
        assertTrue(CompactEditorTabsService.isEligible(true, "Islands Dark", "IslandsDark"));
        // Theme family matching rejects classic themes.
        assertTrue(CompactEditorTabsService.isEligible("Islands Dark", "IslandsDark"));
        assertTrue(CompactEditorTabsService.isEligible("Islands Light", "IslandsLight"));
        assertTrue(CompactEditorTabsService.isEligible("Islands Darcula", "IslandsDarcula"));
        assertTrue(CompactEditorTabsService.isEligible("Dark", null));
        assertTrue(CompactEditorTabsService.isEligible("Light", "ExpUI_Light"));
        assertTrue(CompactEditorTabsService.isEligible(null, "ExperimentalDark"));

        assertFalse(CompactEditorTabsService.isEligible("Darcula", "Darcula"));
        assertFalse(CompactEditorTabsService.isEligible("IntelliJ", "IntelliJ"));
        assertFalse(CompactEditorTabsService.isEligible("IntelliJ Light", "IntelliJ Light"));
        assertFalse(CompactEditorTabsService.isEligible("High Contrast", "HighContrast"));
        assertFalse(CompactEditorTabsService.isEligible("Classic Light", "ClassicLight"));
        assertFalse(CompactEditorTabsService.isEligible(null, null));
        assertFalse(CompactEditorTabsService.isEligible("", ""));
    }

    @Test
    public void compactInsetsMatchOfficialCompactValues() {
        JBInsets compact = CompactEditorTabsService.compactInsets();
        Insets unscaled = compact.getUnscaled();
        assertEquals(-2, unscaled.top);
        assertEquals(6, unscaled.left);
        assertEquals(-2, unscaled.bottom);
        assertEquals(4, unscaled.right);
        assertEquals(-2, compact.top);
        assertEquals(6, compact.left);
        assertEquals(-2, compact.bottom);
        assertEquals(4, compact.right);
    }

    @Test
    public void defaultsLeaseSavesRestoresAndDoesNotOverwriteForeignThemeValues() {
        UIDefaults defaults = new UIDefaults();
        Object themeOriginal = new Object();
        Object compact = CompactEditorTabsService.compactInsets();
        defaults.put(CompactEditorTabsService.TAB_INSETS_KEY, themeOriginal);

        CompactEditorTabsService.DefaultsLease lease =
                new CompactEditorTabsService.DefaultsLease(defaults, CompactEditorTabsService.TAB_INSETS_KEY);
        assertTrue(lease.apply(compact));
        assertTrue(lease.isOwned());
        assertTrue(lease.originalPresent());
        assertSame(themeOriginal, lease.original());
        assertSame(compact, defaults.get(CompactEditorTabsService.TAB_INSETS_KEY));

        // Re-applying the same effective value is a no-op (no refresh signal).
        assertFalse(lease.apply(compact));
        assertSame(compact, defaults.get(CompactEditorTabsService.TAB_INSETS_KEY));

        // Restore puts the saved original object back and releases ownership.
        assertTrue(lease.restore());
        assertFalse(lease.isOwned());
        assertSame(themeOriginal, defaults.get(CompactEditorTabsService.TAB_INSETS_KEY));
        assertFalse(lease.restore());

        // Apply on a new theme; if the theme has already replaced our value, restore must leave the
        // new theme value untouched (never write the old theme's original into the new theme).
        assertTrue(lease.apply(compact));
        Object newThemeValue = new Object();
        defaults.put(CompactEditorTabsService.TAB_INSETS_KEY, newThemeValue);
        assertFalse(lease.restore());
        assertSame(newThemeValue, defaults.get(CompactEditorTabsService.TAB_INSETS_KEY));

        // Applying again records the new theme value as the original to restore later.
        assertTrue(lease.apply(compact));
        assertSame(newThemeValue, lease.original());
        assertTrue(lease.restore());
        assertSame(newThemeValue, defaults.get(CompactEditorTabsService.TAB_INSETS_KEY));
    }

    @Test
    public void defaultsLeaseRecordsMissingKeyAndRemovesItOnRestore() {
        UIDefaults defaults = new UIDefaults();
        Object compact = CompactEditorTabsService.compactInsets();
        CompactEditorTabsService.DefaultsLease lease =
                new CompactEditorTabsService.DefaultsLease(defaults, CompactEditorTabsService.TAB_INSETS_KEY);
        assertFalse(defaults.containsKey(CompactEditorTabsService.TAB_INSETS_KEY));
        assertTrue(lease.apply(compact));
        assertFalse(lease.originalPresent());
        assertTrue(defaults.containsKey(CompactEditorTabsService.TAB_INSETS_KEY));
        assertTrue(lease.restore());
        assertFalse(defaults.containsKey(CompactEditorTabsService.TAB_INSETS_KEY));
    }

    static final class FakeTabs extends JPanel {
        Object decorator = new Object();
        int setDecoratorCalls;
        Object setDecoratorArg;
        int relayoutCalls;
        int revalidateAndRepaintCalls;
        int borderCalls;

        @Override
        public void setBorder(Border border) {
            borderCalls++;
            super.setBorder(border);
        }

        public Object getUiDecorator() {
            return decorator;
        }

        public Object setUiDecorator(Object decorator) {
            setDecoratorCalls++;
            setDecoratorArg = decorator;
            return this;
        }

        public void relayout$intellij_platform_ide(boolean forced, boolean layoutNow) {
            relayoutCalls++;
        }

        public void revalidateAndRepaint(boolean layoutNow) {
            revalidateAndRepaintCalls++;
        }
    }

    @Test
    public void refreshReappliesExistingDecoratorOnceWithoutTouchingBorders() {
        FakeTabs tabs = new FakeTabs();
        tabs.borderCalls = 0;
        Object decorator = tabs.decorator;
        assertTrue(CompactEditorTabsService.refreshTabsComponent(tabs));
        assertEquals(1, tabs.setDecoratorCalls);
        assertSame(decorator, tabs.setDecoratorArg);
        // setUiDecorator performs the single local decoration/relayout pass itself.
        assertEquals(0, tabs.relayoutCalls);
        assertEquals(0, tabs.revalidateAndRepaintCalls);
        assertEquals(0, tabs.borderCalls);
    }

    @Test
    public void refreshFallsBackToLocalRelayoutWhenDecoratorUnavailable() {
        FakeTabs tabs = new FakeTabs();
        tabs.decorator = null;
        tabs.borderCalls = 0;
        assertFalse(CompactEditorTabsService.refreshTabsComponent(tabs));
        assertEquals(0, tabs.setDecoratorCalls);
        assertEquals(1, tabs.relayoutCalls);
        assertEquals(0, tabs.revalidateAndRepaintCalls);
        assertEquals(0, tabs.borderCalls);
    }

    @Test
    public void refreshFallsBackToRevalidateAndRepaintWithoutRelayoutMethod() {
        JPanel plain = new JPanel();
        assertFalse(CompactEditorTabsService.refreshTabsComponent(plain));
    }

    @Test
    public void yieldedLeaseDoesNotWriteOverAnotherWriter() {
        UIDefaults defaults = new UIDefaults();
        Object compact = CompactEditorTabsService.compactInsets();
        Object otherWriter = new Object();
        CompactEditorTabsService.DefaultsLease lease =
                new CompactEditorTabsService.DefaultsLease(defaults, CompactEditorTabsService.TAB_INSETS_KEY);
        assertTrue(lease.apply(compact));
        defaults.put(CompactEditorTabsService.TAB_INSETS_KEY, otherWriter);
        lease.yieldOwnership();
        assertFalse(lease.isOwned());
        assertSame(otherWriter, defaults.get(CompactEditorTabsService.TAB_INSETS_KEY));
        assertFalse(lease.restore());
        assertSame(otherWriter, defaults.get(CompactEditorTabsService.TAB_INSETS_KEY));
    }
}
