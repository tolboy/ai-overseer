package dev.oseer.dashboard;

import dev.oseer.config.Profile;
import dev.oseer.config.RunOverride;
import dev.oseer.config.UserConfig;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * GET /api/pipeline: what the run board draws, built from the two views the old tabs used
 * ({@code /api/config} stages and {@code /api/models} vendors), so it cannot disagree with them.
 *
 * Per stage, {@code slots[0]} is the profile the run would dispatch and the rest are the
 * role's failover candidates in roster order. Each slot carries the vendor's model list as
 * last discovered, and two flags the board must honour:
 * <ul>
 *   <li>{@code model_stale}: the saved model is absent from an authoritative live list.
 *       A cached or stale catalog, or a list that is only CLI aliases, does not block Preview;</li>
 *   <li>{@code can_set_model}: a model chosen on the board would reach the vendor
 *       ({@code {{model}}} in a CLI profile's args, or an Orca or local runner). API and
 *       OpenCode pin the model in the verification fingerprint, so the slot stays fixed.</li>
 * </ul>
 * Nothing here writes; the board's choices go to one run as {@code --use/--model/--effort}.
 */
final class PipelineView {
    private PipelineView() {}

    @SuppressWarnings("unchecked")
    static Map<String, Object> of(Map<String, Object> config, Map<String, Object> models, UserConfig user) {
        Map<String, Map<String, Object>> vendors = new LinkedHashMap<>();
        for (Object raw : list(models.get("vendors"))) {
            if (raw instanceof Map<?, ?> vendor) vendors.put(String.valueOf(vendor.get("id")), (Map<String, Object>) vendor);
        }
        Map<String, Map<String, Object>> profiles = new LinkedHashMap<>();
        for (Object raw : list(models.get("profiles"))) {
            if (raw instanceof Map<?, ?> profile) profiles.put(String.valueOf(profile.get("name")), (Map<String, Object>) profile);
        }
        List<Map<String, Object>> stages = new ArrayList<>();
        Map<String, Object> planner = planStage(user, "prepare", "planner", "Plan", vendors, profiles, null);
        if (planner != null) stages.add(planner);
        // The plan reviewer is a second opinion only from another vendor: the board puts the first
        // eligible profile of another vendor in front, and sends it as a pin when the policy's own
        // choice is the planner's vendor (the shipped roster is Codex for both).
        Map<String, Object> planReview = planStage(user, dev.oseer.run.Preparation.STAGE_PLAN_REVIEW,
                "plan_reviewer", "Plan review", vendors, profiles, planner);
        if (planReview != null) stages.add(planReview);
        for (Object raw : list(config.get("stages"))) {
            if (!(raw instanceof Map<?, ?> source)) continue;
            Map<String, Object> stage = new LinkedHashMap<>();
            String name = String.valueOf(source.get("stage"));
            String kind = String.valueOf(source.get("kind"));
            stage.put("stage", name);
            stage.put("kind", kind);
            stage.put("label", label(name));
            stage.put("when", source.get("when") == null ? List.of() : source.get("when"));
            if ("role".equals(kind)) {
                stage.put("role", source.get("role"));
                stage.put("strategy", source.get("strategy"));
                stage.put("require_independent_vendor", source.get("require_independent_vendor"));
                String wouldRun = source.get("would_run") == null ? null : String.valueOf(source.get("would_run"));
                List<Map<String, Object>> candidates = new ArrayList<>();
                Set<String> listedNames = new LinkedHashSet<>();
                for (Object candidate : list(source.get("candidates"))) {
                    if (candidate instanceof Map<?, ?> row) {
                        candidates.add((Map<String, Object>) row);
                        if (row.get("profile") != null) listedNames.add(String.valueOf(row.get("profile")));
                    }
                }
                List<Map<String, Object>> slots = new ArrayList<>();
                candidates.stream().filter(row -> Objects.equals(wouldRun, row.get("profile"))).findFirst()
                        .ifPresent(row -> slots.add(slot(String.valueOf(row.get("profile")), row, vendors, profiles, user)));
                for (Map<String, Object> row : candidates) {
                    if (!Objects.equals(wouldRun, row.get("profile"))) {
                        slots.add(slot(String.valueOf(row.get("profile")), row, vendors, profiles, user));
                    }
                }
                String roleName = source.get("role") == null ? null : String.valueOf(source.get("role"));
                if (user != null && roleName != null && !roleName.isBlank()) {
                    boolean needsReadOnly = "reviewer".equals(roleName) || "visual_qa".equals(roleName);
                    for (Map.Entry<String, Profile> entry : user.profiles().entrySet()) {
                        String otherName = entry.getKey();
                        Profile other = entry.getValue();
                        if (listedNames.contains(otherName) || !roleName.equals(other.role()) || !other.verified()) continue;
                        if (other.promptTemplate() == null || other.promptTemplate().isBlank()) continue;
                        if (needsReadOnly && !other.readOnly()) continue;
                        // An OpenRouter route a verified CLI on this computer covers is what the
                        // settings page refuses to save; offering it here let "Make primary" pin it.
                        if (coveredByCli(user, other)) continue;
                        Map<String, Object> extra = new LinkedHashMap<>();
                        extra.put("verified", true);
                        extra.put("eligible", true);
                        extra.put("rejected", null);
                        slots.add(slot(otherName, extra, vendors, profiles, user));
                        listedNames.add(otherName);
                    }
                }
                stage.put("slots", slots);
                if (wouldRun == null) stage.put("unfilled", true);
            }
            stages.add(stage);
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("project", config.get("project"));
        view.put("stages", stages);
        // Jev picks each role's effort when the run starts; a preview cannot know it in advance.
        try {
            view.put("effort_routing", dev.oseer.config.RoutingSettings.load(user.home()).enabled());
        } catch (Exception unreadable) {
            view.put("effort_routing", false);
        }
        return view;
    }

    private static Map<String, Object> planStage(UserConfig user, String stage, String role, String label,
                                                 Map<String, Map<String, Object>> vendors,
                                                 Map<String, Map<String, Object>> profiles,
                                                 Map<String, Object> independentOf) {
        if (user == null || user.policy() == null || !user.policy().roles().containsKey(role)) return null;
        // The roster first, then every other profile written for this role: a pin need not be in
        // the roster (RoleAssignments.resolvePinned), and a one-profile roster left no choice.
        List<String> names = new ArrayList<>(user.policy().roles().get(role).profiles());
        for (Map.Entry<String, Profile> entry : user.profiles().entrySet()) {
            // A profile with no prompt (one written for `oseer plan-review` alone) cannot run a stage.
            Profile other = entry.getValue();
            if (role.equals(other.role()) && !names.contains(entry.getKey())
                    && other.promptTemplate() != null && !other.promptTemplate().isBlank()) names.add(entry.getKey());
        }
        List<Map<String, Object>> slots = new ArrayList<>();
        String wouldRun = null;
        for (String name : names) {
            Profile profile = user.profiles().get(name);
            if (profile == null) continue;
            Map<String, Object> row = new LinkedHashMap<>();
            boolean prompted = profile.promptTemplate() != null && !profile.promptTemplate().isBlank();
            row.put("verified", profile.verified());
            row.put("eligible", profile.verified() && prompted);
            row.put("rejected", !prompted ? "no_prompt_template" : profile.verified() ? null : "profile_unverified");
            Map<String, Object> slot = slot(name, row, vendors, profiles, user);
            if (profile.verified() && prompted && wouldRun == null && user.policy().roles().get(role).profiles().contains(name)) {
                wouldRun = name;
            }
            slots.add(slot);
        }
        if (slots.isEmpty()) return null;
        String avoid = null;
        if (independentOf != null && independentOf.get("slots") instanceof List<?> theirs && !theirs.isEmpty()
                && theirs.get(0) instanceof Map<?, ?> first && identity(first) != null) {
            avoid = identity(first);
        }
        String vendorToAvoid = avoid;
        Map<String, Object> front = slots.stream()
                .filter(s -> Boolean.TRUE.equals(s.get("eligible")))
                .filter(s -> vendorToAvoid == null || !vendorToAvoid.equals(identity(s)))
                .findFirst()
                .orElseGet(() -> slots.stream().filter(s -> Boolean.TRUE.equals(s.get("eligible"))).findFirst().orElse(null));
        if (front != null) {
            slots.remove(front);
            slots.add(0, front);
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("stage", stage);
        view.put("kind", "role");
        view.put("label", label);
        view.put("when", List.of());
        view.put("role", role);
        view.put("strategy", user.policy().roles().get(role).strategy());
        view.put("slots", slots);
        // What the CLI picks with no pin. The board pins its own front slot when they differ.
        if (wouldRun != null) view.put("would_run", wouldRun);
        if (independentOf != null) view.put("independent_of", independentOf.get("stage"));
        return view;
    }

    /** Who made the slot's model, the identity independence is measured by; the connection id when unknown. */
    private static String identity(Map<?, ?> slot) {
        Object developer = slot.get("developer");
        if (developer != null && !String.valueOf(developer).isBlank()) return String.valueOf(developer);
        return slot.get("vendor_id") == null ? null : String.valueOf(slot.get("vendor_id"));
    }

    static boolean coveredByCli(UserConfig user, Profile profile) {
        if (!"api".equals(profile.runner()) || !dev.oseer.execution.CliAutoSetup.throughOpenRouter(user, profile)) return false;
        String developer = profile.independenceVendor();
        return developer != null && user.profiles().values().stream().anyMatch(cli ->
                profile.role().equals(cli.role()) && developer.equals(cli.independenceVendor())
                        && dev.oseer.execution.CliAutoSetup.usableCli(cli, System::getenv));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> slot(String name, Map<String, Object> candidate,
                                            Map<String, Map<String, Object>> vendors,
                                            Map<String, Map<String, Object>> profiles, UserConfig user) {
        Map<String, Object> settings = profiles.getOrDefault(name, Map.of());
        Profile profile = user == null ? null : user.profiles().get(name);
        String vendorId = settings.get("vendor_id") == null ? null : String.valueOf(settings.get("vendor_id"));
        Map<String, Object> vendor = vendorId == null ? Map.of() : vendors.getOrDefault(vendorId, Map.of());
        Map<String, Object> catalog = vendor.get("catalog") instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
        String model = profile != null ? profile.model() : (String) settings.get("model");
        List<Map<String, Object>> listed = new ArrayList<>();
        Set<String> ids = new LinkedHashSet<>();
        for (Object raw : list(catalog.get("models"))) {
            if (raw instanceof Map<?, ?> row && row.get("id") != null && ids.add(String.valueOf(row.get("id")))) {
                listed.add(Map.of("id", String.valueOf(row.get("id")),
                        "label", String.valueOf(row.get("label") == null ? row.get("id") : row.get("label"))));
            }
        }
        boolean live = "available".equals(catalog.get("status"));
        boolean staleCatalog = Boolean.TRUE.equals(catalog.get("stale"))
                || "stale".equals(catalog.get("freshness"));
        // Alias-only lists (Claude Code names from `claude --help`) are a live help query,
        // not an authoritative catalog, so a saved model missing from them is not stale.
        boolean aliasOnly = catalogAliases(catalog, listed);
        String freshness = String.valueOf(catalog.get("freshness") == null ? "" : catalog.get("freshness"));
        String refresh = String.valueOf(catalog.get("refresh_mode") == null ? "" : catalog.get("refresh_mode"));
        // The catalog loader says "current" for a list it just fetched. "live" and "fresh"
        // are accepted too. A local cache or an unknown freshness is advisory only.
        boolean freshList = "current".equals(freshness) || "live".equals(freshness) || "fresh".equals(freshness);
        // A list read from disk, or a cli_metadata / remote_metadata snapshot, is advisory
        // until this process refreshed it. fixed-model slots never block Preview on membership.
        boolean refreshedLive = Boolean.TRUE.equals(catalog.get("refreshed_live"));
        // Only a remote catalog this process just refreshed is evidence a saved model is gone.
        // A Grok or Codex CLI cache, including cli_metadata, stays advisory.
        boolean remote = "remote_metadata".equals(refresh);
        boolean authoritative = live && freshList && refreshedLive && remote
                && !staleCatalog && !aliasOnly;
        Map<String, Object> slot = new LinkedHashMap<>();
        slot.put("profile", name);
        slot.put("vendor_id", vendorId);
        if (profile != null && profile.independenceVendor() != null
                && !dev.oseer.config.ModelDeveloper.isUnprovenDeveloper(profile.independenceVendor())) {
            slot.put("developer", profile.independenceVendor());
        }
        slot.put("vendor_label", vendor.get("label") != null ? vendor.get("label") : settings.get("vendor"));
        slot.put("runner", profile != null ? profile.runner() : settings.get("runner"));
        slot.put("model", model);
        slot.put("effort", profile != null ? profile.effort() : settings.get("effort"));
        slot.put("models", listed);
        slot.put("efforts", settings.get("efforts") instanceof List<?> efforts ? efforts : List.of());
        // "cached" said nothing useful: every CLI list is a cache. What a person needs is whether
        // the list is recent; the dashboard refreshes every list at start and every six hours.
        boolean recent = recentlyFetched(catalog);
        slot.put("catalog", !live ? "unavailable"
                : staleCatalog ? "stale" : (recent || (remote && refreshedLive)) ? "live" : "cached");
        if (catalog.get("fetched_at") != null) slot.put("catalog_fetched_at", catalog.get("fetched_at"));
        boolean missing = model != null && !ids.isEmpty() && !ids.contains(model);
        boolean carries = profile != null && RunOverride.modelChannelOpen(profile);
        boolean staleModel = authoritative && missing && carries;
        slot.put("model_stale", staleModel);
        // Advisory lists, and fixed-model slots, can omit a saved model. Say so, and do not block Preview.
        if (missing && !staleModel) slot.put("model_hint", "saved model is not in this advisory list");
        slot.put("can_set_model", carries);
        if (!carries) {
            String note = profile == null ? "profile not loaded"
                    : RunOverride.whyModelMisses(profile, model == null ? "probe" : model);
            slot.put("model_note", note == null
                    ? "this profile does not pass {{model}} to its CLI, so the model cannot be changed per run"
                    : note);
        }
        slot.put("verified", candidate.get("verified") != null ? candidate.get("verified") : profile != null && profile.verified());
        slot.put("eligible", candidate.get("eligible"));
        slot.put("rejected", candidate.get("rejected"));
        return slot;
    }

    private static boolean recentlyFetched(Map<String, Object> catalog) {
        Object when = catalog.get("fetched_at") != null ? catalog.get("fetched_at") : catalog.get("cache_modified_at");
        if (when == null) return false;
        try {
            return java.time.Duration.between(java.time.Instant.parse(String.valueOf(when)), java.time.Instant.now())
                    .compareTo(java.time.Duration.ofHours(24)) < 0;
        } catch (RuntimeException unparsable) {
            return false;
        }
    }

    private static boolean catalogAliases(Map<String, Object> catalog, List<Map<String, Object>> listed) {
        String source = String.valueOf(catalog.get("source") == null ? "" : catalog.get("source"));
        String warning = String.valueOf(catalog.get("warning") == null ? "" : catalog.get("warning"));
        if (source.toLowerCase(Locale.ROOT).contains("alias") || warning.toLowerCase(Locale.ROOT).contains("alias")) {
            return true;
        }
        if (listed.isEmpty()) return false;
        for (Map<String, Object> row : listed) {
            String label = String.valueOf(row.get("label") == null ? "" : row.get("label"));
            if (!label.toLowerCase(Locale.ROOT).contains("alias")) return false;
        }
        return true;
    }

    static String label(String stage) {
        if (stage == null || stage.isBlank()) return "";
        String spaced = stage.replace('-', ' ').replace('_', ' ');
        return Character.toUpperCase(spaced.charAt(0)) + spaced.substring(1);
    }

    private static List<?> list(Object value) {
        return value instanceof List<?> list ? list : List.of();
    }
}
