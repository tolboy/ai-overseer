package dev.oseer.role;

import dev.oseer.config.Policy;
import dev.oseer.config.Profile;
import dev.oseer.config.TaskSpec;
import dev.oseer.config.UserConfig;
import dev.oseer.core.Platform;
import dev.oseer.dashboard.RoleView;
import dev.oseer.execution.CredentialResolver;
import dev.oseer.execution.orca.OrcaLaunch;
import dev.oseer.git.GitRepository;
import dev.oseer.json.Json;
import dev.oseer.ledger.EvidenceLedger;
import dev.oseer.ledger.MeasurementContext;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * Constructs role reports, dispatch previews, artifact files, and terminal outcomes for
 * {@link RoleRunner}. Isolates evidence formatting and serialization from dispatch control flow.
 */
final class RoleReportBuilder {

    private RoleReportBuilder() {}

    static Map<String, Object> baseReport(
            String runId, String workflowRunId, String stageName, String role,
            TaskSpec.ResolvedTask task, UserConfig user, Policy.RoleSpec spec,
            RoleResolver.Resolution resolution, Profile profile, String pinned,
            RoleResolver.Writers writers, long rotation, String roleInvocationId,
            RolePrompt.Rendered prompt, Path root, Path promptFile, String mergeBase,
            List<Path> attachments, int attempt, List<Map<String, Object>> rateLimitPauses)
            throws IOException {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("run_id", runId);
        report.put("role", role);
        report.put("task_id", task.id());
        report.put("profile", profile.name());
        report.put("vendor", profile.vendor());
        report.put("model", profile.model());
        report.put("model_requested", profile.model());
        report.put("effort_requested", profile.effort());
        report.put("workflow_run_id", workflowRunId == null ? runId : workflowRunId);
        report.put("stage", stageName == null ? role : stageName);
        report.put("read_only", profile.readOnly());
        report.put("runner", profile.runner());
        if (profile.harness() != null) {
            report.put("harness", profile.harness());
            report.put("coding_tools_verified", profile.verified());
        }
        Profile requested = resolution.selected();
        if (!requested.name().equals(profile.name())) {
            report.put("profile_overlay", Map.of(
                    "from", requested.name(), "to", profile.name(), "reason", "host"));
        } else if (!requested.runner().equals(profile.runner())) {
            report.put("runner_overlay", profile.runner());
        }
        if (profile.effort() != null && !profile.effort().equals(requested.effort())) {
            report.put("effort_overlay", profile.effort());
        }
        report.put("rotation_counter", rotation);
        report.put("strategy", spec.strategy());
        report.put("independence_required", spec.requireIndependentVendor());
        report.put("role_contract", RoleContract.of(stageName == null ? role : stageName,
                role, spec, profile, user));
        report.put("measurement_context", MeasurementContext.snapshot(profile, task, user));
        report.put("role_invocation_id", roleInvocationId);
        TreeSet<String> sortedWriters = new TreeSet<>(writers.vendors());
        report.put("avoided_vendors", List.copyOf(sortedWriters));
        report.put("avoided_vendor", sortedWriters.isEmpty() ? null : sortedWriters.first());
        report.put("writer_set_known", writers.known());
        report.put("independence", resolution.assurance());
        if (pinned != null) report.put("assignment", "pinned:" + pinned);
        if (prompt.backfilledVisualScenarios()) {
            report.put("prompt_backfilled", List.of(RolePrompt.VISUAL_SCENARIOS));
        }
        report.put("rejected_profiles", resolution.rejected());
        report.put("prompt_path", Platform.relativePortablePath(root, promptFile));
        report.put("prompt_sha256", GitRepository.sha256(promptFile));
        report.put("diff_base_commit", mergeBase);
        if (!prompt.apiContextEvidence().isEmpty()) {
            report.put("api_context", prompt.apiContextEvidence());
        }
        report.put("wall_clock_minutes", profile.wallClockMinutes());
        populateDispatchPreview(report, profile);
        report.put("attachment_count", (long) (attachments == null ? 0 : attachments.size()));
        if (profile.vision() != null) {
            report.put("vision_capability", Map.of(
                    "verified", profile.hasVerifiedVision(),
                    "delivery", profile.vision().delivery()));
        }
        boolean opensFilesItself = profile.vision() != null
                && "workspace_file".equals(profile.vision().delivery());
        if (attachments != null && !attachments.isEmpty()
                && profile.attachmentFlag() == null && !opensFilesItself) {
            report.put("attachments_not_passed_to_vendor",
                    "profile '" + profile.name() + "' declares no attachments.flag and no "
                            + "workspace_file vision, so the images reach it only as paths "
                            + "inside the prompt");
        }
        report.put("vendor_attempt", (long) attempt);
        if (!rateLimitPauses.isEmpty()) {
            report.put("rate_limit_retry", List.copyOf(rateLimitPauses));
        }
        return report;
    }

