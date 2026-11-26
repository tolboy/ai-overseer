package dev.oseer.run;

import dev.oseer.config.ConfigLoader;
import dev.oseer.config.OverseerTree;
import dev.oseer.config.TaskSpec;
import dev.oseer.gate.GateRunner;
import dev.oseer.git.GitRepository;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Executes or reuses pre-agent baseline checks and pre-agent red-proof reproduction checks
 * before {@link WorkflowEngine} dispatches any vendor.
 */
final class PreAgentGates {

    private PreAgentGates() {}

    static Optional<String> run(
            ConfigLoader.Loaded loaded,
            TaskSpec.ResolvedTask task,
            String runId,
            boolean dryRun,
            TaskLoop.Continuation carried,
            ContinuationEvidence evidence,
            String contractHash,
            String diffBaseCommit,
            String candidateFingerprint,
            Map<String, String> configSnapshot,
            GitRepository git,
            GateRunner gates,
            Progress progress,
            Workspace workspace,
            List<Map<String, Object>> steps,
            Map<String, Object> summary) throws Exception {
        Optional<String> baselineStop = runBaseline(loaded, task, runId, dryRun, carried, evidence,
                contractHash, diffBaseCommit, candidateFingerprint, configSnapshot, gates,
                progress, workspace, steps, summary);
        if (baselineStop.isPresent()) return baselineStop;

        return runReproduction(loaded, task, runId, dryRun, carried, evidence, diffBaseCommit,
                configSnapshot, git, gates, progress, workspace, steps, summary);
    }

    @SuppressWarnings("try") // The heartbeat runs until this scope closes.
    private static Optional<String> runBaseline(
            ConfigLoader.Loaded loaded,
            TaskSpec.ResolvedTask task,
            String runId,
            boolean dryRun,
            TaskLoop.Continuation carried,
            ContinuationEvidence evidence,
            String contractHash,
            String diffBaseCommit,
            String candidateFingerprint,
            Map<String, String> configSnapshot,
            GateRunner gates,
            Progress progress,
            Workspace workspace,
            List<Map<String, Object>> steps,
            Map<String, Object> summary) throws Exception {
        if (task.baselineCommands().isEmpty()) return Optional.empty();
        ContinuationEvidence.BaselineReceipt receipt = !dryRun && carried.continuesRun()
                ? evidence.baseline(carried.fromRunId(), task.id(), contractHash,
                        diffBaseCommit, candidateFingerprint, summary)
                : null;
        if (dryRun) {
            steps.add(Map.of("step", "baseline", "attempt", 0L, "dry_run", true));
            return Optional.empty();
        }
        if (receipt != null) {
            summary.put("baseline_ok", true);
            summary.put("baseline_code", "reused");
            summary.put("baseline_reused_from", receipt.runId());
            summary.put("baseline_receipt_run", receipt.runId());
            summary.put("baseline_report", receipt.report().toString());
            summary.put("baseline_report_sha256", receipt.sha256());
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("step", "baseline");
            entry.put("attempt", 0L);
            entry.put("ok", true);
            entry.put("code", "reused");
            entry.put("report", receipt.report().toString());
            entry.put("reused", true);
            entry.put("reused_from", receipt.runId());
            steps.add(entry);
            progress.line("base  reused the green project baseline from " + receipt.runId());
            workspace.note("baseline · green on " + receipt.runId() + " · reused");
            progress.blank();
            return Optional.empty();
        }

        progress.line("base  project tests before the first vendor: "
                + String.join(", ", task.baselineCommands()));
        workspace.note("baseline · project tests · running");
        long started = System.nanoTime();
        GateRunner.Outcome baseline;
        try (Heartbeat alive = Heartbeat.over("baseline gates", progress, workspace)) {
            baseline = gates.runBaseline(loaded, StageIds.stepRunId(runId, "baseline", 0),
                    configSnapshot, diffBaseCommit);
        }
        long millis = (System.nanoTime() - started) / 1_000_000L;
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("step", "baseline");
        entry.put("attempt", 0L);
        entry.put("ok", baseline.ok());
        entry.put("code", baseline.code());
        entry.put("report", baseline.report().toString());
        steps.add(entry);
        summary.put("baseline_ok", baseline.ok());
        summary.put("baseline_code", baseline.code());
        summary.put("baseline_report", baseline.report().toString());
        summary.put("baseline_report_sha256", GitRepository.contentSha256(baseline.report()));
        if (baseline.ok()) {
            summary.put("baseline_receipt_run", runId);
            progress.line("      ok    " + Progress.elapsed(millis));
            workspace.note("baseline · project tests · ok · " + Progress.elapsed(millis));
            progress.blank();
            return Optional.empty();
        }
        progress.line("      FAILED  " + Progress.elapsed(millis) + "   " + baseline.code());
        if ("gate_environment_error".equals(baseline.code())) {
            workspace.note("baseline · project tests · environment error · no vendor dispatched");
            GateStage.recordEnvironmentError(summary, baseline);
            return Optional.of("gate_environment_error");
        }
        workspace.note("baseline · project tests · failed " + baseline.code()
                + " · no vendor dispatched");
        summary.put("resolution", "Project checks failed before the first vendor "
                + "dispatch. Fix the pre-existing failure or deliberately change "
                + "the project baseline contract, then retry; no agent was asked "
                + "to repair an unknown earlier breakage.");
        return Optional.of("baseline_failed");
    }

