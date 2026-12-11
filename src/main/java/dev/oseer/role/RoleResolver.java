package dev.oseer.role;

import dev.oseer.config.ModelDeveloper;
import dev.oseer.config.Policy;
import dev.oseer.config.Profile;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Resolves capabilities in code; no model chooses which model should run. */
public final class RoleResolver {
    @FunctionalInterface
    public interface Availability { boolean available(Profile profile); }

    /**
     * Who has written into the candidate so far, as far as Overseer can prove.
     *
     * Independence used to be checked against the last implementer's vendor. That is the
     * wrong set: a writer that was failed over mid-edit, a fix round by a different vendor,
     * and every writer of every run a continuation inherits all left bytes in the tree, and
     * a reviewer sharing any of those vendors is reading its own work. So the resolver is
     * handed the whole set, and it is a set of vendors rather than a lineage of lines.
     *
     * {@code known} is false when Overseer cannot prove who wrote the candidate — a tree that
     * already differed from the diff base when the run started, or a resumed tree that no
     * recorded run left in that state. An unknown set refuses a strict {@code plan_reviewer}
     * before the vendor call. It does not refuse other readers; those verdicts stay
     * {@code unproven} rather than {@code independent}.
     *
     * @param peerAllowed whether the task's contract admits a same-vendor peer reading in
     *                    place of an independent one. Defaults to false: the peer pair is a
     *                    weaker assurance and a contract has to ask for it.
     */
    public record Writers(Set<String> vendors, Set<String> profiles, boolean known,
                          boolean peerAllowed, Set<String> models, boolean modelsKnown) {
        public static final Writers NONE = new Writers(Set.of(), Set.of(), true, false, Set.of(), true);

        public Writers(Set<String> vendors, Set<String> profiles, boolean known, boolean peerAllowed) {
            this(vendors, profiles, known, peerAllowed, Set.of(), true);
        }

        public Writers {
            vendors = vendors.stream()
                    .filter(v -> v != null && !v.isBlank())
                    .map(Profile::canonicalVendor)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
            profiles = Set.copyOf(profiles);
            models = models == null ? Set.of() : models.stream()
                    .filter(m -> m != null && !m.isBlank())
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
        }

        /** The legacy single-vendor form: one implementer, provenance known. */
        public static Writers of(String implementerVendor) {
            if (implementerVendor == null || implementerVendor.isBlank()) return NONE;
            return new Writers(Set.of(implementerVendor), Set.of(),
                    !ModelDeveloper.isUnprovenDeveloper(implementerVendor), false, Set.of(), true);
        }

        public Writers allowingPeer(boolean allowed) {
            return new Writers(vendors, profiles, known, allowed, models, modelsKnown);
        }

        public Writers withModels(Set<String> models, boolean modelsKnown) {
            return new Writers(vendors, profiles, known, peerAllowed, models, modelsKnown);
        }

        public boolean contains(String vendor) {
            return vendor != null && vendors.contains(Profile.canonicalVendor(vendor));
        }

        public boolean hasGenericVendor() {
            return vendors.stream().anyMatch(ModelDeveloper::isUnprovenDeveloper);
        }
    }

    /**
     * What a resolution can claim about the reader it chose.
     *
     * `independent`: the profile's vendor wrote nothing in the candidate, and the writer set
     * is known. `same_vendor_peer`: the profile is the declared peer reviewer of the one
     * writer, admitted by policy and by the task. `same_vendor_unverified`: a permissive
     * `plan_reviewer` policy (`require_independent_vendor: false`) admitted a reviewer from
     * the planner's vendor; honest non-independent label rather than falsely claiming
     * `independent`. `unproven`: the writer set is not known, so nothing can be said either
     * way. `none`: the role is not a reader of the candidate (a writer, a planner), so the
     * question does not arise.
     */
    public static final String INDEPENDENT = "independent";
    public static final String SAME_VENDOR_PEER = "same_vendor_peer";
    public static final String SAME_VENDOR_UNVERIFIED = "same_vendor_unverified";
    public static final String UNPROVEN = "unproven";
    public static final String NONE = "none";