    private static void populateDispatchPreview(Map<String, Object> report, Profile profile) {
        if ("local".equals(profile.runner()) || "api".equals(profile.runner())) {
            report.put("dispatch_preview", dispatchPreview(profile));
        } else if (profile.harness() != null) {
            report.put("connection", profile.connectionRef());
            report.put("command_preview", profile.harnessExecutable() == null
                    ? List.of("opencode", "run", "--format", "json")
                    : List.of(profile.harnessExecutable().toString(), "run", "--pure", "--format", "json"));
        } else if ("orca".equals(profile.runner())) {
            List<String> preview = new ArrayList<>(List.of("orca", "orchestration", "worker-start",
                    "--task", "<orca-task-id>", "--worktree", "<current-worktree>"));
            preview.addAll(OrcaLaunch.arguments(profile));
            report.put("command_preview", preview);
            report.put("launch_contract", OrcaLaunch.contract(profile));
        } else {
            report.put("command_preview", commandPreview(profile));
        }
    }

    static RoleRunner.Outcome dryRunOutcome(EvidenceLedger ledger, String role, String evidenceName,
                                            Profile profile, RoleResolver.Resolution resolution,
                                            Map<String, Object> report) throws IOException {
        report.put("dry_run", true);
        report.put("ok", true);
        report.put("view_state", "dry_run");
        RoleView.update(ledger.runDirectory(), evidenceName, report);
        Path path = ledger.writeReport("role-" + role + "-dryrun", report);
        ledger.append("role_dry_run", Map.of("role", role, "profile", profile.name(),
                "vendor", profile.vendor()));
        return new RoleRunner.Outcome(true, "dry_run", role, profile.name(), profile.vendor(),
                resolution.rejected(), path, report);
    }

    static RoleRunner.Outcome mcpConfigMissing(EvidenceLedger ledger, String role, Profile chosen,
                                               RoleResolver.Resolution resolution,
                                               String roleInvocationId) throws IOException {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("message", "profile '" + chosen.name() + "' names mcp.config "
                + chosen.mcpConfig() + ", which does not exist under the config home");
        details.put("resolution", "write the vendor's MCP configuration there, or remove "
                + "mcp.config and the {{mcp_config}} argument from the profile");
        appendSimpleRefusal(ledger, "role_mcp_config_missing", role, chosen, roleInvocationId);
        return new RoleRunner.Outcome(false, "role_mcp_config_missing", role, chosen.name(),
                chosen.vendor(), resolution.rejected(), null, details);
    }

    static RoleRunner.Outcome authorityDenied(EvidenceLedger ledger, String role, Profile profile,
                                              RoleResolver.Resolution resolution,
                                              String roleInvocationId) throws IOException {
        Map<String, Object> details = Map.of(
                "message", "profile '" + profile.name() + "' writes to the workspace, but the task "
                        + "grants authority.workspace_write: false",
                "resolution", "either raise the task's authority deliberately, or use a read-only role");
        appendSimpleRefusal(ledger, "authority_denied", role, profile, roleInvocationId);
        return new RoleRunner.Outcome(false, "authority_denied", role, profile.name(),
                profile.vendor(), resolution.rejected(), null, details);
    }