    @SuppressWarnings("try") // The heartbeat runs until this scope closes.
    private static Optional<String> runReproduction(
            ConfigLoader.Loaded loaded,
            TaskSpec.ResolvedTask task,
            String runId,
            boolean dryRun,
            TaskLoop.Continuation carried,
            ContinuationEvidence evidence,
            String diffBaseCommit,
            Map<String, String> configSnapshot,
            GitRepository git,
            GateRunner gates,
            Progress progress,
            Workspace workspace,
            List<Map<String, Object>> steps,
            Map<String, Object> summary) throws Exception {
        if (task.reproduceCommands().isEmpty()) return Optional.empty();
        summary.put("reproduction_commands", task.reproduceCommands());
        if (dryRun) {
            steps.add(Map.of("step", "reproduction", "attempt", 0L, "dry_run", true));
            progress.line("red   must fail before any vendor is dispatched: "
                    + String.join(", ", task.reproduceCommands()));
            return Optional.empty();
        }
        if (!OverseerTree.sourcePaths(git.changedPaths(diffBaseCommit)).isEmpty()) {
            ContinuationEvidence.ReproductionReceipt receipt = carried.continuesRun()
                    ? evidence.reproduction(carried.fromRunId(), task.id(),
                            String.valueOf(summary.get("acceptance_sha256")), diffBaseCommit)
                    : null;
            if (receipt == null) {
                summary.put("reproduction_status", "not_run_candidate_present");
                steps.add(Map.of("step", "reproduction", "attempt", 0L,
                        "status", "not_run_candidate_present"));
                progress.line("red   not_run_candidate_present: no verified base proof; "
                        + "reproduction cannot run on a candidate");
            } else {
                summary.put("reproduction_ok", true);
                summary.put("reproduction_status", "reused");
                summary.put("reproduction_reused_from", receipt.runId());
                summary.put("reproduction_receipt_run", receipt.runId());
                summary.put("reproduction_report", receipt.report().toString());
                summary.put("reproduction_report_sha256", receipt.sha256());
                summary.put("reproduction_results", receipt.commands());
                steps.add(Map.of("step", "reproduction", "attempt", 0L, "ok", true,
                        "reused", true, "reused_from", receipt.runId(),
                        "report", receipt.report().toString()));
                progress.line("red   reused verified base proof from " + receipt.runId());
            }
            return Optional.empty();
        }

        progress.line("red   checking acceptance fails before the first vendor: "
                + String.join(", ", task.reproduceCommands()));
        GateRunner.Outcome reproduction;
        try (Heartbeat alive = Heartbeat.over("reproduction gates", progress, workspace)) {
            reproduction = gates.runReproduction(loaded, StageIds.stepRunId(runId, "reproduction", 0),
                    configSnapshot, diffBaseCommit);
        }
        steps.add(Map.of("step", "reproduction", "attempt", 0L, "ok", reproduction.ok(),
                "code", reproduction.code(), "report", reproduction.report().toString()));
        summary.put("reproduction_ok", reproduction.ok());
        summary.put("reproduction_code", reproduction.code());
        summary.put("reproduction_report", reproduction.report().toString());
        summary.put("reproduction_report_sha256", GitRepository.contentSha256(reproduction.report()));
        summary.put("reproduction_results", reproduction.data().getOrDefault("commands", List.of()));
        if (!reproduction.ok()) {
            String reason = "reproduction_passed_before_change".equals(reproduction.code())
                    ? "reproduction_passed_before_change" : "reproduction_inconclusive";
            summary.put("resolution", "reproduction_passed_before_change".equals(reason)
                    ? "Acceptance already passed on the unchanged tree: "
                            + reproduction.data().get("passed_commands")
                    : "Reproduction did not prove the defect: " + reproduction.code());
            progress.line("red   " + reason + "; no vendor dispatched");
            return Optional.of(reason);
        }
        summary.put("reproduction_receipt_run", runId);
        summary.put("reproduction_status", "proved_on_base");
        progress.line("red   every reproduction command failed on the unchanged tree");
        return Optional.empty();
    }
}
