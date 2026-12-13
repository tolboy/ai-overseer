package dev.oseer.run;

import dev.oseer.config.CheckSettings;
import dev.oseer.config.Profile;
import dev.oseer.config.RunOverride;
import dev.oseer.config.UserConfig;
import dev.oseer.execution.ModelCheck;
import dev.oseer.execution.VendorSettingsService;
import dev.oseer.process.ProcessRunner;
import dev.oseer.role.RoleResolver;
import dev.oseer.role.RoleRunner;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** Launch boundary shared by run/do/continuations. Embedders can supply their own transport. */
@FunctionalInterface
public interface RunReadiness {
    Map<String, Object> check(UserConfig user, Path project, List<Profile> profiles, boolean strictCost,
                              Consumer<String> progress) throws Exception;

    static RunReadiness live(ProcessRunner processes) {
        return using(new ModelCheck(processes));
    }

    /** A launch check before preparation has a roster and pins, but no compiled stage cast yet. */
    static boolean permitsLaunch(Map<String, Object> checked, UserConfig user, ProcessRunner processes,
                                 RunOverride override, Set<String> singleCallRoles, Consumer<String> progress) {
        if (Boolean.TRUE.equals(checked.get("ok"))) return true;
        if (user.policy() == null) return false;
        Set<String> selected = new LinkedHashSet<>();
        for (String stage : override.stages()) {
            String pinned = override.pinnedProfile(stage);
            if (pinned != null) selected.add(pinned);
        }
        RoleRunner roles = new RoleRunner(processes);
        for (var spec : user.policy().roles().values()) {
            if (!spec.fallbackStandby()) continue;
            if (roles.routingCandidates(user, spec.role(), RoleResolver.Writers.NONE).stream()
                    .noneMatch(candidate -> candidate.eligible() && !spec.standby(candidate.profile())))
                selected.addAll(spec.apiFallbackProfiles());
        }
        var standby = ModelCheck.standbyReadiness(checked, user.policy(), selected, singleCallRoles);
        if (standby == null) return false;
        narrateStandbys(standby, progress);
        return true;
    }

    static void narrateStandbys(ModelCheck.StandbyReadiness standby, Consumer<String> progress) {
        for (var row : standby.covered()) progress.accept("warn  check " + row.get("profile") + " · " + row.get("code")
                + "; standby fallback " + row.get("fallback") + " answered");
        for (var row : standby.unavailable()) progress.accept("warn  fallback check " + row.get("profile") + " · " + row.get("code") + "; the run goes on without it");
    }