    static RoleRunner.Outcome apiContextUnavailable(EvidenceLedger ledger, String role,
                                                    Profile profile,
                                                    RoleResolver.Resolution resolution,
                                                    RolePrompt.ApiContextUnavailable failure)
            throws IOException {
        Map<String, Object> refusal = new LinkedHashMap<>();
        refusal.put("ok", false);
        refusal.put("code", "role_api_context_unavailable");
        refusal.put("role", role);
        refusal.put("profile", profile.name());
        refusal.put("vendor", profile.vendor());
        refusal.put("vendor_turn_started", false);
        refusal.put("message", failure.getMessage());
        refusal.put("api_context_limits", profile.apiContext().toMap());
        Path path = ledger.writeReport("role-" + role + "-context-refused", refusal);
        ledger.append("role_api_context_unavailable", refusal);
        return new RoleRunner.Outcome(false, "role_api_context_unavailable", role, profile.name(),
                profile.vendor(), resolution.rejected(), path, refusal);
    }

    static void writeArtifact(EvidenceLedger ledger, Path root, String role,
                              Map<String, Object> artifact, Map<String, Object> report)
            throws IOException {
        Path artifactDirectory = ledger.runDirectory().resolve("artifacts");
        Files.createDirectories(artifactDirectory);
        Path artifactFile = artifactDirectory.resolve(role + ".json");
        Files.writeString(artifactFile, Json.writePretty(artifact) + System.lineSeparator(),
                StandardCharsets.UTF_8);
        report.put("artifact_path", Platform.relativePortablePath(root, artifactFile));
        report.put("artifact_sha256", GitRepository.sha256(artifactFile));
    }

    /**
     * The writer's own account of an attempt it reported as blocked, small enough to keep in
     * its report. Nothing else keeps it: the artifact file is written only for a passing role,
     * and the engine reads this to tell a sandbox without a desktop from a stuck change.
     */
    static Map<String, Object> blockedAccount(Map<String, Object> artifact) {
        Map<String, Object> account = new LinkedHashMap<>();
        if (artifact == null) return account;
        // A cut field can hide a failure that was not a desktop problem. The classifier
        // refuses an account marked truncated rather than guess from what was kept.
        boolean truncated = false;
        for (String key : List.of("summary", "remaining_risks", "files_changed", "commands_run")) {
            Object value = artifact.get(key);
            if (value instanceof String text) {
                if (text.length() > 4000) {
                    account.put(key, text.substring(0, 4000));
                    truncated = true;
                } else {
                    account.put(key, text);
                }
            } else if (value instanceof List<?> list) {
                if (list.size() > 40) truncated = true;
                List<String> kept = new ArrayList<>();
                for (Object item : list) {
                    if (kept.size() == 40) break;
                    String text = String.valueOf(item);
                    if (text.length() > 400) {
                        kept.add(text.substring(0, 400));
                        truncated = true;
                    } else {
                        kept.add(text);
                    }
                }
                account.put(key, kept);
            }
        }
        if (truncated) account.put("truncated", true);
        return account;
    }

    static RoleRunner.Outcome persistRoleOutcome(EvidenceLedger ledger, String reportStem,
                                                 boolean ok, String code, String role,
                                                 Profile profile, RoleResolver.Resolution resolution,
                                                 Map<String, Object> report,
                                                 List<Map<String, Object>> attempts, double spent,
                                                 List<Map<String, Object>> roleFailovers)
            throws IOException {
        report.put("vendor_attempts", attempts);
        report.put("attempts_cost_usd", spent);
        String outcomeVendor = profile.vendor();
        if (!profile.readOnly() || "planner".equals(role)) {
            boolean anyUnproven = false;
            String lastVendor = null;
            for (Map<String, Object> row : attempts) {
                if (Boolean.TRUE.equals(row.get("developer_unproven"))) anyUnproven = true;
                if (row.get("vendor") instanceof String v && !v.isBlank()) lastVendor = v;
            }
            if (anyUnproven) report.put("developer_unproven", true);
            if (lastVendor != null) outcomeVendor = lastVendor;
        }
        RoleAttemptEvidence.includeFailovers(report, roleFailovers);
        Path path = ledger.writeReport("role-" + reportStem, report);
        ledger.append("role_run", report);
        return new RoleRunner.Outcome(ok, code, role, profile.name(), outcomeVendor,
                resolution.rejected(), path, report);
    }