    /**
     * Roles whose verdict is the check on somebody else's work: the code, the screenshots,
     * the contract. A judge that may write can change what it is judging, so it is refused
     * before dispatch rather than admitted as a writer. The write flag used to decide
     * whether independence was asked at all: a reviewer copied from an implementer with
     * {@code read_only: false} and the writer's vendor was labelled {@code none} and passed a
     * strict {@code require_independent_vendor: true} policy, reading its own vendor's work.
     */
    public static final Set<String> JUDGING_ROLES = Set.of("reviewer", "visual_qa", "plan_reviewer");

    /** The rejection a writable profile gets for a judging role. */
    public static final String JUDGE_NOT_READ_ONLY = "judge_not_read_only";

    public static boolean judges(String role) { return JUDGING_ROLES.contains(role); }

    /**
     * Static pin admission checks shared by live {@code resolvePinned} and new-goal preview:
     * role match, connection availability, harness coding verification, effort capability,
     * read-only judging, visual_qa vision verification, and profile verification.
     */
    public static String pinRejection(Profile profile, String role) {
        if (profile == null) return "unknown profile";
        if (role != null && !role.equals(profile.role())) return "role_mismatch";
        if (profile.connectionRef() != null && (profile.apiConnection() == null
                || !profile.apiConnection().enabled())) {
            return "connection_unavailable";
        }
        if (profile.harness() != null && !profile.verified()) return "harness_coding_unproven";
        if (dev.oseer.execution.EffortCapabilities.problem(profile) != null) {
            return "role_effort_unsupported";
        }
        if (judges(role) && !profile.readOnly()) return JUDGE_NOT_READ_ONLY;
        if ("visual_qa".equals(role) && !profile.hasVerifiedVision()) {
            return "vision_capability_unverified";
        }
        if (!profile.verified()) return "profile_unverified";
        return null;
    }

    public record Resolution(Profile selected, Map<String, String> rejected, String assurance) {
        public Resolution(Profile selected, Map<String, String> rejected) {
            this(selected, rejected, NONE);
        }
    }

    /**
     * No profile can fill the role. Carries the per-profile reasons rather than only a
     * message, because the caller's next move depends on them: a role nothing is configured
     * for needs an operator, and a role whose every vendor ran out needs a different vendor or
     * the passage of time.
     */
    public static final class Unresolvable extends IllegalStateException {
        private final Map<String, String> rejected;

        public Unresolvable(String message, Map<String, String> rejected) {
            super(message);
            this.rejected = Map.copyOf(rejected);
        }

        public Map<String, String> rejected() { return rejected; }

        /**
         * Whether every refusal was about who wrote the candidate rather than about the
         * roster. The loop reports that as `independent_review_unavailable`, a fact about
         * the writers, instead of `reviewer_failed`, which sends an operator to read a
         * transcript with no defect in it.
         */
        public boolean onlyIndependence() {
            if (rejected.isEmpty()) return false;
            return rejected.values().stream().allMatch(RoleResolver::isIndependenceReason);
        }
    }

    /** Reasons that name the writer set, not the roster. */
    public static boolean isIndependenceReason(String reason) {
        return reason != null && (reason.equals("same_vendor_as_writer")
                || reason.equals("shares_vendor_with_writer")
                || reason.equals("writer_provenance_unknown")
                || reason.equals("model_developer_unproven")
                || reason.equals("peer_not_allowed_by_task")
                || reason.equals("peer_same_model_as_writer")
                || reason.startsWith("peer_pair_invalid"));
    }

    public Resolution resolve(String role, Policy policy, Map<String, Profile> profiles,
                              String implementerVendor, long rotation, Availability availability) {
        return resolve(role, policy, profiles, Writers.of(implementerVendor), rotation, availability,
                Set.of());
    }

    /**
     * @param exhausted profiles that already reported an exhausted subscription during this
     *                  process. Their quota does not come back while a loop is running, so
     *                  re-dispatching one only converts budget into the same refusal.
     */
    public Resolution resolve(String role, Policy policy, Map<String, Profile> profiles,
                              String implementerVendor, long rotation, Availability availability,
                              Set<String> exhausted) {
        return resolve(role, policy, profiles, Writers.of(implementerVendor), rotation, availability,
                exhausted);
    }

