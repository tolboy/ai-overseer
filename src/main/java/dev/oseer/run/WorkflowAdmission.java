package dev.oseer.run;

import dev.oseer.config.ModelDeveloper;
import dev.oseer.config.Policy;
import dev.oseer.config.Profile;
import dev.oseer.config.RunOverride;
import dev.oseer.config.TaskSpec;
import dev.oseer.config.UserConfig;
import dev.oseer.config.Workflow;
import dev.oseer.role.RoleResolver;
import dev.oseer.role.RoleRunner;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Applies the same stage and profile checks to previews and live dispatch plans. */
final class WorkflowAdmission {
    private WorkflowAdmission() {}

    /**
     * The first judging stage no reader could fill against its preceding writers, as the chain would
     * dispatch, or null when every one can be. Asked once, before the first paid call.
     *
     * The writer is the profile the roster would actually choose, so a `first` strategy is
     * answered exactly and a rotating one is answered for the profile whose turn it is. A
     * chain with no writing stage has nothing to differ from here; its provenance question is
     * answered by the writer set instead.
     */
    static Map<String, Object> readerGap(Path root, Workflow workflow, UserConfig user,
                                                 TaskSpec.ResolvedTask task, boolean reviewByRisk,
                                                 RoleRunner roles) {
        return readerGap(root, workflow, user, task, reviewByRisk, roles, RunOverride.NONE);
    }

    static Map<String, Object> readerGap(Path root, Workflow workflow, UserConfig user,
                                                 TaskSpec.ResolvedTask task, boolean reviewByRisk,
                                                 RoleRunner roles, RunOverride overlay) {
        RunOverride applied = overlay == null ? RunOverride.NONE : overlay;
        RoleResolver.Writers wouldWrite = initialPreviewWriters(task);
        boolean hasReader = false;
        for (Workflow.Stage stage : workflow.stages()) {
            if (stage.kind() != Workflow.Kind.ROLE) continue;
            if (skipReason(stage, user, task, reviewByRisk) != null) continue;
            int position = workflow.rotationPositionOf(stage);
            boolean reader = judgesCandidate(stage, task);
            hasReader |= reader;
            RoleResolver.Writers judgedBy = reader
                    ? wouldWrite : RoleResolver.Writers.NONE;
            Profile chosen = roles.peek(root, user, stage.name(), stage.role(),
                    judgedBy, position);
            if (chosen != null) {
                Profile effective = applied.adapt(stage.name(), chosen, user.profiles(), user);
                wouldWrite = withPreviewWriter(wouldWrite, effective == null ? chosen : effective);
                continue;
            }
            // A missing writer is a routing failure, not proof that the following readers
            // are impossible. Neither preflight nor preview advances rotation or dispatches.
            if (!reader || (!task.reviewOnly() && wouldWrite.vendors().isEmpty())) continue;
            Map<String, String> refused = roles.explainFill(user, stage.name(), stage.role(),
                    wouldWrite, position);
            if (refused == null && !task.reviewOnly()) continue;
            Map<String, Object> gap = new LinkedHashMap<>();
            gap.put("role", stage.role());
            gap.put("needed_for", stage.name());
            gap.put("blocked_at", "preflight");
            gap.put("rejected_profiles", refused == null ? Map.of() : refused);
            gap.put("writer_vendors", wouldWrite.vendors().stream().sorted().toList());
            gap.put("writer_profiles", wouldWrite.profiles().stream().sorted().toList());
            // Keep the single-writer fields for existing consumers.
            if (wouldWrite.vendors().size() == 1)
                gap.put("must_differ_from_vendor", wouldWrite.vendors().iterator().next());
            if (wouldWrite.profiles().size() == 1)
                gap.put("writer_profile", wouldWrite.profiles().iterator().next());
            gap.put("exhausted_profiles", List.copyOf(roles.exhaustedProfiles()));
            gap.put("message", "no profile can fill role '" + stage.role() + "' for stage '"
                    + stage.name() + "' after the preceding writers " + wouldWrite.profiles()
                    + " (vendors " + wouldWrite.vendors() + ") have written the candidate ("
                    + (refused == null ? Map.of() : refused) + "). Add a profile from another vendor"
                    + (task.reviewOnly() ? "" : ", or declare a same_vendor_peer pair in policy.yaml and set "
                    + "review_assurance: same_vendor_peer on the task if that weaker check is acceptable")
                    + "; nothing was dispatched.");
            return gap;
        }
        // The review-fix audit is dispatched to a reviewer stage only (a visual_qa stage
        // judges the candidate but never audits), so ask exactly what the audit will ask.
        if ((task.reviewOnly() && !hasReader)
                || (task.auditFirst() && firstReader(workflow, user, task, reviewByRisk) == null)) {
            // Caught here, in preview and preflight, rather than after the baseline gates
            // have run and the audit finds no reader (audit_reader_unavailable).
            return Map.of("role", "reviewer", "blocked_at", "preflight",
                    "message", "mode: " + (task.reviewOnly() ? "review" : "review-fix")
                            + " requires an active review stage. Configure a reviewer in "
                            + "policy.yaml and a workflow stage whose conditions match this task.");
        }
        return null;
    }

