package dev.oseer.role;

import dev.oseer.config.Policy;
import dev.oseer.config.Profile;
import dev.oseer.config.UserConfig;
import dev.oseer.core.Maps;
import dev.oseer.execution.RoleExecutor;
import dev.oseer.ledger.EvidenceLedger;
import dev.oseer.run.Progress;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Coordinates failover state and decisions across vendor attempts inside {@link RoleRunner}:
 * process-lifetime quota/unavailability exclusions, per-dispatch failures, confirmed human
 * switches carried via {@code --continue}, and bounded automatic switches.
 */
final class RoleFailoverCoordinator {

    /** Decision returned to {@link RoleRunner}'s dispatch loop after classifying a failure. */
    sealed interface Action permits Action.RetryNext, Action.Stop, Action.ContinueToPersist {
        record RetryNext() implements Action {}
        record Stop(RoleRunner.Outcome outcome) implements Action {}
        record ContinueToPersist() implements Action {}
    }

    /** Per-dispatch mutable counters held during one {@link RoleRunner#run} invocation. */
    static final class DispatchState {
        final String stageKey;
        int vendorFailovers;
        boolean apiFallbackActive;

        DispatchState(String stageKey, int vendorFailovers, boolean apiFallbackActive) {
            this.stageKey = stageKey;
            this.vendorFailovers = vendorFailovers;
            this.apiFallbackActive = apiFallbackActive;
        }
    }

    /** Bundled immutable context for evaluating one failed vendor attempt. */
    record AttemptContext(
            EvidenceLedger ledger,
            UserConfig user,
            Policy.RoleSpec spec,
            String role,
            String stageName,
            String reportStem,
            String roleInvocationId,
            long rotation,
            RoleResolver.Writers writers,
            Profile profile,
            RoleResolver.Resolution resolution,
            RoleExecutor.Result result,
            Map<String, Object> report,
            List<Map<String, Object>> attempts,
            double spent,
            List<Map<String, Object>> roleFailovers) {}

    private final Map<String, String> authorizedFailover;
    private final RoleRunner.DispatchGate gate;
    private final Progress progress;
    private final RoleAssignments assignments;

    private final Set<String> exhausted = new LinkedHashSet<>();
    private final Set<String> vendorFailedThisDispatch = new LinkedHashSet<>();
    private final Set<String> unavailable = new LinkedHashSet<>();
    private final Map<String, Map<String, Object>> confirmedVendorSwitches = new LinkedHashMap<>();
    private final Map<String, Set<String>> vendorExcludedForStage = new LinkedHashMap<>();
    private final Map<String, Integer> vendorFailoversCarried = new LinkedHashMap<>();
    private final Set<String> confirmedSwitchRecorded = new LinkedHashSet<>();

    RoleFailoverCoordinator(Map<String, String> authorizedFailover, RoleRunner.DispatchGate gate,
                            Progress progress, RoleAssignments assignments) {
        this.authorizedFailover = authorizedFailover == null ? Map.of() : Map.copyOf(authorizedFailover);
        this.gate = gate;
        this.progress = progress;
        this.assignments = assignments;
    }

    void excludeExhausted(Set<String> profiles) {
        if (profiles != null) exhausted.addAll(profiles);
    }

    void excludeForRouting(String profile) {
        if (profile != null) unavailable.add(profile);
    }

    boolean isExcludedForRouting(String profile) {
        return profile != null && unavailable.contains(profile);
    }

    Set<String> exhaustedProfiles() {
        return Set.copyOf(exhausted);
    }

    Set<String> exhaustedMutable() {
        return exhausted;
    }

    Set<String> unavailableMutable() {
        return unavailable;
    }

    Set<String> vendorFailedMutable() {
        return vendorFailedThisDispatch;
    }

    RoleFailoverPolicy.Exclusions exclusions() {
        return new RoleFailoverPolicy.Exclusions(exhausted, vendorFailedThisDispatch, unavailable);
    }

    boolean isUsable(String profile) {
        return profile != null
                && !exhausted.contains(profile)
                && !unavailable.contains(profile)
                && !vendorFailedThisDispatch.contains(profile);
    }