    public Resolution resolve(String role, Policy policy, Map<String, Profile> profiles,
                              Writers writers, long rotation, Availability availability,
                              Set<String> exhausted) {
        return resolve(role, policy, profiles, writers, rotation, availability, exhausted, Set.of());
    }

    /**
     * @param vendorFailed profiles that already returned no artifact during this one role
     *                     dispatch. They stay eligible on a later dispatch: a network error
     *                     is not a spent subscription. Passing them in {@code exhausted}
     *                     would label the refusal as quota, which it is not.
     */
    public Resolution resolve(String role, Policy policy, Map<String, Profile> profiles,
                              Writers writers, long rotation, Availability availability,
                              Set<String> exhausted, Set<String> vendorFailed) {
        return resolve(role, policy, profiles, writers, rotation, availability,
                exhausted, vendorFailed, Set.of());
    }

    /**
     * @param unavailable profiles that already returned a location or eligibility refusal
     *                    during this process. They stay out for the rest of the process.
     *                    Passing them in {@code exhausted} would label the refusal as quota.
     *                    A different profile of the same vendor is not in this set.
     */
    public Resolution resolve(String role, Policy policy, Map<String, Profile> profiles,
                              Writers writers, long rotation, Availability availability,
                              Set<String> exhausted, Set<String> vendorFailed,
                              Set<String> unavailable) {
        return resolve(role, policy, profiles, writers, rotation, availability,
                exhausted, vendorFailed, unavailable, Set.of());
    }

    public Resolution resolve(String role, Policy policy, Map<String, Profile> profiles,
                              Writers writers, long rotation, Availability availability,
                              Set<String> exhausted, Set<String> vendorFailed,
                              Set<String> unavailable, Set<String> alreadyReviewed) {
        return resolve(role, policy, profiles, writers, rotation, availability,
                exhausted, vendorFailed, unavailable, alreadyReviewed, null, null, null);
    }

    public Resolution resolve(String role, Policy policy, Map<String, Profile> profiles,
                              Writers writers, long rotation, Availability availability,
                              Set<String> exhausted, Set<String> vendorFailed,
                              Set<String> unavailable, Set<String> alreadyReviewed,
                              String stage, dev.oseer.config.RunOverride overlay,
                              dev.oseer.config.UserConfig user) {
        Policy.RoleSpec roleSpec = policy.roles().get(role);
        Map<String, String> rejected = new LinkedHashMap<>();
        List<Profile> eligible = new ArrayList<>();
        Map<String, String> assurances = new LinkedHashMap<>();
        for (Candidate candidate : candidates(role, policy, profiles, writers, availability,
                exhausted, vendorFailed, unavailable, alreadyReviewed, stage, overlay, user)) {
            if (!candidate.eligible()) { rejected.put(candidate.profile(), candidate.rejected()); continue; }
            eligible.add(profiles.get(candidate.profile()));
            assurances.put(candidate.profile(), candidate.assurance());
        }
        if (eligible.isEmpty()) {
            throw new Unresolvable("no eligible profile for role " + role + ": " + rejected, rejected);
        }
        // Standby fallbacks fill a stage only through failover, or when nothing else is eligible.
        List<Profile> starters = eligible.stream().filter(p -> !roleSpec.standby(p.name())).toList();
        if (!starters.isEmpty()) eligible = new ArrayList<>(starters);
        // A later reviewer stage already dropped the profiles that read this candidate. The
        // rotation index was computed against the unfiltered roster; applying it to the
        // remainder would skip the next profile and pick the one after. Take the first
        // remaining name in policy order.
        int index = (alreadyReviewed != null && !alreadyReviewed.isEmpty()) || roleSpec.strategy().equals("first")
                ? 0 : Math.floorMod(rotation, eligible.size());
        Profile chosen = eligible.get(index);
        return new Resolution(chosen, Map.copyOf(rejected), assurances.get(chosen.name()));
    }