    /**
     * Whether live routing could still pair an admissible writer with a reader, using the
     * same pin and candidate rules as dispatch and without calling a model or a readiness check.
     *
     * A vendor that merely exists on the roster is not enough. A pinned writer cannot be
     * swapped, and a pinned reader has to accept the writers that assignment leaves. When
     * no such assignment exists the independence gap is a real stop.
     */
    static boolean routingCanResolveReaderGap(Path root, Workflow workflow, UserConfig user,
                                               TaskSpec.ResolvedTask task, boolean reviewByRisk,
                                               RoleRunner roles, RunOverride overlay) {
        return routableAssignment(root, workflow, user, task, reviewByRisk, roles, overlay) != null;
    }

    /**
     * One writer profile per stage that lets every active reader resolve, or null when no
     * combination admitted by the router does. The default roster choice is tried first.
     * Pins and an Orca host fix that stage to the profile peek would dispatch.
     */
    static Map<String, String> routableAssignment(Path root, Workflow workflow, UserConfig user,
                                                   TaskSpec.ResolvedTask task, boolean reviewByRisk,
                                                   RoleRunner roles, RunOverride overlay) {
        if (root == null || workflow == null || user == null || user.policy() == null
                || task == null || roles == null) return null;
        RunOverride applied = overlay == null ? RunOverride.NONE : overlay;
        List<Workflow.Stage> active = new ArrayList<>();
        for (Workflow.Stage stage : workflow.stages()) {
            if (stage.kind() != Workflow.Kind.ROLE) continue;
            if (skipReason(stage, user, task, reviewByRisk) != null) continue;
            active.add(stage);
        }
        Map<String, String> found = searchAssignment(0, active, initialPreviewWriters(task),
                new LinkedHashMap<>(), root, workflow, user, task, roles, applied);
        return found == null ? null : Map.copyOf(found);
    }

    private static Map<String, String> searchAssignment(int index, List<Workflow.Stage> stages,
                                                         RoleResolver.Writers written,
                                                         Map<String, String> choices,
                                                         Path root, Workflow workflow, UserConfig user,
                                                         TaskSpec.ResolvedTask task, RoleRunner roles,
                                                         RunOverride overlay) {
        if (index >= stages.size()) return choices;
        Workflow.Stage stage = stages.get(index);
        if (judgesCandidate(stage, task)) {
            if (!readerFits(root, workflow, user, stage, written, roles, overlay)) return null;
            return searchAssignment(index + 1, stages, written, choices, root, workflow, user,
                    task, roles, overlay);
        }
        boolean fixed = writerFixed(stage, roles, overlay);
        List<Profile> pool = writerPool(root, workflow, user, stage, roles, overlay, fixed);
        if (pool.isEmpty()) {
            // A pin that names nobody cannot be routed around. An unfilled writer is the
            // same hole the default preview already reports, and it does not by itself
            // prove the readers are impossible.
            return fixed ? null : searchAssignment(index + 1, stages, written, choices,
                    root, workflow, user, task, roles, overlay);
        }
        for (Profile profile : pool) {
            Map<String, String> next = new LinkedHashMap<>(choices);
            next.put(stage.name(), profile.name());
            Map<String, String> found = searchAssignment(index + 1, stages,
                    withPreviewWriter(written, profile), next, root, workflow, user, task,
                    roles, overlay);
            if (found != null) return found;
        }
        return null;
    }

