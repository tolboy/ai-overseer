package dev.oseer.run;

import dev.oseer.Main;
import dev.oseer.config.PilotPrepareSpec;
import dev.oseer.config.Profile;
import dev.oseer.config.UserConfig;
import dev.oseer.core.Platform;
import dev.oseer.git.GitRepository;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Renders the pilot bundle's JSON prepare-report, operator {@code RUNBOOK.md}, and
 * {@code observations.md} template for {@link PilotPrepareCommand}.
 */
final class PilotRunbookRenderer {

    private PilotRunbookRenderer() {}

    static Map<String, Object> buildReport(
            PilotPrepareCommand.Options options, PilotPrepareSpec spec,
            PilotPrepareCommand.Generated generated, Set<String> copiedResources,
            List<String> unresolved, Map<String, String> fileHashes,
            String previewRunId) throws IOException {
        Map<String, Object> declarations = new LinkedHashMap<>();
        declarations.put("spec_version", (long) PilotPrepareSpec.VERSION);
        declarations.put("task_id", spec.taskId());
        declarations.put("goal", spec.goal());
        declarations.put("risk", spec.risk());
        declarations.put("scope", spec.scope());
        declarations.put("baseline_commands", spec.baselineCommands());
        declarations.put("acceptance_commands", spec.acceptanceCommands());
        declarations.put("reproduction_command", spec.reproductionCommand());
        declarations.put("max_role_runs", spec.maxRoleRuns());
        declarations.put("max_cost_usd", spec.maxCostUsd());
        declarations.put("max_elapsed_minutes", spec.maxElapsedMinutes());
        declarations.put("max_fix_attempts", spec.maxFixAttempts());
        declarations.put("timeout_minutes", spec.timeoutMinutes());
        declarations.put("source_implementer_profile", spec.implementerProfile());
        declarations.put("source_reviewer_profile", spec.reviewerProfile());
        declarations.put("bundle_implementer_profile", PilotPrepareSpec.IMPLEMENTER_BUNDLE_NAME);
        declarations.put("bundle_reviewer_profile", PilotPrepareSpec.REVIEWER_BUNDLE_NAME);
        declarations.put("policy", "examples/pilot/policy.yaml");
        declarations.put("oseer_version", Main.VERSION);
        declarations.put("slice", "P2 offline external-pilot preparation; not all of P2; not P2PLAN-17");

        Map<String, Object> writer = profileFacts(generated.writer());
        Map<String, Object> reader = profileFacts(generated.reviewer());

        Map<String, Object> observations = new LinkedHashMap<>();
        observations.put("target_root", spec.targetRoot().toString());
        observations.put("target_revision", generated.targetRevision());
        observations.put("oseer_revision", generated.oseerRevision());
        observations.put("spec_sha256", GitRepository.contentSha256(options.spec()));
        observations.put("generated_file_sha256", fileHashes);
        observations.put("copied_resources", List.copyOf(copiedResources));
        observations.put("unresolved_dependencies", List.copyOf(unresolved));
        observations.put("required_call_budget", (long) generated.requiredCalls());
        observations.put("clean_path_calls", (long) generated.plan().minimumToFinish());
        observations.put("baseline_distinct_from_acceptance",
                disjoint(spec.baselineCommands(), spec.acceptanceCommands()));

        Map<String, Object> notRun = new LinkedHashMap<>();
        notRun.put("baseline_commands", "not_run");
        notRun.put("acceptance_commands", "not_run");
        notRun.put("reproduction_command", spec.reproductionCommand() == null ? "not_declared" : "not_run");
        notRun.put("vendor_calls", "not_run");
        notRun.put("oseer_run", "not_run");
        notRun.put("oseer_do", "not_run");
        notRun.put("oseer_role", "not_run");
        notRun.put("worktrees_or_terminals", "not_created");

        Map<String, Object> notProven = new LinkedHashMap<>();
        notProven.put("semantic_acceptance_strength", "not_proven");
        notProven.put("green_baseline", "not_run");
        notProven.put("runtime_authentication", "not_proven");
        notProven.put("quota", "not_proven");
        notProven.put("live_readiness", "not_proven");
        notProven.put("chain_limits_across_continuations", "not_run");
        notProven.put("execution_deadline", spec.maxElapsedMinutes() == null ? "not_declared" : "not_run");
        notProven.put("p4_strict_money_cap", "not_implemented");

        String installTo = Platform.normalizeSeparators(spec.targetRoot().resolve(".oseer").toString());
        Map<String, Object> preview = new LinkedHashMap<>();
        preview.put("config_home", "<bundle>/config");
        preview.put("working_directory", spec.targetRoot().toString());
        preview.put("install_target_config_to", installTo);
        preview.put("validate", "oseer validate " + spec.taskId());
        preview.put("dry_run", "oseer run " + spec.taskId() + " --run-id " + previewRunId + " --dry-run");
        preview.put("run_id", previewRunId);
        preview.put("env", Map.of(UserConfig.HOME_ENVIRONMENT_VARIABLE, "<bundle>/config"));

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("ok", true);
        report.put("code", PilotPrepareCommand.PREPARED_CODE);
        report.put("status", "prepared_not_run");
        report.put("spec", options.spec().toString());
        report.put("bundle", options.output().toString());
        report.put("runbook", options.output().resolve("RUNBOOK.md").toString());
        report.put("report_path", options.output().resolve("prepare-report.json").toString());
        report.put("target_config_installs_to", installTo);
        report.put("declarations", declarations);
        report.put("profiles", Map.of("implementer", writer, "reviewer", reader));
        report.put("observations", observations);
        report.put("not_run", notRun);
        report.put("not_proven", notProven);
        report.put("preview", preview);
        report.put("reproduction_check", Map.of(
                "command", spec.reproductionCommand() == null ? "" : spec.reproductionCommand(),
                "status", spec.reproductionCommand() == null ? "not_declared" : "enforced_by_oseer_run",
                "note", reproductionNote(spec)));
        report.put("operator_next_steps", List.of(
                "Review the generated project.yaml, task.yaml, policy and remapped profiles",
                "Copy bundle/target/.oseer into " + installTo + " only after that review",
                "Set " + UserConfig.HOME_ENVIRONMENT_VARIABLE + " to the bundle config home",
                "Run the printed validate and dry-run with the fresh run id " + previewRunId,
                reproductionNote(spec),
                "Choose A/B order, known-spend tolerance and whether to authorise a later live run",
                "Do not treat this bundle as proof of quota, authentication or live readiness"));
        report.put("source_and_global_homes_mutated", false);
        report.put("target_checkout_mutated", false);
        return report;
    }