    /**
     * One profile the policy names for a role, with the resolver's verdict on it: the reason
     * it is refused, or the assurance it would read with.
     */
    public record Candidate(String profile, String rejected, String assurance) {
        public boolean eligible() { return rejected == null; }
    }

    /**
     * Every profile the policy names for {@code role}, in policy order, each with the verdict
     * {@link #resolve} reaches on it. {@code resolve} is built on this, so a surface that shows
     * why a candidate is out — the Overseer panel does — shows the resolver's own reason and
     * never one of its own.
     */
    public List<Candidate> candidates(String role, Policy policy, Map<String, Profile> profiles,
                                      Writers writers, Availability availability, Set<String> exhausted) {
        return candidates(role, policy, profiles, writers, availability, exhausted, Set.of());
    }

    public List<Candidate> candidates(String role, Policy policy, Map<String, Profile> profiles,
                                      Writers writers, Availability availability, Set<String> exhausted,
                                      Set<String> vendorFailed) {
        return candidates(role, policy, profiles, writers, availability, exhausted, vendorFailed, Set.of());
    }

    public List<Candidate> candidates(String role, Policy policy, Map<String, Profile> profiles,
                                      Writers writers, Availability availability, Set<String> exhausted,
                                      Set<String> vendorFailed, Set<String> unavailable) {
        return candidates(role, policy, profiles, writers, availability, exhausted, vendorFailed,
                unavailable, Set.of());
    }

    public List<Candidate> candidates(String role, Policy policy, Map<String, Profile> profiles,
                                      Writers writers, Availability availability, Set<String> exhausted,
                                      Set<String> vendorFailed, Set<String> unavailable,
                                      Set<String> alreadyReviewed) {
        return candidates(role, policy, profiles, writers, availability, exhausted, vendorFailed,
                unavailable, alreadyReviewed, null, null, null);
    }

    public List<Candidate> candidates(String role, Policy policy, Map<String, Profile> profiles,
                                      Writers writers, Availability availability, Set<String> exhausted,
                                      Set<String> vendorFailed, Set<String> unavailable,
                                      Set<String> alreadyReviewed, String stage,
                                      dev.oseer.config.RunOverride overlay,
                                      dev.oseer.config.UserConfig user) {
        Policy.RoleSpec roleSpec = policy.roles().get(role);
        if (roleSpec == null) throw new IllegalArgumentException("role is not configured: " + role);
        Writers known = writers == null ? Writers.NONE : writers;
        Set<String> failed = vendorFailed == null ? Set.of() : vendorFailed;
        Set<String> refusedHere = unavailable == null ? Set.of() : unavailable;
        List<Candidate> verdicts = new ArrayList<>();
        for (String name : roleSpec.profiles()) {
            Profile profile = profiles.get(name);
            if (profile == null) { verdicts.add(new Candidate(name, "profile_not_found", null)); continue; }
            if (!profile.role().equals(role)) { verdicts.add(new Candidate(name, "role_mismatch", null)); continue; }
            if (profile.connectionRef() != null && (profile.apiConnection() == null
                    || !profile.apiConnection().enabled())) {
                verdicts.add(new Candidate(name, "connection_unavailable", null));
                continue;
            }
            // Legacy offline contracts and stale capability receipts cannot enable a harness.
            if(dev.oseer.execution.EffortCapabilities.problem(profile)!=null){
                verdicts.add(new Candidate(name,"role_effort_unsupported",null)); continue;
            }
            if (profile.harness() != null && !profile.verified()) {
                verdicts.add(new Candidate(name, "harness_coding_unproven", null));
                continue;
            }
            // A judge that may write can change what it is judging: refused before anything
            // else is asked of it, pinned or rotated. See JUDGING_ROLES.
            if (judges(role) && !profile.readOnly()) {
                verdicts.add(new Candidate(name, JUDGE_NOT_READ_ONLY, null));
                continue;
            }
            if ("visual_qa".equals(role) && !profile.hasVerifiedVision()) {
                verdicts.add(new Candidate(name, "vision_capability_unverified", null));
                continue;
            }
            if (!profile.verified()) { verdicts.add(new Candidate(name, "profile_unverified", null)); continue; }
            if (alreadyReviewed != null && alreadyReviewed.contains(name)) {
                verdicts.add(new Candidate(name, "already_reviewed_this_run", null));
                continue;
            }
            if (exhausted.contains(name)) {
                verdicts.add(new Candidate(name, "quota_exhausted_this_run", null));
                continue;
            }
            if (refusedHere.contains(name)) {
                verdicts.add(new Candidate(name, "vendor_unavailable_this_run", null));
                continue;
            }
            if (failed.contains(name)) {
                verdicts.add(new Candidate(name, "vendor_failed_this_attempt", null));
                continue;
            }
            String assurance = effectiveAssurance(roleSpec, profile, stage, overlay, user, profiles, known);
            if (assurance.startsWith("refused:")) {
                verdicts.add(new Candidate(name, assurance.substring("refused:".length()), null));
                continue;
            }
            // The probe answers one question — is the executable there. Calling that
            // "unavailable or quota exhausted" claimed knowledge Overseer did not have; a spent
            // subscription is only ever learned by running, and is reported separately.
            if (!availability.available(profile)) {
                verdicts.add(new Candidate(name, "api".equals(profile.runner())
                        ? "connection_credential_unavailable" : "executable_not_found", null));
                continue;
            }
            verdicts.add(new Candidate(name, null, assurance));
        }
        return List.copyOf(verdicts);
    }