    private static boolean writerFixed(Workflow.Stage stage, RoleRunner roles, RunOverride overlay) {
        return roles.pinnedForRouting(stage.name(), stage.role()) || overlay.hostedOnOrca(stage.name());
    }

    /** Admissible writers for one stage, default peek first. Empty when the pin cannot run. */
    private static List<Profile> writerPool(Path root, Workflow workflow, UserConfig user,
                                             Workflow.Stage stage, RoleRunner roles,
                                             RunOverride overlay, boolean fixed) {
        int position = workflow.rotationPositionOf(stage);
        if (fixed) {
            Profile pinned = admitted(root, user, stage, RoleResolver.Writers.NONE, roles, overlay, position);
            return pinned == null || pinned.readOnly() ? List.of() : List.of(pinned);
        }
        List<Profile> pool = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        Policy.RoleSpec spec = user.policy().roles().get(stage.role());
        for (RoleResolver.Candidate candidate : roles.routingCandidates(
                user, stage.name(), stage.role(), RoleResolver.Writers.NONE)) {
            if (!candidate.eligible()) continue;
            Profile profile = user.profiles().get(candidate.profile());
            if (profile == null || profile.readOnly()) continue;
            if (overlay.problem(stage.name(), profile, user.profiles(), user) != null) continue;
            Profile effective = overlay.adapt(stage.name(), profile, user.profiles(), user);
            if (effective == null || effective.readOnly() || !seen.add(effective.name())) continue;
            pool.add(effective);
        }
        Profile preferred = admitted(root, user, stage, RoleResolver.Writers.NONE, roles, overlay, position);
        if (preferred != null && !preferred.readOnly()) {
            pool.removeIf(profile -> profile.name().equals(preferred.name()));
            pool.add(0, preferred);
        }
        if (spec == null || pool.size() < 2) return pool;
        List<Profile> starters = new ArrayList<>();
        for (Profile profile : pool) {
            if (!spec.standby(profile.name())) starters.add(profile);
        }
        // Live routing (ModelRoutingPlan.permitted) refuses a standby writer whenever any
        // non-standby writer is eligible, so preview must not promise one either.
        return starters.isEmpty() ? pool : starters;
    }

    private static boolean readerFits(Path root, Workflow workflow, UserConfig user,
                                       Workflow.Stage stage, RoleResolver.Writers written,
                                       RoleRunner roles, RunOverride overlay) {
        int position = workflow.rotationPositionOf(stage);
        if (writerFixed(stage, roles, overlay)) {
            return admitted(root, user, stage, written, roles, overlay, position) != null;
        }
        for (RoleResolver.Candidate candidate : roles.routingCandidates(
                user, stage.name(), stage.role(), written)) {
            if (!candidate.eligible()) continue;
            Profile profile = user.profiles().get(candidate.profile());
            if (profile == null) continue;
            if (overlay.problem(stage.name(), profile, user.profiles(), user) != null) continue;
            return true;
        }
        return false;
    }

    /** Peek plus the overlay delivery check. Null when the roster or the overlay refuses. */
    private static Profile admitted(Path root, UserConfig user, Workflow.Stage stage,
                                     RoleResolver.Writers writers, RoleRunner roles,
                                     RunOverride overlay, int position) {
        Profile peeked = roles.peek(root, user, stage.name(), stage.role(), writers, position);
        if (peeked == null) return null;
        if (overlay.problem(stage.name(), peeked, user.profiles(), user) != null) return null;
        return peeked;
    }

    static boolean allowsSameVendorPeer(TaskSpec.ResolvedTask task) {
        return task != null && !task.reviewOnly() && "same_vendor_peer".equals(task.reviewAssurance());
    }

    static RoleResolver.Writers initialPreviewWriters(TaskSpec.ResolvedTask task) {
        return new RoleResolver.Writers(new HashSet<>(task.priorWriters()),
                Set.of(), true, allowsSameVendorPeer(task));
    }