    static RoleRunner.Outcome unresolved(EvidenceLedger ledger, String role, UserConfig user,
                                         List<Map<String, Object>> attempts,
                                         RoleResolver.Unresolvable failure, double spent,
                                         String roleInvocationId,
                                         List<Map<String, Object>> roleFailovers,
                                         java.util.Set<String> exhausted) throws IOException {
        boolean sawVendorFailure = attempts.stream()
                .anyMatch(row -> RoleFailoverPolicy.missingArtifact(String.valueOf(row.get("code"))));
        boolean quota = !sawVendorFailure && (!attempts.isEmpty()
                || failure.rejected().containsValue("quota_exhausted_this_run"));
        String code = quota ? "role_quota_exhausted"
                : sawVendorFailure ? String.valueOf(attempts.get(attempts.size() - 1).get("code"))
                : "role_unresolved";

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("message", String.valueOf(failure.getMessage()));
        details.put("known_profiles", List.copyOf(user.profiles().keySet()));
        details.put("profile_problems", user.problems());
        details.put("rejected_profiles", failure.rejected());
        if (attempts.isEmpty()) {
            details.put("budget_charged", false);
        } else {
            details.put("vendor_attempts", attempts);
            details.put("attempts_cost_usd", spent);
            RoleAttemptEvidence.includeFailovers(details, roleFailovers);
            if (quota) {
                details.put("exhausted_profiles", List.copyOf(exhausted));
                details.put("resolution", "every profile able to fill this role reported a spent "
                        + "subscription; add a profile from another vendor, or wait for the quota "
                        + "window named in the vendor message and re-run");
            } else {
                details.put("resolution", String.valueOf(failure.getMessage()));
            }
        }
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("role", role);
        event.put("role_invocation_id", roleInvocationId);
        event.put("message", String.valueOf(failure.getMessage()));
        ledger.append(code, event);
        return new RoleRunner.Outcome(false, code, role, null, null, failure.rejected(), null, details);
    }

    private static void appendSimpleRefusal(EvidenceLedger ledger, String code, String role,
                                            Profile profile, String roleInvocationId)
            throws IOException {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("role", role);
        event.put("profile", profile.name());
        event.put("vendor", profile.vendor());
        event.put("ok", false);
        event.put("code", code);
        event.put("role_invocation_id", roleInvocationId);
        ledger.append(code, event);
    }

    private static List<String> commandPreview(Profile profile) {
        return Stream.concat(Stream.of(profile.command()),
                profile.args().stream().map(arg -> arg
                        .replace("{{effort}}", profile.effort() == null ? "" : profile.effort())
                        .replace("{{model}}", profile.model() == null ? "" : profile.model())))
                .toList();
    }

    private static Map<String, Object> dispatchPreview(Profile profile) {
        Map<String, Object> preview = new LinkedHashMap<>();
        preview.put("method", "POST");
        preview.put("endpoint", profile.endpoint());
        preview.put("model", profile.model());
        if ("api".equals(profile.runner())) {
            preview.put("connection", profile.connectionRef());
            preview.put("model_vendor", profile.modelVendor());
            preview.put("max_output_tokens", (long) profile.maxOutputTokens());
            preview.put("auth", new CredentialResolver().status(profile.apiConnection()));
            preview.put("execution", "text_completion_only");
        }
        return preview;
    }
}
