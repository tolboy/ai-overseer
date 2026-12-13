package dev.oseer.run;

import dev.oseer.config.RunOverride;
import dev.oseer.config.UserConfig;
import dev.oseer.core.Maps;
import dev.oseer.json.Json;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What the person asked of a run that stopped during preparation, so a {@code replan} plans
 * again on the same terms: plan only or build too, the mode and spending limits, how many
 * reviewers, and the models chosen per stage. A stop that forgot them let a trusted replan of a
 * plan-only run go on to pay writers, with the default budget, on the default models.
 */
public record PlanIntent(boolean draftOnly, String mode, Long maxRoleRuns, Double maxCostUsd,
                         int reviewers, RunOverride override) {
    public static final String KEY = "intent";

    public PlanIntent {
        override = override == null ? RunOverride.NONE : override;
    }

    public static PlanIntent of(DoCommand.Options options, UserConfig user, RunOverride override) {
        int reviewers = user == null || user.policy() == null || user.policy().workflow() == null ? 0
                : UserConfig.reviewersIn(user.policy().workflow().toList());
        return new PlanIntent(options.draftOnly(), options.mode(), options.maxRoleRuns(), options.maxCostUsd(),
                reviewers, override);
    }

    public Map<String, Object> toMap() {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("draft_only", draftOnly);
        if (mode != null) value.put("mode", mode);
        if (maxRoleRuns != null) value.put("max_role_runs", maxRoleRuns);
        if (maxCostUsd != null) value.put("max_cost_usd", maxCostUsd);
        if (reviewers > 0) value.put("reviewers", (long) reviewers);
        if (!override.isEmpty()) value.put("run_override", override.toMap());
        return value;
    }

    /** The intent a stop recorded, or {@code null} for a stop from before intents were kept. */
    public static PlanIntent fromSummary(Map<String, Object> summary) {
        if (summary == null || !(summary.get(KEY) instanceof Map<?, ?> raw)) return null;
        Map<String, Object> value = Maps.copyMap(raw);
        Long calls = value.get("max_role_runs") instanceof Number n ? n.longValue() : null;
        Double cost = value.get("max_cost_usd") instanceof Number n ? n.doubleValue() : null;
        int reviewers = value.get("reviewers") instanceof Number n ? n.intValue() : 0;
        RunOverride override = value.get("run_override") instanceof Map<?, ?> chosen
                ? RunOverride.fromMap(Maps.copyMap(chosen)) : RunOverride.NONE;
        return new PlanIntent(Boolean.TRUE.equals(value.get("draft_only")),
                value.get("mode") instanceof String m ? m : null, calls, cost, reviewers, override);
    }

    /** The intent recorded with run {@code runId}'s stop; {@code null} when there is none. */
    public static PlanIntent recorded(Path root, String runId) {
        if (root == null || runId == null) return null;
        Path summary = root.resolve(".oseer/runs").resolve(runId).resolve("task-run.json");
        if (!Files.isRegularFile(summary)) return null;
        try {
            return fromSummary(Json.parseObject(Files.readString(summary)));
        } catch (Exception unreadable) {
            throw new IllegalStateException("cannot read what run " + runId + " was asked to do: "
                    + unreadable.getMessage(), unreadable);
        }
    }
}