    /**
     * Effective-profile assurance shared across preview, routing, and live dispatch.
     * Applies any deliverable stage overlay before measuring peer/independence assurance so
     * a reviewer override to the writer's model is rejected in preview and a distinct
     * reviewer override is admitted even when the saved reviewer matched the writer.
     */
    public static String effectiveAssurance(Policy.RoleSpec spec, Profile saved, String stage,
                                            dev.oseer.config.RunOverride overlay,
                                            dev.oseer.config.UserConfig user,
                                            Map<String, Profile> profiles, Writers writers) {
        Profile effective = (overlay != null && stage != null)
                ? overlay.adapt(stage, saved, profiles, user) : saved;
        if (effective == null) effective = saved;
        Profile baseline = (profiles != null && profiles.containsKey(effective.name()))
                ? profiles.get(effective.name()) : saved;
        String developer = effective.independenceVendor();
        if (effective.readOnly() && effective.model() != null
                && !effective.model().equals(baseline.model())) {
            developer = ModelDeveloper.of(effective, effective.model(), user);
            if (developer == null || ModelDeveloper.ofProfile(effective) == null) {
                return "refused:model_developer_unproven";
            }
        }
        return assuranceOf(spec, effective, profiles, writers, developer, user);
    }

    /**
     * What this profile could claim about the candidate, or `refused:<reason>` when it may not
     * read it at all.
     *
     * A writer is never measured against the writer set: an implementer re-dispatched for a
     * fix round shares a vendor with itself, and that is the point of the round. A reader
     * whose vendor wrote nothing is independent when the writers are known. A reader whose
     * vendor did write is refused under a strict policy. Other readers are admitted under a
     * permissive policy only as the declared peer of the single writer. A permissive
     * {@code plan_reviewer} may share the planner vendor, and only with
     * {@code same_vendor_unverified} — not as a peer pair. A judging role is measured whatever
     * its write flag says; see {@link #JUDGING_ROLES}.
     */
    public static String assuranceOf(Policy.RoleSpec spec, Profile profile,
                              Map<String, Profile> profiles, Writers writers) {
        return assuranceOf(spec, profile, profiles, writers, profile.independenceVendor());
    }

    /**
     * Same rules as {@link #assuranceOf(Policy.RoleSpec, Profile, Map, Writers)}, measured
     * against {@code developer} rather than the saved profile vendor.
     *
     * A per-run model keeps the profile's vendor column, so the saved vendor would still
     * say "independent" after the model that actually runs was written by someone else.
     * Callers that adapt a model pass the effective developer. A null developer is not
     * proof of independence; the caller refuses that override before asking.
     */
    public static String assuranceOf(Policy.RoleSpec spec, Profile profile,
                              Map<String, Profile> profiles, Writers writers, String developer) {
        return assuranceOf(spec, profile, profiles, writers, developer, null);
    }