    static RoleResolver.Writers withPreviewWriter(RoleResolver.Writers written,
                                                          Profile profile) {
        if (profile == null || profile.readOnly()) return written;
        Set<String> vendors = new HashSet<>(written.vendors());
        Set<String> profiles = new HashSet<>(written.profiles());
        Set<String> models = new HashSet<>(written.models());
        boolean known = written.known();
        boolean modelsKnown = written.modelsKnown();
        String effectiveModel = profile.model();
        if (effectiveModel != null && !effectiveModel.isBlank()) {
            models.add(effectiveModel.trim());
        } else {
            modelsKnown = false;
        }
        String savedVendor = profile.independenceVendor();
        if (ModelDeveloper.isUnprovenDeveloper(savedVendor)) {
            known = false;
            String dev = ModelDeveloper.of(effectiveModel);
            if (dev != null && !ModelDeveloper.isUnprovenDeveloper(dev)) {
                vendors.add(dev);
            }
        } else {
            String dev = effectiveModel != null ? ModelDeveloper.of(effectiveModel) : null;
            if (dev != null && !ModelDeveloper.isUnprovenDeveloper(dev)) {
                vendors.add(dev);
            } else {
                vendors.add(savedVendor);
            }
        }
        profiles.add(profile.name());
        return new RoleResolver.Writers(vendors, profiles, known, written.peerAllowed(), models, modelsKnown);
    }

    /**
     * The paying profile with no declared per-call bound, when the task asked for a strict
     * money cap, or null when every candidate declares one.
     *
     * Routing does not only consult {@link Policy.RoleSpec#profiles()}: a {@code --use} pin,
     * a {@code --host} twin, an escalation rung and an authorised substitution can all select
     * a verified profile from the operator's roster. A cap that ignored those spent under a
     * number it had never reserved.
     */
    static Map<String, Object> strictCapGap(Workflow workflow, UserConfig user,
                                                    TaskSpec.ResolvedTask task, boolean reviewByRisk,
                                                    RunOverride overlay,
                                                    Map<String, String> substitutions) {
        if (user.policy() == null) return null;
        for (Workflow.Stage stage : workflow.stages()) {
            if (stage.kind() != Workflow.Kind.ROLE) continue;
            if (skipReason(stage, user, task, reviewByRisk) != null) continue;
            for (Profile profile : selectableProfiles(stage, user, overlay,
                    substitutions)) {
                if (profile.maxCostUsd() != null) continue;
                Map<String, Object> gap = new LinkedHashMap<>();
                gap.put("stage", stage.name());
                gap.put("role", stage.role());
                gap.put("profile", profile.name());
                gap.put("message", "budgets.cost_cap: strict needs a proven upper bound for every "
                        + "call it may admit, and profile '" + profile.name() + "' (stage '"
                        + stage.name()
                        + "') declares no limits.max_cost_usd. Declare one from that vendor's "
                        + "measured worst case, or set cost_cap: threshold to keep max_cost_usd as "
                        + "a threshold on reported spend; nothing was dispatched.");
                return gap;
            }
        }
        return null;
    }

    /**
     * The worst-case price of each paying stage under a strict cap: the largest declared
     * bound among the profiles routing can actually select. Preparation stages are already
     * spent when the loop starts and do not need reserving. The dispatch gate then overwrites
     * the stage with the selected profile's own bound.
     */
    static Map<String, Double> strictBounds(Workflow workflow, UserConfig user,
                                                    TaskSpec.ResolvedTask task, boolean reviewByRisk,
                                                    RunOverride overlay,
                                                    Map<String, String> substitutions) {
        Map<String, Double> bounds = new LinkedHashMap<>();
        for (Workflow.Stage stage : workflow.stages()) {
            if (stage.kind() != Workflow.Kind.ROLE) continue;
            if (skipReason(stage, user, task, reviewByRisk) != null) continue;
            double worst = 0;
            for (Profile profile : selectableProfiles(stage, user, overlay,
                    substitutions)) {
                if (profile.maxCostUsd() != null) {
                    worst = Math.max(worst, profile.maxCostUsd());
                }
            }
            bounds.put(stage.name(), worst);
        }
        // The first pass also owes the audit (the first reader's worst case) and every
        // subtask after the first (the implementer's), each under its own key so the
        // dispatch that pays it marks it paid.
        if (task.auditFirst()) {
            Workflow.Stage reader = firstReader(workflow, user, task, reviewByRisk);
            if (reader != null && bounds.containsKey(reader.name())) bounds.put(AUDIT_STAGE, bounds.get(reader.name()));
        }
        Workflow.Stage writer = firstImplementer(workflow, user, task, reviewByRisk);
        if (writer != null && bounds.containsKey(writer.name())) {
            for (int number = 2; number <= task.subtasks().size(); number++) {
                bounds.put(subtaskStage(writer, number), bounds.get(writer.name()));
            }
        }
        return bounds;
    }

