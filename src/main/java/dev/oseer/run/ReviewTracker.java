package dev.oseer.run;

import dev.oseer.config.Policy;
import dev.oseer.config.TaskSpec;
import dev.oseer.config.UserConfig;
import dev.oseer.config.Workflow;
import dev.oseer.core.Maps;
import dev.oseer.json.Json;
import dev.oseer.ledger.Findings;
import dev.oseer.role.RoleResolver;
import dev.oseer.role.RoleRunner;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static dev.oseer.run.WorkflowAdmission.judgesCandidate;

/**
 * Tracks finding history, cumulative review coverage, repair receipts, severity-laundering
 * protection, and repair progress stall detection across rounds of a workflow execution.
 */
final class ReviewTracker {

    private final Path root;
    private final UserConfig user;
    private final TaskSpec.ResolvedTask task;
    private final CandidateBaseline baseline;
    private final CandidateWriters candidateWriters;
    private final StageProgress progress;
    private final List<Map<String, Object>> steps;
    private final Map<String, Object> summary;
    private final TaskLoop.Continuation carried;

    private final List<Map<String, Object>> findingHistory = new ArrayList<>();
    private final Map<String, Map<String, Object>> coverage = new LinkedHashMap<>();
    private Map<String, Object> lastRepair;

    ReviewTracker(Path root, UserConfig user, TaskSpec.ResolvedTask task,
                  CandidateBaseline baseline, CandidateWriters candidateWriters,
                  StageProgress progress, List<Map<String, Object>> steps,
                  Map<String, Object> summary, TaskLoop.Continuation carried) throws Exception {
        this.root = root;
        this.user = user;
        this.task = task;
        this.baseline = baseline;
        this.candidateWriters = candidateWriters;
        this.progress = progress;
        this.steps = steps;
        this.summary = summary;
        this.carried = carried;
        restoreFindingHistory();
    }

    List<Map<String, Object>> findingHistory() {
        return List.copyOf(findingHistory);
    }

    Map<String, Object> lastRepair() {
        return lastRepair;
    }

    Set<String> repairSeverities() {
        return user.policy() == null ? Policy.DEFAULT_REPAIR_SEVERITIES : user.policy().repairSeverities();
    }

    void removeCoverage(String stageName) {
        coverage.remove(stageName);
    }

    void publishCoverage() {
        summary.put("review_coverage", List.copyOf(coverage.values()));
    }

    Map<String, Object> lastFindingRound(String stage) {
        for (int index = findingHistory.size() - 1; index >= 0; index--) {
            if (stage.equals(findingHistory.get(index).get("stage"))) {
                return findingHistory.get(index);
            }
        }
        return null;
    }

    Map<String, Object> lastInheritedFindingRound(String stage) {
        for (int index = findingHistory.size() - 1; index >= 0; index--) {
            if (!stage.equals(findingHistory.get(index).get("stage"))) {
                return findingHistory.get(index);
            }
        }
        return null;
    }

    boolean movedSince(Map<String, Object> last) {
        Object judged = last == null ? null : last.get("candidate_fingerprint");
        String now = baseline.fingerprint();
        return judged instanceof String fingerprint && now != null && !fingerprint.equals(now);
    }

    void recordRepairReceipt(RoleRunner.Outcome fix, int attempt, String before) throws Exception {
        Map<String, Object> artifact = RepairBrief.readArtifact(root, fix);
        Map<String, Object> receipt = new LinkedHashMap<>();
        receipt.put("attempt", (long) attempt);
        receipt.put("profile", fix.profile());
        receipt.put("summary", artifact == null ? "(the implementer filed no artifact)"
                : String.valueOf(artifact.get("summary")));
        if (artifact != null && artifact.get("files_changed") != null) {
            receipt.put("files_changed", artifact.get("files_changed"));
        }
        String after = baseline.fingerprint();
        receipt.put("moved_candidate", before != null && after != null && !before.equals(after));
        receipt.put("candidate_fingerprint", after);
        lastRepair = receipt;
        summary.put("last_repair_receipt", receipt);
    }

