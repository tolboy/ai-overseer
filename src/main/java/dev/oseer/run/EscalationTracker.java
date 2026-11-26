package dev.oseer.run;

import dev.oseer.config.Policy;
import dev.oseer.config.UserConfig;
import dev.oseer.config.Workflow;
import dev.oseer.core.Maps;
import dev.oseer.core.OseerLog;
import dev.oseer.json.Json;
import dev.oseer.role.RoleResolver;
import dev.oseer.role.RoleRunner;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tracks the policy escalation ladder across blocking review rounds and continuations.
 * Rungs climb forward only; restoring a continued chain verifies the ladder still matches.
 */
final class EscalationTracker {

    private static final OseerLog LOG = OseerLog.of(EscalationTracker.class);

    private final Path root;
    private final UserConfig user;
    private final Workflow workflow;
    private final RoleRunner roles;
    private final StageProgress progress;
    private final Map<String, Object> summary;
    private final TaskLoop.Continuation carried;

    private long blockingReviewsSeen;
    private int rung;
    private String escalationProblem;

    EscalationTracker(Path root, UserConfig user, Workflow workflow, RoleRunner roles,
                      StageProgress progress, Map<String, Object> summary,
                      TaskLoop.Continuation carried, RunBudget budget) {
        this.root = root;
        this.user = user;
        this.workflow = workflow;
        this.roles = roles;
        this.progress = progress;
        this.summary = summary;
        this.carried = carried;
        this.blockingReviewsSeen = budget.inherited().blockingReviewsSeen();
        this.rung = (int) budget.inherited().escalationRung();
        restoreEscalation();
    }

    void requireAvailable() {
        if (escalationProblem != null) {
            summary.put("resolution", escalationProblem + ". Restore the ladder in "
                    + "policy.yaml or start a new run without --continue.");
            throw new StopException("escalation_unavailable");
        }
    }

    void recordBlockingReview() {
        blockingReviewsSeen++;
        if (summary.get("escalation") instanceof Map<?, ?> state) {
            Map<String, Object> updated = Maps.copyMap(state);
            updated.put("blocking_reviews_seen", blockingReviewsSeen);
            summary.put("escalation", updated);
        }
    }

    boolean ladderExhausted() {
        Policy.Escalation ladder = ladder();
        return ladder != null && rung > 0 && rung >= ladder.rungs().size();
    }

    void maybeEscalate(Workflow.Stage stage, int attempt, CandidateWriters candidateWriters,
                       Runnable noteNonactionable) {
        Policy.Escalation ladder = ladder();
        if (ladder == null) return;
        if (rung >= ladder.rungs().size() && rung > 0) {
            throw qualityExhausted(stage, noteNonactionable);
        }
        if (blockingReviewsSeen < ladder.afterBlockingReviews()) return;
        rung++;
        Policy.Escalation.Rung next = ladder.rungs().get(rung - 1);
        pinRung(ladder, next, stage.name(), attempt, "blocking_reviews_reached_threshold");
        boolean writerReady = roles.canFill(user, stage.name() + "/fix", stage.fixWith(),
                RoleResolver.Writers.NONE, RoleRunner.UNSTAGED);
        boolean readerReady = roles.canFill(user, stage.name(), stage.role(),
                candidateWriters.readersAvoid(), workflow.rotationPositionOf(stage));
        if (!writerReady || !readerReady) {
            Map<String, Object> gap = new LinkedHashMap<>();
            gap.put("rung", (long) rung);
            gap.put("implementer", next.implementer());
            gap.put("reviewer", next.reviewer());
            gap.put("implementer_fillable", writerReady);
            gap.put("reviewer_fillable", readerReady);
            gap.put("exhausted_profiles", List.copyOf(roles.exhaustedProfiles()));
            summary.put("unavailable_role", gap);
            summary.put("resolution", "The escalation ladder's rung " + rung + " names "
                    + next.label() + ", and " + (writerReady ? "its reviewer" : "its implementer")
                    + " cannot be dispatched now (missing, unverified, not on the path, or "
                    + "spent). Verify or replace that profile, then continue this run: the "
                    + "verdicts already reached on this tree are kept.");
            progress.line("      escalation rung " + rung + " (" + next.label()
                    + ") cannot be filled; stopping before the repair");
            throw new StopException("escalation_unavailable");
        }
        progress.line("      -> escalation rung " + rung + " of " + ladder.rungs().size()
                + " after " + blockingReviewsSeen + " blocking reading(s): "
                + next.implementer() + " repairs, " + next.reviewer() + " re-reads "
                + stage.name() + " as a co-author");
        progress.note("escalation " + rung + "/" + ladder.rungs().size() + " · "
                + next.implementer() + " writes, " + next.reviewer() + " reads " + stage.name());
    }

    StopException qualityExhausted(Workflow.Stage stage, Runnable noteNonactionable) {
        Policy.Escalation ladder = ladder();
        int totalRungs = ladder == null ? rung : ladder.rungs().size();
        summary.put("resolution", "Every rung of the escalation ladder (" + totalRungs
                + ") has written and been read, and '" + stage.name() + "' still objects. "
                + "No further writer is declared, so the open findings go to a person: read "
                + "them, change the task or the finding's premise, and start a new run.");
        noteNonactionable.run();
        progress.line("      the last rung of the ladder still objects; nothing further is "
                + "allowed to write");
        return new StopException("quality_exhausted");
    }

    private Policy.Escalation ladder() {
        return user.policy() == null ? null : user.policy().escalation();
    }

    private void restoreEscalation() {
        if (rung <= 0 || !carried.continuesRun()) return;
        Policy.Escalation ladder = ladder();
        if (ladder == null || rung > ladder.rungs().size()) {
            escalationProblem = "the chain stands on escalation rung " + rung
                    + " but the policy now declares "
                    + (ladder == null ? "no ladder" : ladder.rungs().size() + " rung(s)");
            return;
        }
        String atStage = null;
        try {
            Path file = root.resolve(".oseer/runs").resolve(carried.fromRunId())
                    .resolve("task-run.json");
            Map<String, Object> prior = Json.parseObject(Files.readString(file));
            if (prior.get("escalation") instanceof Map<?, ?> state
                    && state.get("at_stage") instanceof String stage) {
                atStage = stage;
            }
        } catch (Exception unreadable) {
            LOG.debug("Could not read prior escalation stage from " + carried.fromRunId(), unreadable);
            atStage = null;
        }
        Policy.Escalation.Rung current = ladder.rungs().get(rung - 1);
        pinRung(ladder, current, atStage, 0, "inherited_from_chain");
    }

    private void pinRung(Policy.Escalation ladder, Policy.Escalation.Rung current,
                         String atStage, int attempt, String reason) {
        roles.assignRole("implementer", current.implementer());
        if (atStage != null) roles.assignStage(atStage, current.reviewer());
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("rungs_declared", (long) ladder.rungs().size());
        state.put("after_blocking_reviews", ladder.afterBlockingReviews());
        state.put("blocking_reviews_seen", blockingReviewsSeen);
        state.put("rung", (long) rung);
        state.put("quality_attempts", (long) rung);
        state.put("implementer", current.implementer());
        state.put("reviewer", current.reviewer());
        state.put("at_stage", atStage);
        state.put("fix_round", (long) attempt);
        state.put("reason", reason);
        summary.put("escalation", state);
    }
}