    /**
     * Every profile this stage might dispatch: the policy list, a pin, a host twin of those,
     * an escalation rung of the same role, and a substitution a person already authorised.
     */
    static List<Profile> selectableProfiles(Workflow.Stage stage,
            UserConfig user, RunOverride overlay, Map<String, String> substitutions) {
        LinkedHashSet<String> names = new LinkedHashSet<>();
        Policy.RoleSpec spec = user.policy() == null ? null : user.policy().roles().get(stage.role());
        if (spec != null) names.addAll(spec.profiles());
        if (overlay != null) {
            String pin = overlay.pinnedProfile(stage.name());
            if (pin != null) names.add(pin);
        }
        if (substitutions != null) {
            String named = substitutions.get(stage.name());
            if (named == null) named = substitutions.get(stage.role());
            if (named != null) names.add(named);
        }
        Policy.Escalation ladder = user.policy() == null ? null : user.policy().escalation();
        if (ladder != null) {
            for (Policy.Escalation.Rung rung : ladder.rungs()) {
                if ("implementer".equals(stage.role())) names.add(rung.implementer());
                else if ("reviewer".equals(stage.role())) names.add(rung.reviewer());
            }
        }
        List<Profile> profiles = new ArrayList<>();
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        for (String name : names) {
            Profile profile = user.profiles().get(name);
            if (profile == null) continue;
            if (overlay != null) profile = overlay.adapt(stage.name(), profile, user.profiles(), user);
            if (profile == null || !seen.add(profile.name())) continue;
            profiles.add(profile);
        }
        return profiles;
    }

    /**
     * The budget plan this loop records, from the same skip predicate it routes by.
     *
     * The preparation reservation calls this before the planner is paid so {@code run.json}
     * and the summary written a moment later cannot disagree about which stages count or
     * whether the cap can finish them.
     */
    static CallPlan planFor(Workflow workflow, UserConfig user, TaskSpec.ResolvedTask task,
                            List<String> preparationStages) {
        boolean reviewByRisk = user.policy() != null && user.policy().reviewRequired(task.risk());
        return new CallPlan(workflow,
                stage -> skipReason(stage, user, task, reviewByRisk) != null,
                preparationStages, firstPassExtras(workflow, user, task, reviewByRisk));
    }

    /** Budget key for the review-fix audit, a reader call before the chain starts. */
    static final String AUDIT_STAGE = "audit";

    /** Budget key for subtask {@code number} (2..n) of a split implementer stage. */
    static String subtaskStage(Workflow.Stage stage, int number) {
        return stage.name() + "#subtask-" + number;
    }

    /**
     * The calls a task's own shape adds to the first pass: the review-fix audit, and the
     * second and later subtasks of the first implementer stage (#27, #31).
     */
    static List<String> firstPassExtras(Workflow workflow, UserConfig user, TaskSpec.ResolvedTask task,
                                        boolean reviewByRisk) {
        List<String> extras = new java.util.ArrayList<>();
        if (task.auditFirst()) extras.add(AUDIT_STAGE);
        Workflow.Stage writer = firstImplementer(workflow, user, task, reviewByRisk);
        if (writer != null) {
            for (int number = 2; number <= task.subtasks().size(); number++) extras.add(subtaskStage(writer, number));
        }
        return extras;
    }

    static Workflow.Stage firstImplementer(Workflow workflow, UserConfig user, TaskSpec.ResolvedTask task,
                                           boolean reviewByRisk) {
        for (Workflow.Stage stage : workflow.stages()) {
            if (stage.kind() == Workflow.Kind.ROLE && "implementer".equals(stage.role())
                    && skipReason(stage, user, task, reviewByRisk) == null) return stage;
        }
        return null;
    }