    void carryCoverage(Workflow.Stage stage, Map<String, Object> standing) {
        if (!judgesCandidate(stage, task)) return;
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("stage", stage.name());
        row.put("role", stage.role());
        row.put("source", "reused");
        row.put("reused_from", carried.fromRunId());
        row.put("ok", true);
        row.put("blocking_findings", Maps.longOf(standing.get("blocking_findings"), 0L));
        row.put("profile", standing.get("profile"));
        row.put("vendor", standing.get("vendor"));
        row.put("assurance", assuranceOf(standing.get("independence"),
                String.valueOf(standing.get("vendor"))));
        row.put("candidate_fingerprint", standing.get("candidate_fingerprint"));
        coverage.put(stage.name(), row);
        publishCoverage();
    }

    long recordFindings(Workflow.Stage stage, RoleRunner.Outcome outcome, int attempt,
                        Set<String> staleAfterFix, Runnable onBlocking) throws Exception {
        long blocking = RepairBrief.blockingFindings(root, outcome, task.manualVerification(),
                task.acceptanceEvidence().recordsRealAcceptance());
        recordFindingRound(stage, outcome, attempt);
        String findingsSummaryKey = findingsKey(stage);
        long earlier = task.reviewOnly() && summary.get(findingsSummaryKey) instanceof Number count
                ? count.longValue() : 0L;
        summary.put(findingsSummaryKey, earlier + blocking);

        Map<String, Object> row = new LinkedHashMap<>();
        row.put("stage", stage.name());
        row.put("role", stage.role());
        row.put("source", "executed");
        row.put("ok", outcome.ok());
        row.put("blocking_findings", blocking);
        row.put("profile", outcome.profile());
        row.put("vendor", outcome.vendor());
        row.put("assurance", assuranceOf(outcome.details() == null ? null
                : outcome.details().get("independence"), outcome.vendor()));
        row.put("candidate_fingerprint", baseline.fingerprint());
        coverage.put(stage.name(), row);
        staleAfterFix.remove(stage.name());
        summary.put("stages_judging_an_earlier_candidate", List.copyOf(staleAfterFix));
        publishCoverage();

        for (int index = steps.size() - 1; index >= 0; index--) {
            Map<String, Object> step = steps.get(index);
            if (!stage.name().equals(step.get("stage"))) continue;
            step.put("blocking_findings", blocking);
            break;
        }
        if (blocking > 0) {
            progress.line("      " + blocking + " blocking finding(s) from " + stage.role()
                    + " — see oseer report for what it saw");
            onBlocking.run();
        }
        requireNoSeverityLaundering(stage);
        return blocking;
    }

    long repairableFindings(Workflow.Stage stage) {
        return productDefects(stage, repairSeverities());
    }

    long blockingRepairable(Workflow.Stage stage) {
        return productDefects(stage, Set.of("P1"));
    }

    void noteNonactionableStop(Workflow.Stage stage) {
        if (repairableFindings(stage) > 0) return;
        Map<String, Object> now = lastFindingRound(stage.name());
        if (now == null || !(now.get("findings") instanceof List<?> rows)) return;
        List<String> leftover = new ArrayList<>();
        for (Object row : rows) {
            if (row instanceof Map<?, ?> finding
                    && "P1".equals(String.valueOf(finding.get("severity")))
                    && !"product_defect".equals(String.valueOf(finding.get("category")))) {
                leftover.add(String.valueOf(finding.get("id")));
            }
        }
        if (leftover.isEmpty()) return;
        summary.put("nonactionable_blocking_ids", leftover);
        summary.put("resolution", "The remaining P1(s) are categorised as something an "
                + "implementer cannot close by editing the candidate. A person has to change "
                + "the task, grant access, or settle the disagreement; another fix round "
                + "would not.");
    }