    static String runbook(PilotPrepareCommand.Options options, PilotPrepareSpec spec,
                          PilotPrepareCommand.Generated generated, String previewRunId,
                          List<String> unresolved) {
        String bundle = options.output().toString();
        String configHome = options.output().resolve("config").toString();
        String installTo = spec.targetRoot().resolve(".oseer").toString();
        String reproduction = spec.reproductionCommand() == null ? "not_declared" : spec.reproductionCommand();
        String unresolvedBlock = unresolved.isEmpty()
                ? "None recorded.\n"
                : String.join("\n", unresolved.stream().map(item -> "- " + item).toList()) + "\n";
        return """
                # Offline pilot bundle

                This directory is a **reviewable preparation**, not a live run. `oseer pilot prepare`
                did not execute baseline or acceptance commands, did not call a vendor, did not
                invoke `oseer run` / `do` / `role`, and did not modify the target checkout or the
                process global Overseer home.

                Delivered P2 slice: deterministic offline preparation from an explicit operator
                spec. This does **not** close all of P2 or P2PLAN-17. The task's call, cost and
                repair limits bound every `--continue` of this trial, and
                `budgets.max_elapsed_minutes`, when declared, bounds its execution time; a strict
                money cap does not exist, because a Codex call reports no price.

                ## Install the target contract

                After review, copy `target/.oseer/` to:

                    %s

                That path is where the generated `project.yaml` and `tasks/%s.yaml` belong. This
                command did not copy them there.

                Isolated policy/config home (set before validate/run):

                    %s

                ## Preview (spends nothing; uses a fresh run id)

                PowerShell:

                ```powershell
                $env:%s = '%s'
                Set-Location '%s'
                oseer validate %s
                oseer run %s --run-id %s --dry-run
                ```

                POSIX:

                ```sh
                export %s='%s'
                cd '%s'
                oseer validate %s
                oseer run %s --run-id %s --dry-run
                ```

                A dry-run reserves that run id. A later live run needs a different one. Live is
                not authorised by this bundle.

                ## Declared checks (not_run)

                Green baseline (must stay distinct from the suite being repaired):

                %s

                Target red acceptance:

                %s

                Declared reproduction (preparation does not execute it):

                    %s

                %s

                ## Provenance

                | Fact | Value | Kind |
                |---|---|---|
                | Overseer version | %s | declaration |
                | Overseer revision | %s | observation, or explicitly unknown |
                | Target root | `%s` | declaration |
                | Target revision | %s | observation, or explicitly unknown |
                | Writer | %s / %s / %s | copied from the selected profile |
                | Reviewer | %s / %s / %s | copied from the selected profile |
                | Call cap | %s | declaration |
                | Repair | max_fix_attempts=%s, reserve=full, quota=stop | declaration |

                ## Unresolved operational dependencies

                %s
                ## Remaining operator decisions

                1. Confirm the task, base revision and that the red suite is not in the baseline.
                2. Review generated YAML, then install `.oseer` into the target checkout.
                3. Confirm the two remapped profiles still name the intended model/effort.
                4. Review the reproduction contract before authorising a live run.
                5. Choose known-spend tolerance, A/B order, and whether to authorise a live run.
                6. Do not read this file as proof of quota, authentication, green baseline or live readiness.

                Bundle path: `%s`
                """.formatted(
                installTo, spec.taskId(), configHome,
                UserConfig.HOME_ENVIRONMENT_VARIABLE, configHome,
                spec.targetRoot(), spec.taskId(), spec.taskId(), previewRunId,
                UserConfig.HOME_ENVIRONMENT_VARIABLE, Platform.normalizeSeparators(configHome),
                Platform.normalizeSeparators(spec.targetRoot().toString()), spec.taskId(), spec.taskId(),
                previewRunId,
                bullet(spec.baselineCommands()), bullet(spec.acceptanceCommands()),
                reproduction, reproductionNote(spec),
                Main.VERSION, generated.oseerRevision(), spec.targetRoot(),
                generated.targetRevision(),
                generated.writer().name(), generated.writer().model(), generated.writer().effort(),
                generated.reviewer().name(), generated.reviewer().model(), generated.reviewer().effort(),
                spec.maxRoleRuns(), spec.maxFixAttempts(),
                unresolvedBlock, bundle);
    }