    static Workflow.Stage firstReader(Workflow workflow, UserConfig user, TaskSpec.ResolvedTask task,
                                      boolean reviewByRisk) {
        for (Workflow.Stage stage : workflow.stages()) {
            if (stage.kind() == Workflow.Kind.ROLE && "reviewer".equals(stage.role())
                    && skipReason(stage, user, task, reviewByRisk) == null) return stage;
        }
        return null;
    }

    /**
     * Why a stage will not run at all, or null when it will.
     *
     * Shared by the loop, previews, and the preparation reservation so they agree on which
     * stages the run owes.
     */
    static String skipReason(Workflow.Stage stage, UserConfig user,
                                     TaskSpec.ResolvedTask task, boolean reviewByRisk) {
        if (stage.kind() == Workflow.Kind.ROLE) {
            // A review-only task judges a candidate somebody else already wrote. A writing
            // stage would add an author the readers then have to differ from — and a planned
            // implementer used to do exactly that in the preview, refusing a reader whose
            // vendor nobody was ever going to dispatch as a writer.
            if (task.reviewOnly() && !RoleResolver.judges(stage.role())) return "review_only";
            boolean configured = user.policy() != null
                    && user.policy().roles().containsKey(stage.role());
            if (!configured) return "role_not_configured";
        }
        for (String condition : stage.when()) {
            if (!holds(condition, task, reviewByRisk)) return "condition_not_met:" + condition;
        }
        return null;
    }

    static boolean judgesCandidate(Workflow.Stage stage, TaskSpec.ResolvedTask task) {
        return stage.kind() == Workflow.Kind.ROLE && (stage.onFindings() != null
                || (task.reviewOnly() && RoleResolver.judges(stage.role())));
    }

    /**
     * The operator's overlay, checked against the roster before anyone is paid.
     *
     * Three faults are knowable from configuration alone and all three used to surface as
     * something other than themselves. A stage name nobody in this workflow answers to
     * simply did nothing, silently — the commonest way to type one of these flags wrong.
     * An effort a runner cannot deliver was written into the evidence and never sent. A
     * {@code host: orca} on a profile with tool grants dropped them and kept the stamp. So
     * this runs first among the preflights: it is the cheapest of them, and the one whose
     * mistakes are a person's typing rather than a roster that has thinned.
     */
    static Map<String, Object> overlayGap(Path root, Workflow workflow, UserConfig user,
                                           TaskSpec.ResolvedTask task, boolean reviewByRisk,
                                           RoleRunner roles, RunOverride overlay) {
        return overlayGap(root, workflow, user, task, reviewByRisk, roles, overlay, Set.of());
    }