    void honourConfirmedVendorFailure(Map<String, Object> pending) {
        if (pending == null || pending.isEmpty()) return;
        String stage = pending.get("stage") == null
                ? String.valueOf(pending.get("role"))
                : String.valueOf(pending.get("stage"));
        confirmedVendorSwitches.put(stage, new LinkedHashMap<>(pending));
        String successor = Maps.nonBlankString(pending.get("to_profile"));
        if (successor != null) {
            assignments.putReplacement(stage, successor);
        }
        List<String> excludedNames = Maps.stringListOf(pending.get("exhausted_profiles"));
        if (!excludedNames.isEmpty()) {
            vendorExcludedForStage.computeIfAbsent(stage, key -> new LinkedHashSet<>())
                    .addAll(excludedNames);
        }
        if (pending.get("vendor_failovers") instanceof Number number) {
            vendorFailoversCarried.put(stage, Math.max(0, number.intValue()));
        }
    }

    DispatchState beginDispatch(String stageKey) {
        vendorFailedThisDispatch.clear();
        Set<String> stagedExclusion = vendorExcludedForStage.remove(stageKey);
        if (stagedExclusion != null) vendorFailedThisDispatch.addAll(stagedExclusion);
        int carriedFailovers = vendorFailoversCarried.getOrDefault(stageKey, 0);
        vendorFailoversCarried.remove(stageKey);
        Map<String, Object> confirmedSwitch = confirmedVendorSwitches.get(stageKey);
        boolean apiFallbackActive = confirmedSwitch != null
                && !confirmedSwitchRecorded.contains(stageKey)
                && confirmedSwitch.get("api_fallback_profiles") instanceof List<?> names
                && !names.isEmpty();
        return new DispatchState(stageKey, carriedFailovers, apiFallbackActive);
    }

    void recordConfirmedSwitchIfApplicable(EvidenceLedger ledger, String role,
                                           String roleInvocationId, DispatchState state,
                                           Profile chosen, List<Map<String, Object>> roleFailovers)
            throws IOException {
        Map<String, Object> pending = confirmedVendorSwitches.get(state.stageKey);
        if (pending == null || confirmedSwitchRecorded.contains(state.stageKey)) return;
        if (!chosen.name().equals(String.valueOf(pending.get("to_profile")))) return;
        confirmedSwitchRecorded.add(state.stageKey);
        Map<String, Object> event = RoleAttemptEvidence.confirmedSwitch(role, roleInvocationId, pending);
        ledger.append("role_failover", event);
        roleFailovers.add(event);
        if (RoleFailoverPolicy.countsAsVendorFailover(pending.get("cause"))) {
            state.vendorFailovers++;
        }
    }