    void requireFindingsProgress(Workflow.Stage stage, int attempt) {
        Map<String, Object> now = lastFindingRound(stage.name());
        if (now == null) return;
        if (!(now.get("blocking_ids") instanceof List<?> blockers) || blockers.isEmpty()) return;
        if (!Boolean.FALSE.equals(now.get("candidate_moved"))) return;
        boolean closedNothing = now.get("closed") instanceof List<?> closed && closed.isEmpty();
        boolean foundNothingNew = now.get("new_findings") instanceof List<?> fresh && fresh.isEmpty();
        if (!closedNothing || !foundNothingNew) return;

        Map<String, Object> stalled = new LinkedHashMap<>();
        stalled.put("at_stage", stage.name());
        stalled.put("fix_attempt", (long) attempt);
        stalled.put("candidate_fingerprint", now.get("candidate_fingerprint"));
        stalled.put("open_blocking_ids", blockers.stream().map(String::valueOf).toList());
        summary.put("repair_made_no_progress", stalled);
        summary.put("resolution", "The repair for '" + stage.name() + "' left the candidate "
                + "byte-for-byte unchanged and the same blocking finding came back, so "
                + "another round would re-read the same bytes for the same verdict. Read "
                + "what the finding actually asks for: one an implementer cannot act on — a "
                + "weak acceptance command, a missing access grant, a disagreement about the "
                + "contract — is resolved by a person changing the task, not by another fix.");
        progress.line("      the repair changed nothing and the same finding came back; "
                + "stopping rather than buying the same verdict again");
        throw new StopException("repair_made_no_progress");
    }

    private void restoreFindingHistory() throws Exception {
        if (!carried.continuesRun()) return;
        Path file = root.resolve(".oseer/runs").resolve(carried.fromRunId()).resolve("task-run.json");
        if (!Files.isRegularFile(file)) return;
        Map<String, Object> prior = Json.parseObject(Files.readString(file));
        if (!task.id().equals(prior.get("task_id"))) return;
        if (!Objects.equals(summary.get("contract_sha256"), prior.get("contract_sha256"))
                && !(summary.get("acceptance_sha256") instanceof String hash
                && hash.equals(prior.get("acceptance_sha256")))) return;
        if (prior.get("finding_history") instanceof List<?> rows) {
            for (Object item : rows) {
                if (!(item instanceof Map<?, ?> entry) || !(entry.get("stage") instanceof String stage)) continue;
                Map<String, Object> rebuilt = findingRound(stage,
                        Maps.longOf(entry.get("attempt"), 0L),
                        entry.get("candidate_fingerprint") instanceof String fp ? fp : null,
                        Findings.recorded(entry.get("findings")),
                        Boolean.TRUE.equals(entry.get("finding_ids_scoped_to_stage")));
                rebuilt.put("source_run", entry.get("source_run") instanceof String source
                        ? source : carried.fromRunId());
                findingHistory.add(rebuilt);
            }
        }
        if (!findingHistory.isEmpty()) summary.put("finding_history", List.copyOf(findingHistory));
    }

    private void recordFindingRound(Workflow.Stage stage, RoleRunner.Outcome outcome, int attempt)
            throws Exception {
        List<Findings.Finding> found = RepairBrief.acknowledgedFindings(
                root, outcome, task.manualVerification(),
                task.acceptanceEvidence().recordsRealAcceptance());
        Map<String, Object> row = findingRound(stage.name(), attempt, baseline.fingerprint(), found, false);
        findingHistory.add(row);
        summary.put("finding_history", List.copyOf(findingHistory));
        List<Map<String, Object>> unverified = RepairBrief.unverifiedFindings(findingHistory);
        if (unverified.isEmpty()) summary.remove("unverified_findings");
        else summary.put("unverified_findings", unverified);
        if (!Maps.stringListOf(row.get("protocol_violations")).isEmpty()) {
            summary.put("finding_protocol_failure", row.get("protocol_violations"));
            throw new StopException("finding_protocol_failure");
        }
    }

    private Map<String, Object> findingRound(String stage, long atAttempt, String fingerprint,
                                             List<Findings.Finding> findings, boolean idsScoped) {
        if (!task.reviewOnly()) {
            return Findings.roundOf(stage, atAttempt, fingerprint, findings, List.copyOf(findingHistory));
        }
        List<Map<String, Object>> stageHistory = findingHistory.stream()
                .filter(round -> stage.equals(round.get("stage"))).toList();
        List<Findings.Finding> scoped = idsScoped ? findings : findings.stream()
                .map(finding -> scopeReviewFinding(stage, finding)).toList();
        Map<String, Object> round = Findings.roundOf(stage, atAttempt, fingerprint, scoped, stageHistory);
        round.put("finding_ids_scoped_to_stage", true);
        return round;
    }