    public static String assuranceOf(Policy.RoleSpec spec, Profile profile,
                              Map<String, Profile> profiles, Writers writers, String developer,
                              dev.oseer.config.UserConfig user) {
        if (judges(spec.role()) && !profile.readOnly()) return "refused:" + JUDGE_NOT_READ_ONLY;
        if (!profile.readOnly()) return NONE;
        if (developer == null || developer.isBlank()) return "refused:model_developer_unproven";
        String vendor = Profile.canonicalVendor(developer);
        boolean reviewerGeneric = ModelDeveloper.isUnprovenDeveloper(vendor);
        // Check known writer overlap first: even when full provenance is unknown, a known
        // writer must never be admitted as an unchallenged reader of its own work.
        if (!reviewerGeneric && writers.contains(vendor)) {
            if (spec.requireIndependentVendor()) return "refused:same_vendor_as_writer";
            if ("plan_reviewer".equals(spec.role())) return SAME_VENDOR_UNVERIFIED;
            if (!writers.known() || writers.hasGenericVendor()) {
                return "refused:shares_vendor_with_writer";
            }
            return peerAssurance(spec, profile, profiles, writers, vendor, user);
        }
        // A generic reviewer (local, ollama, openrouter, custom, unknown) never proves
        // independence from any writer. With no writers yet, admit as UNPROVEN.
        if (reviewerGeneric) {
            if (!writers.vendors().isEmpty() || !writers.known()) {
                if (spec.requireIndependentVendor()) return "refused:model_developer_unproven";
                return UNPROVEN;
            }
            return UNPROVEN;
        }
        if (!writers.known() || writers.hasGenericVendor()) {
            if ("plan_reviewer".equals(spec.role()) && spec.requireIndependentVendor()) {
                return "refused:writer_provenance_unknown";
            }
            return UNPROVEN;
        }
        return INDEPENDENT;
    }

    private static String peerAssurance(Policy.RoleSpec spec, Profile profile,
                                        Map<String, Profile> profiles, Writers writers,
                                        String vendor, dev.oseer.config.UserConfig user) {
        Policy.PeerPair pair = spec.peer();
        if (pair == null) return "refused:shares_vendor_with_writer";
        String invalid = pair.problem(profiles, spec.role());
        if (invalid != null) return "refused:peer_pair_invalid:" + invalid;
        if (!pair.reviewer().equals(profile.name())) return "refused:shares_vendor_with_writer";
        if (vendor == null || !writers.vendors().equals(Set.of(vendor))) {
            return "refused:shares_vendor_with_writer";
        }
        // The pair names one writer. A tree that a second profile of the same vendor also
        // wrote into is not the pair the operator declared, whatever the vendor column says.
        if (!writers.profiles().isEmpty() && !writers.profiles().equals(Set.of(pair.implementer()))) {
            return "refused:shares_vendor_with_writer";
        }
        if (!writers.peerAllowed()) return "refused:peer_not_allowed_by_task";
        // Resolve native aliases where possible and compare the effective reviewer model
        // against the models the writer actually ran, not only exact raw strings.
        String reviewerModel = ModelDeveloper.normalizedModel(
                ModelDeveloper.resolveAlias(profile, profile.model(), user));
        if (reviewerModel == null || !writers.modelsKnown()) {
            return "refused:peer_same_model_as_writer";
        }
        if (!writers.models().isEmpty()) {
            for (String written : writers.models()) {
                if (ModelDeveloper.samePeerModel(profile.model(), written, profile, user)) {
                    return "refused:peer_same_model_as_writer";
                }
            }
        } else {
            Profile savedWriter = profiles.get(pair.implementer());
            String savedWriterModel = savedWriter == null ? null : savedWriter.model();
            if (savedWriterModel == null
                    || ModelDeveloper.samePeerModel(profile.model(), savedWriterModel, profile, user)) {
                return "refused:peer_same_model_as_writer";
            }
        }
        return SAME_VENDOR_PEER;
    }
}