    Action handleQuotaFailure(AttemptContext ctx, DispatchState state,
                              RoleFailoverPolicy failoverPolicy) throws IOException {
        exhausted.add(ctx.profile().name());
        Map<String, Object> quotaEvent = new LinkedHashMap<>();
        quotaEvent.put("role", ctx.role());
        quotaEvent.put("profile", ctx.profile().name());
        quotaEvent.put("vendor", ctx.profile().vendor());
        quotaEvent.put("role_invocation_id", ctx.roleInvocationId());
        quotaEvent.put("quota", ctx.result().evidence().getOrDefault("quota", Map.of()));
        ctx.ledger().append("role_quota_exhausted", quotaEvent);

        RoleFailoverPolicy.Successor quotaNext = failoverPolicy.next(
                ctx.profile(), ctx.rotation(), state.apiFallbackActive);
        RoleAttemptEvidence.journalBlocked(ctx.ledger(), ctx.report(), quotaNext.blocked(), progress);
        Profile candidate = quotaNext.profile();
        if (candidate != null) {
            String mode = ctx.user().policy().failoverMode();
            boolean preAuthorized = isPreAuthorized(candidate, state.stageKey, ctx.role());
            if ("auto".equals(mode) || preAuthorized) {
                if (!gate.hasRoom()) {
                    ctx.report().put("failover_declined_by_budget", candidate.name());
                    ctx.report().put("exhausted_profiles", List.copyOf(exhausted));
                    ctx.report().put("resolution", "another profile could fill this role, but "
                            + "no further vendor dispatch is allowed under the budget in force");
                    return new Action.Stop(RoleReportBuilder.persistRoleOutcome(
                            ctx.ledger(), ctx.reportStem(), false, ctx.result().code(), ctx.role(),
                            ctx.profile(), ctx.resolution(), ctx.report(), ctx.attempts(),
                            ctx.spent(), ctx.roleFailovers()));
                }
                Map<String, Object> failover = RoleAttemptEvidence.failover(ctx.role(), ctx.profile(),
                        candidate, ctx.result(), preAuthorized ? "human_switch_decision" : "policy_auto");
                if (state.apiFallbackActive) {
                    failover.put("api_fallback_profiles", ctx.spec().apiFallbackProfiles());
                }
                failover.put("role_invocation_id", ctx.roleInvocationId());
                ctx.ledger().append("role_failover", failover);
                ctx.roleFailovers().add(failover);
                assignments.putReplacement(state.stageKey, candidate.name());
                String notice = ctx.profile().name() + " -> " + candidate.name();
                ctx.report().put("failover_notice", notice);
                progress.line("      failover: " + notice + " (role_quota_exhausted, "
                        + (preAuthorized ? "confirmed" : "policy_auto") + ")");
                return new Action.RetryNext();
            }
            if ("confirm".equals(mode)) {
                Map<String, Object> pending = RoleAttemptEvidence.failover(ctx.role(), ctx.profile(),
                        candidate, ctx.result(), "pending_human_confirmation");
                if (state.apiFallbackActive) {
                    pending.put("api_fallback_profiles", ctx.spec().apiFallbackProfiles());
                }
                pending.put("independence_after_switch", independenceNote(candidate, ctx.writers()));
                pending.put("stage", state.stageKey);
                pending.put("exhausted_profiles", List.copyOf(exhausted));
                if (!vendorFailedThisDispatch.isEmpty()) {
                    pending.put("vendor_failed_profiles", List.copyOf(vendorFailedThisDispatch));
                }
                pending.put("vendor_failovers", (long) state.vendorFailovers);
                pending.put("to_model", candidate.model());
                pending.put("to_runner", candidate.runner());
                pending.put("to_effort", candidate.effort());
                ctx.report().put("failover_pending", pending);
                ctx.report().put("resolution", "policy failover.on_quota_exhausted is 'confirm'. "
                        + "Record the choice with `oseer approve <run-id> --decision switch`, "
                        + "then re-run with `--continue <run-id>`; or set "
                        + "failover.on_quota_exhausted: auto to let Overseer switch unattended.");
                return new Action.Stop(RoleReportBuilder.persistRoleOutcome(
                        ctx.ledger(), ctx.reportStem(), false, "role_failover_requires_confirmation",
                        ctx.role(), ctx.profile(), ctx.resolution(), ctx.report(), ctx.attempts(),
                        ctx.spent(), ctx.roleFailovers()));
            }
            ctx.report().put("failover_declined_by_policy", candidate.name());
        }
        ctx.report().put("exhausted_profiles", List.copyOf(exhausted));
        ctx.report().put("resolution", candidate != null
                ? "another profile could fill this role, but failover.on_quota_exhausted is 'stop'"
                : !quotaNext.blocked().isEmpty()
                ? "another profile could fill this role, but failover refused it ("
                  + quotaNext.blocked().getFirst().rule() + ")"
                : "every profile able to fill this role reported a spent subscription; "
                  + "add a profile from another vendor, or wait for the quota window "
                  + "named in the vendor message and re-run");
        return new Action.ContinueToPersist();
    }