    /** Shared by production and offline transport tests; only the selected representatives infer. */
    static RunReadiness using(ModelCheck checks) {
        return (user, project, profiles, strictCost, progress) -> {
            if (!CheckSettings.load(user.home()).beforeRun())
                return Map.of("ok", true, "code", "check_disabled_by_user", "results", List.of());
            if (profiles.isEmpty()) return Map.of("ok", true, "code", "check_no_models", "results", List.of());
            // A token ceiling is not a monetary reservation. Never spend ahead of a strict cap.
            if (strictCost) return ModelCheck.failure("check_strict_cost_unproven");
            Map<String, Profile> representatives = new LinkedHashMap<>();
            Map<String, Set<String>> represented = new LinkedHashMap<>();
            for (Profile profile : profiles) {
                String group = profile.connectionRef() != null
                        ? VendorSettingsService.vendorId(profile) + "|" + profile.model()
                        : "local".equals(profile.runner()) ? profile.name() : VendorSettingsService.vendorId(profile);
                Profile first = representatives.putIfAbsent(group, profile);
                represented.computeIfAbsent(checkId(first == null ? profile : first), id -> new LinkedHashSet<>())
                        .add(profile.name());
            }
            Map<String, Profile> scoped = new LinkedHashMap<>();
            for (Profile profile : representatives.values()) scoped.putIfAbsent(checkId(profile), profile);
            // A pong this process received a few minutes ago still answers "is it reachable".
            // Jev routing changes efforts after preparation, and the old check id carried the
            // effort, so every vendor was pinged twice per run (a minute of waiting each time).
            List<Map<String, Object>> recent = new ArrayList<>();
            Map<String, Profile> toCheck = new LinkedHashMap<>();
            scoped.forEach((id, profile) -> {
                Map<String, Object> fresh = checks.pingsLive() ? RecentChecks.fresh(profile) : null;
                if (fresh == null) { toCheck.put(id, profile); return; }
                Map<String, Object> row = new LinkedHashMap<>(fresh);
                row.put("profile", id);
                recent.add(row);
                progress.accept("check " + id + " · responded " + row.get("age_seconds") + " s ago");
            });
            Map<String,Object> report;
            if (toCheck.isEmpty()) {
                report = new LinkedHashMap<>();
                report.put("ok", true);
                report.put("code", "check_passed");
                report.put("results", recent);
            } else {
                UserConfig snapshot = new UserConfig(user.home(), user.policy(), toCheck, user.problems(),
                        user.policyPresent(), user.connections());
                report = new LinkedHashMap<>(checks.run(snapshot, project, new LinkedHashSet<>(toCheck.keySet()), progress));
                if (report.get("results") instanceof List<?> rows) {
                    for (Object raw : rows) {
                        if (checks.pingsLive() && raw instanceof Map<?, ?> row && Boolean.TRUE.equals(row.get("ok"))
                                && toCheck.get(String.valueOf(row.get("profile"))) instanceof Profile checked) {
                            RecentChecks.remember(checked);
                        }
                    }
                    if (!recent.isEmpty()) {
                        List<Object> all = new ArrayList<>(recent);
                        all.addAll(rows);
                        report.put("results", all);
                    }
                }
            }
            report.put("scope", "cli_vendor_representatives_and_selected_api_models");
            report.put("selected_profiles", profiles.size());
            report.put("checked_representatives", scoped.size());
            Map<String, List<String>> representedProfiles = new LinkedHashMap<>();
            represented.forEach((id, names) -> representedProfiles.put(id, List.copyOf(names)));
            report.put("represented_profiles", representedProfiles);
            report.put("assumption", "A CLI pong confirms its vendor/auth/channel using one selected model. Other CLI models share that availability assumption; each selected API model is checked separately.");
            return report;
        };
    }

    private static String checkId(Profile profile) {
        // No "@null" in what a person reads when the profile sets no effort.
        return profile.effort() == null || profile.effort().isBlank() ? profile.name() : profile.name() + "@" + profile.effort();
    }

    /**
     * Successful checks this process made, by profile, model and channel (never by effort:
     * effort does not change whether a vendor answers). Held for {@link #TTL}. Only a pong is
     * remembered; a failure is always checked again.
     */
    final class RecentChecks {
        private RecentChecks() {}
        static final java.time.Duration TTL = java.time.Duration.ofMinutes(10);
        private static final Map<String, Long> PASSED = new java.util.concurrent.ConcurrentHashMap<>();

        static String key(Profile profile) {
            return profile.name() + "|" + profile.vendor() + "|" + profile.model() + "|" + profile.runner()
                    + "|" + profile.connectionRef() + "|" + profile.command();
        }

        static void remember(Profile profile) { PASSED.put(key(profile), System.nanoTime()); }

        static Map<String, Object> fresh(Profile profile) {
            Long at = PASSED.get(key(profile));
            if (at == null) return null;
            long age = System.nanoTime() - at;
            if (age >= TTL.toNanos()) { PASSED.remove(key(profile)); return null; }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("ok", true);
            row.put("code", "pong_recent");
            row.put("model", profile.model());
            row.put("vendor", profile.vendor());
            row.put("age_seconds", java.util.concurrent.TimeUnit.NANOSECONDS.toSeconds(age));
            return row;
        }

        static void clear() { PASSED.clear(); }
    }
}