    static Map<String, Object> overlayGap(Path root, Workflow workflow, UserConfig user,
                                           TaskSpec.ResolvedTask task, boolean reviewByRisk,
                                           RoleRunner roles, RunOverride overlay,
                                           Set<String> bootstrapStages) {
        if (overlay == null || overlay.isEmpty()) return null;
        Set<String> acceptedBootstrap = bootstrapStages == null ? Set.of() : bootstrapStages;
        Set<String> named = new LinkedHashSet<>();
        for (Workflow.Stage stage : workflow.stages()) named.add(stage.name());
        for (String stage : overlay.stages()) {
            if (named.contains(stage) || acceptedBootstrap.contains(stage)) continue;
            Set<String> known = new LinkedHashSet<>(named);
            known.addAll(acceptedBootstrap);
            Map<String, Object> gap = new LinkedHashMap<>();
            gap.put("stage", stage);
            gap.put("code", "run_override_unknown_stage");
            gap.put("stop_reason", "run_override_invalid");
            gap.put("known_stages", List.copyOf(known));
            gap.put("message", "no stage called '" + stage + "' in this workflow, so the overlay "
                    + "naming it would do nothing. The stages that run are " + known
                    + ". Overlays are keyed by stage, not by role: two reviewer stages share a "
                    + "role and only one of them is the one you meant.");
            return gap;
        }
        // Machine gates and the browser harness have no profile, effort or host to change.
        // An overlay naming one was accepted and then skipped by every loop below, so
        // `--host browser=orca` ran exactly what it would have run without it.
        for (Workflow.Stage stage : workflow.stages()) {
            if (stage.kind() == Workflow.Kind.ROLE || !overlay.stages().contains(stage.name())) continue;
            List<String> roleStages = workflow.stages().stream()
                    .filter(candidate -> candidate.kind() == Workflow.Kind.ROLE)
                    .map(Workflow.Stage::name).toList();
            Map<String, Object> gap = new LinkedHashMap<>();
            gap.put("stage", stage.name());
            gap.put("kind", stage.kind().name().toLowerCase(Locale.ROOT));
            gap.put("code", "run_override_not_a_role_stage");
            gap.put("stop_reason", "run_override_invalid");
            gap.put("role_stages", roleStages);
            gap.put("message", "stage '" + stage.name() + "' is "
                    + (stage.kind() == Workflow.Kind.MACHINE_GATES ? "the machine gates"
                        : "the browser harness")
                    + ", which no profile fills, so --use, --effort and --host have nothing to "
                    + "change there and would be ignored. The stages an overlay can change are "
                    + roleStages + "; nothing was dispatched.");
            return gap;
        }
        for (Workflow.Stage stage : workflow.stages()) {
            if (stage.kind() != Workflow.Kind.ROLE) continue;
            if (skipReason(stage, user, task, reviewByRisk) != null) continue;
            // `peek` has already applied whatever the overlay could honour, so what comes
            // back is either the adapted profile — asked again, it reports no problem — or
            // the untouched one, which is exactly the case with something to say.
            Profile chosen = roles.peek(root, user, stage.name(), stage.role(),
                    RoleResolver.Writers.NONE, workflow.rotationPositionOf(stage));
            if (chosen == null) continue;
            String problem = overlay.problem(stage.name(), chosen, user.profiles(), user);
            if (problem == null) continue;
            Map<String, Object> gap = new LinkedHashMap<>();
            gap.put("stage", stage.name());
            gap.put("role", stage.role());
            gap.put("profile", chosen.name());
            gap.put("code", "run_override_undeliverable");
            gap.put("stop_reason", "run_override_invalid");
            gap.put("message", problem);
            return gap;
        }
        for (String stage : acceptedBootstrap) {
            if (!overlay.stages().contains(stage)) continue;
            String role = Preparation.STAGE_PREPARE.equals(stage) ? "planner"
                    : Preparation.STAGE_PLAN_REVIEW.equals(stage) ? "plan_reviewer" : null;
            if (role == null) continue;
            Profile chosen = roles.peek(root, user, stage, role, RoleResolver.Writers.NONE, 0);
            if (chosen == null) continue;
            String problem = overlay.problem(stage, chosen, user.profiles(), user);
            if (problem == null) continue;
            Map<String, Object> gap = new LinkedHashMap<>();
            gap.put("stage", stage);
            gap.put("role", role);
            gap.put("profile", chosen.name());
            gap.put("code", "run_override_undeliverable");
            gap.put("stop_reason", "run_override_invalid");
            gap.put("message", problem);
            return gap;
        }
        return null;
    }

    /**
     * The first judging stage nobody can fill because its candidates may write, or null.
     *
     * The resolver refuses such a profile outright. Checked here, before anyone is paid and
     * ahead of the reader and tooling checks, because both would describe the same roster
     * wrongly: as a missing independent vendor, or as a visual profile to verify.
     */
    static Map<String, Object> judgeGap(Workflow workflow, UserConfig user,
                                                TaskSpec.ResolvedTask task, boolean reviewByRisk,
                                                RoleRunner roles) {
        for (Workflow.Stage stage : workflow.stages()) {
            if (stage.kind() != Workflow.Kind.ROLE || !RoleResolver.judges(stage.role())) continue;
            if (skipReason(stage, user, task, reviewByRisk) != null) continue;
            String message = Preparation.writableJudge(roles, user, stage.name(),
                    stage.role());
            if (message == null) continue;
            Map<String, Object> gap = new LinkedHashMap<>();
            gap.put("stage", stage.name());
            gap.put("role", stage.role());
            gap.put("code", RoleResolver.JUDGE_NOT_READ_ONLY);
            gap.put("blocked_at", "preflight");
            gap.put("message", message);
            return gap;
        }
        return null;
    }