    static String observations(PilotPrepareSpec spec, PilotPrepareCommand.Generated generated) {
        String reproduction = spec.reproductionCommand() == null ? "not_declared" : spec.reproductionCommand();
        String writer = generated.writer().vendor() + " " + generated.writer().model()
                + " " + generated.writer().effort() + " wall=" + generated.writer().wallClockMinutes();
        String reader = generated.reviewer().vendor() + " " + generated.reviewer().model()
                + " " + generated.reviewer().effort() + " wall=" + generated.reviewer().wallClockMinutes();
        return """
                # Pilot observation sheet

                Filled with **declarations** from `oseer pilot prepare`. Measurement fields stay
                `not_run` / `unknown` because this command does not execute the trial.

                | Field | A: ordinary workflow | B: Overseer |
                |---|---|---|
                | trial id and date | unknown | prepared, not started |
                | target repository and base commit | same base required | %s / %s |
                | Overseer commit | — | %s |
                | task sentence and independent acceptance command | | %s / `%s` |
                | model, effort and limits per role | choose | writer: %s; reviewer: %s |
                | order (which arm ran first) | choose before live | choose before live |
                | setup_minutes | unknown | unknown |
                | active_operator_minutes | unknown | unknown |
                | tool_maintenance_minutes | unknown | unknown |
                | elapsed_minutes, start to accepted or stopped | not_run | not_run |
                | interventions: count, minutes and reason for each | not_run | not_run |
                | outcome and stop_reason | not_started | prepared_not_run |
                | accepted by the independent acceptance check | not_run | not_run |
                | defects found after acceptance | not_applicable | not_applicable |
                | calls (vendor attempts) | not_run | not_run |
                | known_cost_usd and unpriced_calls | not_run | not_run |
                | tokens by vendor, in that vendor's own semantics | not_run | not_run |
                | notes | | Reproduction `%s` is still not_run. Dry-run is not acceptance. |

                Waiting at the human gate is not active time. A stopped trial stays in the sample.
                An Overseer patch needed in the middle of a live trial ends that trial.
                """.formatted(
                Platform.normalizeSeparators(spec.targetRoot().toString()), generated.targetRevision(),
                generated.oseerRevision(), spec.goal().replace("|", "\\|").replace("\n", " "),
                reproduction, writer, reader, reproduction);
    }

    private static Map<String, Object> profileFacts(Profile profile) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("profile", profile.name());
        row.put("role", profile.role());
        row.put("vendor", profile.vendor());
        row.put("model", profile.model());
        row.put("effort", profile.effort());
        row.put("runner", profile.runner());
        row.put("read_only", profile.readOnly());
        row.put("verified", profile.verified());
        row.put("wall_clock_minutes", profile.wallClockMinutes());
        row.put("args", profile.args());
        return row;
    }

    private static String reproductionNote(PilotPrepareSpec spec) {
        return spec.reproductionCommand() == null
                ? "Reproduction is not_declared; acceptance strength is unchecked."
                : "Reproduction is enforced_by_oseer_run: the live run will refuse to dispatch "
                        + "if the command passes on the unchanged base. A timeout is inconclusive.";
    }

    private static String bullet(List<String> commands) {
        if (commands.isEmpty()) return "- (none declared)\n";
        StringBuilder out = new StringBuilder();
        for (String command : commands) out.append("- `").append(command).append("`\n");
        return out.toString();
    }

    private static boolean disjoint(List<String> left, List<String> right) {
        Set<String> overlap = new LinkedHashSet<>(left);
        overlap.retainAll(right);
        return overlap.isEmpty();
    }
}