    private static Findings.Finding scopeReviewFinding(String stage, Findings.Finding finding) {
        Map<String, Object> raw = new LinkedHashMap<>(finding.raw());
        raw.put("reviewer_finding_id", finding.id());
        if (raw.get("supersedes") instanceof List<?> links) {
            raw.put("supersedes", links.stream().filter(String.class::isInstance).map(String.class::cast)
                    .filter(id -> !id.isBlank()).map(id -> reviewFindingId(stage, id.trim())).toList());
        }
        return new Findings.Finding(reviewFindingId(stage, finding.id()), finding.idSource(),
                finding.category(), finding.categorySource(), finding.severity(), finding.path(),
                finding.message(), raw);
    }

    private static String reviewFindingId(String stage, String id) {
        byte[] key = Json.write(List.of(stage, id)).getBytes(StandardCharsets.UTF_8);
        return "review-" + UUID.nameUUIDFromBytes(key);
    }

    private void requireNoSeverityLaundering(Workflow.Stage stage) {
        Map<String, Object> now = lastFindingRound(stage.name());
        if (now == null || !Boolean.FALSE.equals(now.get("candidate_moved"))) return;
        List<String> weakened = Maps.stringListOf(now.get("severity_downgraded"));
        List<String> dropped = Maps.stringListOf(now.get("blocking_retracted"));
        if (weakened.isEmpty() && dropped.isEmpty()) return;
        Map<String, Object> laundered = new LinkedHashMap<>();
        laundered.put("at_stage", stage.name());
        laundered.put("downgraded_ids", weakened);
        laundered.put("retracted_ids", dropped);
        laundered.put("candidate_fingerprint", now.get("candidate_fingerprint"));
        summary.put("severity_downgraded_without_change", laundered);
        String how = dropped.isEmpty() ? "came back at a lower severity"
                : weakened.isEmpty() ? "vanished from the report"
                : "came back at a lower severity or vanished from the report";
        summary.put("resolution", "'" + stage.name() + "' stopped blocking only because a "
                + "finding it had called P1 " + how + ", on a candidate "
                + "that did not change. Nothing new was learned about the code between the "
                + "two readings. If the P1 was wrong, that is a disagreement for a person to "
                + "settle on the evidence, not a pass.");
        progress.line("      a P1 became non-blocking on an unchanged candidate; not "
                + "treating a dropped or relabelled finding as a fixed one");
        throw new StopException("severity_downgraded_without_change");
    }

    private long productDefects(Workflow.Stage stage, Set<String> severities) {
        Map<String, Object> now = lastFindingRound(stage.name());
        if (now == null || !(now.get("findings") instanceof List<?> rows)) return 0;
        long count = 0;
        for (Object row : rows) {
            if (!(row instanceof Map<?, ?> finding)) continue;
            if (Boolean.TRUE.equals(finding.get("unverified"))) continue;
            if (severities.contains(String.valueOf(finding.get("severity")))
                    && "product_defect".equals(String.valueOf(finding.get("category")))) {
                count++;
            }
        }
        return count;
    }

    private String assuranceOf(Object resolved, String vendor) {
        if (!candidateWriters.readersAvoid().known()) return RoleResolver.UNPROVEN;
        if (resolved instanceof String label && !label.isBlank() && !RoleResolver.NONE.equals(label)) {
            return label;
        }
        String canonical = vendor == null || vendor.isBlank() ? null : dev.oseer.config.Profile.canonicalVendor(vendor);
        if (dev.oseer.config.ModelDeveloper.isUnprovenDeveloper(canonical)) return RoleResolver.UNPROVEN;
        if (candidateWriters.contains(canonical)) return "coauthor";
        return RoleResolver.INDEPENDENT;
    }

    private static String findingsKey(Workflow.Stage stage) {
        return switch (stage.role()) {
            case "reviewer" -> "blocking_findings";
            case "visual_qa" -> "visual_blocking_findings";
            default -> stage.role() + "_blocking_findings";
        };
    }
}