    /**
     * The tools a stage's profile would need, checked before anyone is paid.
     *
     * Two faults are visible from the roster alone. A stage that declares `evidence: agent`
     * needs a visual profile that declared it takes its own screenshots; a profile that
     * names an MCP configuration needs the file to exist. Either one found at dispatch has
     * already spent the implementer and every reader before it — measured on the harness's
     * missing browser, where the same lesson cost an implementer and a passed review.
     */
    static Map<String, Object> toolingGap(Path root, Workflow workflow, UserConfig user,
                                           TaskSpec.ResolvedTask task, boolean reviewByRisk,
                                           RoleRunner roles) {
        for (Workflow.Stage stage : workflow.stages()) {
            if (stage.kind() != Workflow.Kind.ROLE) continue;
            if (skipReason(stage, user, task, reviewByRisk) != null) continue;
            Profile chosen = roles.peek(root, user, stage.name(), stage.role(),
                    RoleResolver.Writers.NONE, workflow.rotationPositionOf(stage));
            // Nobody to fill a required visual role used to fall through to dispatch, so the
            // writer and both readers ran and then the look stage died unverified. Bakery
            // would have paid that bill. Surface it here, with the resolver's reasons.
            if (chosen == null) {
                if (!"visual_qa".equals(stage.role())) continue;
                Map<String, Object> gap = new LinkedHashMap<>();
                gap.put("stage", stage.name());
                gap.put("role", stage.role());
                gap.put("code", "visual_qa_unavailable");
                gap.put("stop_reason", "visual_qa_unavailable");
                Map<String, String> rejected = roles.explainFill(user, stage.name(), stage.role(),
                        RoleResolver.Writers.NONE, workflow.rotationPositionOf(stage));
                gap.put("rejected_profiles", rejected == null ? Map.of() : rejected);
                gap.put("message", "visual QA is required and no eligible profile can fill stage '"
                        + stage.name() + "'"
                        + (rejected == null || rejected.isEmpty() ? "." : ": " + rejected)
                        + " For an MCP camera, run the profile's probe against your server, then "
                        + "`oseer profiles --verify <profile> --confirm`. Do not start the loop "
                        + "until that stamp exists.");
                return gap;
            }
            Map<String, Object> gap = new LinkedHashMap<>();
            gap.put("stage", stage.name());
            gap.put("role", stage.role());
            gap.put("profile", chosen.name());
            if (chosen.mcpConfig() != null && !Files.isRegularFile(user.resolve(chosen.mcpConfig()))) {
                gap.put("code", "mcp_config_missing");
                gap.put("stop_reason", "mcp_config_missing");
                gap.put("message", "profile '" + chosen.name() + "' names mcp.config "
                        + chosen.mcpConfig() + ", which does not exist under the config home. "
                        + "Write the vendor's MCP configuration there, or remove mcp.config and "
                        + "the {{mcp_config}} argument from the profile.");
                return gap;
            }
            if (stage.acquiresEvidence() && (chosen.vision() == null || !chosen.vision().acquires())) {
                gap.put("code", "visual_qa_no_acquiring_profile");
                gap.put("stop_reason", "visual_qa_unavailable");
                gap.put("message", "stage '" + stage.name() + "' declares evidence: agent, so the "
                        + "visual role has to take its own screenshots, and profile '" + chosen.name()
                        + "' does not declare capabilities.vision.acquires: true. Declare it on a "
                        + "profile whose tools can drive the application, or give the stage a "
                        + "harness with sees:.");
                return gap;
            }
        }
        return null;
    }

    private static boolean holds(String condition, TaskSpec.ResolvedTask task, boolean reviewByRisk) {
        // review-fix is reviewed work whatever the risk rule says: its audit needs a reviewer.
        if ("review_required".equals(condition)) return task.reviewOnly() || task.auditFirst() || reviewByRisk;
        return Boolean.TRUE.equals(Workflow.conditionHolds(condition, task));
    }
}
