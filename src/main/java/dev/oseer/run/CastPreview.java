package dev.oseer.run;

import dev.oseer.config.RunOverride;
import dev.oseer.config.UserConfig;

import java.util.List;
import java.util.Map;

/** Public door to {@link WorkflowPreview#overlayCast} for the dashboard and its tests. */
public final class CastPreview {
    private CastPreview() {}

    public static List<Map<String, Object>> of(UserConfig user, RunOverride overlay) {
        return WorkflowPreview.overlayCast(user, overlay == null ? RunOverride.NONE : overlay);
    }

    /** New-goal cast: draft inputs that are already known decide which stages are skipped. */
    public static List<Map<String, Object>> of(UserConfig user, RunOverride overlay,
                                                String risk, Boolean reviewOnly, Boolean visualRequired) {
        return WorkflowPreview.overlayCast(user, overlay == null ? RunOverride.NONE : overlay,
                risk, reviewOnly, visualRequired);
    }
}
