package dev.oseer.role;

import dev.oseer.config.Policy;
import dev.oseer.config.Profile;
import dev.oseer.config.RunOverride;
import dev.oseer.config.UserConfig;
import dev.oseer.execution.EffortCapabilities;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Owns per-role and per-stage profile pins, distinguishing operator choices (which remain subject
 * to roster independence rules) from escalation-ladder pins and failover replacements.
 */
final class RoleAssignments {

    private final Map<String, String> roleAssignments = new LinkedHashMap<>();
    private final Map<String, String> stageAssignments = new LinkedHashMap<>();
    private final Set<String> operatorPinnedStages = new LinkedHashSet<>();
    private final Set<String> operatorPinnedRoles = new LinkedHashSet<>();
    private final Map<String, String> replacements = new LinkedHashMap<>();
    private RunOverride overlay = RunOverride.NONE;

    void assignRole(String role, String profile) {
        roleAssignments.put(role, profile);
    }

    void pinRoleForRun(String role, String profile) {
        roleAssignments.put(role, profile);
        operatorPinnedRoles.add(role);
    }

    void assignStage(String stage, String profile) {
        stageAssignments.put(stage, profile);
        operatorPinnedStages.remove(stage);
    }

    void pinForRun(String stage, String profile) {
        stageAssignments.put(stage, profile);
        operatorPinnedStages.add(stage);
    }

    void putReplacement(String stageKey, String profile) {
        replacements.put(stageKey, profile);
    }

    void setOverlay(RunOverride next) {
        this.overlay = next == null ? RunOverride.NONE : next;
    }

    RunOverride overlay() {
        return overlay;
    }

    /** Returns the active usable pin for {@code stage}/{@code role}, or {@code null}. */
    String pinFor(String stage, String role, Predicate<String> usable) {
        String key = stage == null ? role : stage;
        String named = filterUsable(replacements.get(key), usable);
        if (named != null) return named;
        if (stage != null && stageAssignments.containsKey(stage)) {
            return filterUsable(stageAssignments.get(stage), usable);
        }
        return filterUsable(roleAssignments.get(role), usable);
    }

    private static String filterUsable(String profile, Predicate<String> usable) {
        return profile != null && usable.test(profile) ? profile : null;
    }

    /** Whether the pin in force was supplied by the operator (or a failover replacement). */
    boolean pinnedByOperator(String stage, String role) {
        String key = stage == null ? role : stage;
        if (replacements.containsKey(key)) return true;
        if (stage != null && stageAssignments.containsKey(stage)) {
            return operatorPinnedStages.contains(stage);
        }
        return stage == null && operatorPinnedRoles.contains(role);
    }

    /** Whether the operator explicitly typed a pin for this run (excludes failover replacements). */
    boolean namedByOperator(String stage, String role) {
        if (stage != null && operatorPinnedStages.contains(stage)) return true;
        return stage == null && operatorPinnedRoles.contains(role);
    }

    /**
     * Resolves a pinned profile against the same admission checks as the roster, minus rotation.
     */
    RoleResolver.Resolution resolvePinned(String pinned, String role, UserConfig user,
                                          RoleResolver.Writers writers, boolean operatorChoice,
                                          RoleFailoverPolicy.Exclusions exclusions,
                                          RoleResolver.Availability availability) {
        Profile profile = user.profiles().get(pinned);
        Map<String, String> rejected = new LinkedHashMap<>();
        if (profile == null) rejected.put(pinned, "profile_not_found");
        else if (!profile.role().equals(role)) rejected.put(pinned, "role_mismatch");
        else if (profile.connectionRef() != null && (profile.apiConnection() == null
                || !profile.apiConnection().enabled())) {
            rejected.put(pinned, "connection_unavailable");
        } else if (profile.harness() != null && !profile.verified()) {
            rejected.put(pinned, "harness_coding_unproven");
        } else if (EffortCapabilities.problem(profile) != null) {
            rejected.put(pinned, "role_effort_unsupported");
        } else if (RoleResolver.judges(role) && !profile.readOnly()) {
            rejected.put(pinned, RoleResolver.JUDGE_NOT_READ_ONLY);
        } else if ("visual_qa".equals(role) && !profile.hasVerifiedVision()) {
            rejected.put(pinned, "vision_capability_unverified");
        } else if (!profile.verified()) rejected.put(pinned, "profile_unverified");
        else if (exclusions.exhausted().contains(pinned)) rejected.put(pinned, "quota_exhausted_this_run");
        else if (exclusions.unavailable().contains(pinned)) rejected.put(pinned, "vendor_unavailable_this_run");
        else if (exclusions.failed().contains(pinned)) rejected.put(pinned, "vendor_failed_this_attempt");
        else if (!availability.available(profile)) rejected.put(pinned, "executable_not_found");

        if (!rejected.isEmpty()) {
            throw new RoleResolver.Unresolvable("pinned profile cannot fill role " + role + ": "
                    + rejected, rejected);
        }
        if (operatorChoice) {
            Policy.RoleSpec spec = user.policy() == null ? null : user.policy().roles().get(role);
            if (spec != null) {
                String assurance = RoleResolver.assuranceOf(spec, profile, user.profiles(), writers);
                if (assurance.startsWith("refused:")) {
                    rejected.put(pinned, assurance.substring("refused:".length()));
                    throw new RoleResolver.Unresolvable("pinned profile cannot fill role " + role
                            + ": " + rejected, rejected);
                }
                return new RoleResolver.Resolution(profile, Map.of(), assurance);
            }
        }
        String assurance;
        if (!profile.readOnly()) assurance = RoleResolver.NONE;
        else if (!writers.known()) assurance = RoleResolver.UNPROVEN;
        else if (!writers.contains(profile.vendor())) assurance = RoleResolver.INDEPENDENT;
        else assurance = "peer_review";
        return new RoleResolver.Resolution(profile, Map.of(), assurance);
    }
}