    Action handleVendorFailure(AttemptContext ctx, DispatchState state,
                               RoleFailoverPolicy failoverPolicy) throws IOException {
        vendorFailedThisDispatch.add(ctx.profile().name());
        if ("role_vendor_unavailable".equals(ctx.result().code())) {
            unavailable.add(ctx.profile().name());
        }
        int maxSwitches = ctx.user().policy().maxVendorFailovers();
        String mode = ctx.user().policy().vendorFailureModeFor(ctx.role());
        boolean bounded = state.vendorFailovers >= maxSwitches;
        state.apiFallbackActive |= RoleFailoverPolicy.apiSideFailure(ctx.result().code(), ctx.profile());
        RoleFailoverPolicy.Successor next = failoverPolicy.next(
                ctx.profile(), ctx.rotation(), state.apiFallbackActive);
        RoleAttemptEvidence.journalBlocked(ctx.ledger(), ctx.report(), next.blocked(), progress);
        Profile candidate = next.profile();
        boolean preAuthorized = candidate != null && isPreAuthorized(candidate, state.stageKey, ctx.role());
        String cause = RoleFailoverPolicy.vendorFailureCause(ctx.result().code());
        String setting = ctx.spec().vendorFailureMode() != null
                ? "roles." + ctx.role() + ".on_vendor_failure" : "failover.on_vendor_failure";
        String pinMode = ctx.user().policy().onPinned();
        boolean pinHolds = candidate != null && !preAuthorized
                && assignments.namedByOperator(ctx.stageName(), ctx.role())
                && !"auto".equals(pinMode);
        if (state.apiFallbackActive) {
            ctx.report().put("api_fallback_profiles", ctx.spec().apiFallbackProfiles());
        }
        if (pinHolds && "stop".equals(pinMode)) {
            var refusedSwitch = new RoleFailoverPolicy.BlockedSwitch("pinned", ctx.profile(), candidate,
                    "stage " + state.stageKey + " is pinned with --use; failover.on_pinned is stop, "
                            + "so " + ctx.profile().name() + " was not switched to " + candidate.name()
                            + ". Set failover.on_pinned: confirm to ask, or auto to switch unattended");
            Map<String, Object> pinBlock = RoleAttemptEvidence.blockedSwitch(refusedSwitch);
            List<Map<String, Object>> held = new ArrayList<>(
                    next.blocked().stream().map(RoleAttemptEvidence::blockedSwitch).toList());
            held.add(pinBlock);
            ctx.ledger().append("role_failover_blocked", pinBlock);
            progress.line("      failover refused: " + ctx.profile().name() + " -> "
                    + candidate.name() + " (pinned)");
            ctx.report().put("failover_blocked", List.copyOf(held));
            ctx.report().put("resolution", "stage " + state.stageKey + " is pinned with --use; "
                    + ctx.profile().name() + " was not switched to " + candidate.name()
                    + " (failover.on_pinned is stop)");
        } else if (candidate != null && !bounded && ("auto".equals(mode) || preAuthorized) && !pinHolds) {
            if (!gate.hasRoom()) {
                ctx.report().put("failover_declined_by_budget", candidate.name());
                ctx.report().put("resolution", "another profile could fill this role, but "
                        + "no further vendor dispatch is allowed under the budget in force");
                return new Action.Stop(RoleReportBuilder.persistRoleOutcome(
                        ctx.ledger(), ctx.reportStem(), false, ctx.result().code(), ctx.role(),
                        ctx.profile(), ctx.resolution(), ctx.report(), ctx.attempts(),
                        ctx.spent(), ctx.roleFailovers()));
            }
            Map<String, Object> failover = RoleAttemptEvidence.failover(ctx.role(), ctx.profile(),
                    candidate, ctx.result(), preAuthorized ? "human_switch_decision" : "policy_auto",
                    cause, setting);
            if (state.apiFallbackActive) {
                failover.put("api_fallback_profiles", ctx.spec().apiFallbackProfiles());
            }
            failover.put("role_invocation_id", ctx.roleInvocationId());
            ctx.ledger().append("role_failover", failover);
            ctx.roleFailovers().add(failover);
            assignments.putReplacement(state.stageKey, candidate.name());
            state.vendorFailovers++;
            String notice = ctx.profile().name() + " -> " + candidate.name();
            ctx.report().put("failover_notice", notice);
            progress.line("      failover: " + notice + " (" + cause + ", "
                    + (preAuthorized ? "confirmed" : "policy_auto") + ")");
            return new Action.RetryNext();
        } else if (candidate != null && !bounded
                && ("confirm".equals(mode) || (pinHolds && "confirm".equals(pinMode)))) {
            Map<String, Object> pending = RoleAttemptEvidence.failover(ctx.role(), ctx.profile(),
                    candidate, ctx.result(), "pending_human_confirmation", cause, setting);
            if (state.apiFallbackActive) {
                pending.put("api_fallback_profiles", ctx.spec().apiFallbackProfiles());
            }
            pending.put("independence_after_switch", independenceNote(candidate, ctx.writers()));
            pending.put("stage", state.stageKey);
            pending.put("exhausted_profiles", List.copyOf(vendorFailedThisDispatch));
            pending.put("vendor_failovers", (long) state.vendorFailovers);
            if (!exhausted.isEmpty()) {
                pending.put("quota_exhausted_profiles", List.copyOf(exhausted));
            }
            pending.put("to_model", candidate.model());
            pending.put("to_runner", candidate.runner());
            pending.put("to_effort", candidate.effort());
            ctx.report().put("failover_pending", pending);
            ctx.report().put("resolution", pinHolds
                    ? "stage " + state.stageKey + " is pinned with --use and failover.on_pinned is "
                            + "'confirm'. Record the choice with `oseer approve <run-id> "
                            + "--decision switch`, then re-run with `--continue <run-id>`; "
                            + "or set failover.on_pinned: auto to switch unattended."
                    : "policy failover.on_vendor_failure is 'confirm'. "
                            + "Record the choice with `oseer approve <run-id> --decision switch`, "
                            + "then re-run with `--continue <run-id>`; or set "
                            + "failover.on_vendor_failure: auto to let Overseer switch unattended.");
            return new Action.Stop(RoleReportBuilder.persistRoleOutcome(
                    ctx.ledger(), ctx.reportStem(), false, "role_failover_requires_confirmation",
                    ctx.role(), ctx.profile(), ctx.resolution(), ctx.report(), ctx.attempts(),
                    ctx.spent(), ctx.roleFailovers()));
        } else if (candidate != null && bounded && !"stop".equals(mode) && !pinHolds) {
            ctx.report().put("failover_bound", candidate.name());
            ctx.report().put("resolution", "another profile could fill this role, but "
                    + "failover.max_per_stage (" + maxSwitches + ") already allowed "
                    + state.vendorFailovers + " substitution(s) on this attempt");
        } else if (candidate != null) {
            ctx.report().put("failover_declined_by_policy", candidate.name());
            ctx.report().put("resolution", "another profile could fill this role, but "
                    + setting + " is 'stop'");
        } else if (!next.blocked().isEmpty()) {
            ctx.report().put("resolution", "automatic failover refused: "
                    + next.blocked().getFirst().rule());
        } else if (!next.rejected().isEmpty()) {
            ctx.report().put("failover_rejected", next.rejected());
            ctx.report().put("resolution", "no other profile can fill this role: "
                    + next.rejected());
        } else {
            ctx.report().put("resolution", state.apiFallbackActive
                    ? "no eligible profile remains in roles." + ctx.role() + ".api_fallback_profiles"
                    : "no other profile can fill this role");
        }
        return new Action.ContinueToPersist();
    }

    boolean hasAuthorizedFailover(String stageKey, String role) {
        return authorizedFailover.containsKey(stageKey)
                || (role != null && authorizedFailover.containsKey(role));
    }

    private boolean isPreAuthorized(Profile candidate, String stageKey, String role) {
        return candidate.name().equals(authorizedFailover.get(stageKey))
                || candidate.name().equals(authorizedFailover.get(role));
    }

    private static String independenceNote(Profile candidate, RoleResolver.Writers writers) {
        if (writers.vendors().isEmpty()) {
            return "no writer has run yet in this workflow, so independence is unaffected";
        }
        String wrote = String.join(", ", new TreeSet<>(writers.vendors()));
        if (writers.contains(candidate.vendor())) {
            return "the candidate shares a vendor with a writer of this candidate (" + wrote
                    + "); a role that requires an independent vendor will refuse it";
        }
        return "the candidate differs from every vendor that wrote this candidate (" + wrote
                + "), so independence is preserved";
    }
}
