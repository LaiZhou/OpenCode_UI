package ai.opencode.ide.jetbrains.ui;

import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.startup.StartupActivity;

/**
 * Minimal startup hook for the application-wide compact editor tabs owner. Every project startup
 * calls ensureStarted(); CompactEditorTabsService is an application service and internally
 * installs its UIManager override and listeners only once.
 */
public final class CompactEditorTabsStartupActivity implements StartupActivity, DumbAware {
    private static final Logger LOG = Logger.getInstance(CompactEditorTabsStartupActivity.class);

    @Override
    public void runActivity(Project project) {
        try {
            CompactEditorTabsService service =
                    CompactEditorTabsService.getInstance();
            if (service != null) service.ensureStarted();
        } catch (Throwable t) {
            LOG.debug("[OpenCode] Could not start compact editor tabs service: " + t.getMessage());
        }
    }
}
