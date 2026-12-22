package dev.oseer;

import dev.oseer.config.UserConfig;
import dev.oseer.config.UserSetup;
import dev.oseer.process.ProcessRunner;
import dev.oseer.run.JudgeCommand;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * First-class Judge / Gatekeeper mode ({@code oseer judge}): verifies an existing worktree in
 * place with mechanical gates and independent cross-vendor review, without cutting another
 * worktree, dispatching an implementer, or requiring a hand-written task YAML.
 */
public final class JudgeCommandTest implements Suite {
    @Override public String name() { return "judge-command"; }

    private static final boolean WINDOWS =
            System.getProperty("os.name", "").toLowerCase().contains("win");

    @Override public void run(Check check) throws Exception {
        helpFlagChecks(check);
        argumentParsingChecks(check);
        shippedTemplatesParseChecks(check);

        Path sandbox = Files.createTempDirectory("oseer-judge-test-");
        try {
            Path home = sandbox.resolve("home");
            new UserSetup().run(home);
            preflightAndFailClosedChecks(check, sandbox, home);
            gatesOnlyChecks(check, sandbox, home);
            fullReviewWithStubVendorChecks(check, sandbox, home);
            saveTaskAndGitGoalChecks(check, sandbox, home);
            continuationChecks(check, sandbox, home);
            goalAndWriterGuardChecks(check, sandbox, home);
        } finally {
            deleteTree(sandbox);
        }
    }

    private void helpFlagChecks(Check check) throws Exception {
        for (String flag : List.of("--help", "-h")) {
            Path dir = Files.createTempDirectory("oseer-judge-help-");
            Path home = Files.createTempDirectory("oseer-judge-help-home-");
            try {
                List<String> command = List.of(
                        javaBin(), "-cp", classPath(), "dev.oseer.Main", "judge", flag);
                ProcessBuilder builder = new ProcessBuilder(command).directory(dir.toFile());
                builder.environment().put("OSEER_CONFIG_HOME", home.toString());
                Process process = builder.start();
                String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                process.getErrorStream().readAllBytes();
                if (!process.waitFor(30, TimeUnit.SECONDS)) process.destroyForcibly();
                check.eq("judge " + flag + " exits 0", 0, process.exitValue());
                check.contains("judge " + flag + " prints usage", stdout, "usage: oseer judge");
                check.that("judge " + flag + " creates no .oseer directory", !Files.exists(dir.resolve(".oseer")));
            } finally {
                deleteTree(dir);
                deleteTree(home);
            }
        }
    }

    private void argumentParsingChecks(Check check) {
        JudgeCommand.Options parsed = JudgeCommand.parse(new String[] {
                "judge", "--writer", "Claude, codex", "--writer", "grok",
                "--scope", "code", "--checks", "fast", "--base-ref", "origin/main",
                "--risk", "high", "--reviewers", "2", "--use", "review=grok-review",
                "--effort", "review=high", "--max-role-runs", "4", "--max-cost-usd", "5.5",
                "--manual-check", "Verified keyboard nav by hand",
                "--dry-run", "--quiet", "Add dark mode toggle"
        });
        check.eq("positional goal joins cleanly", "Add dark mode toggle", parsed.goal());
        check.eq("comma-separated and repeated --writer normalize and preserve order",
                List.of("claude", "codex", "grok"), parsed.writers());
        check.eq("scope parsed", "code", parsed.scope());
        check.eq("checks parsed", "fast", parsed.checks());
        check.eq("base-ref parsed", "origin/main", parsed.baseRef());
        check.eq("risk parsed", "high", parsed.risk());
        check.eq("max-role-runs parsed", 4L, parsed.maxRoleRuns());
        check.eq("max-cost-usd parsed", 5.5, parsed.maxCostUsd());
        check.eq("manual-check parsed", List.of("Verified keyboard nav by hand"), parsed.manualVerification());
        check.that("dry-run switch parsed", parsed.dryRun());

        check.eq("--watch is accepted and stays out of the goal", "Goal",
                JudgeCommand.parse(new String[] {"judge", "--writer", "claude", "--watch", "Goal"}).goal());

        check.rejects("unknown flag is refused rather than swallowed into goal",
                "judge does not know --dry-rnu",
                () -> JudgeCommand.parse(new String[] {"judge", "--writer", "claude", "--dry-rnu", "Goal"}));
        check.rejects("conflicting goal sources are refused",
                "choose at most one of",
                () -> JudgeCommand.parse(new String[] {"judge", "--writer", "claude", "--from-gsd", "--goal-from-git"}));
        // `--writer --dry-run` once named a vendor "--dry-run" and started a paid run.
        check.rejects("an option is never taken as another option's value",
                "--writer requires a value, but the next argument is the option --dry-run",
                () -> JudgeCommand.parse(new String[] {"judge", "--writer", "--dry-run", "Goal"}));
        check.rejects("goal text beside a derived goal is refused, not dropped",
                "choose at most one of",
                () -> JudgeCommand.parse(new String[] {"judge", "--writer", "claude", "--from-gsd", "Goal"}));
        check.rejects("an unquoted --goal is refused, not cut to its first word",
                "the goal was given twice",
                () -> JudgeCommand.parse(new String[] {"judge", "--writer", "claude", "--goal", "Add", "dark mode"}));
        check.rejects("unsafe base_ref is refused",
                "not a safe git revision name",
                () -> JudgeCommand.parse(new String[] {"judge", "--writer", "claude", "--base-ref", "--upload-pack=x", "Goal"}));
        check.rejects("invalid run-id is refused",
                "--run-id must match",
                () -> JudgeCommand.parse(new String[] {"judge", "--writer", "claude", "--run-id", "../bad", "Goal"}));
        check.rejects("--save-task cannot be combined with --gates-only",
                "--save-task cannot be combined with --gates-only",
                () -> JudgeCommand.parse(new String[] {"judge", "--gates-only", "--save-task", "my-gate"}));
        check.rejects("out-of-range --max-role-runs is refused",
                "--max-role-runs must be 1..50",
                () -> JudgeCommand.parse(new String[] {"judge", "--writer", "claude", "--max-role-runs", "0", "Goal"}));
    }

    private void shippedTemplatesParseChecks(Check check) throws Exception {
        Path playwrightExample = Path.of("examples/judge/project-playwright.yaml");
        if (Files.isRegularFile(playwrightExample)) {
            var parsed = dev.oseer.config.ProjectConfig.parse(
                    Files.readString(playwrightExample, StandardCharsets.UTF_8), playwrightExample.toString());
            check.that("Playwright example declares e2e checks", parsed.checks().containsKey("e2e"));
            check.eq("Playwright example sets fast baseline", "fast", parsed.defaultBaselineChecks());
        }
        Path baselineTemplate = Path.of("examples/evals/option-a-ab/baseline-template.json");
        if (Files.isRegularFile(baselineTemplate)) {
            Map<String, Object> parsed = dev.oseer.json.Json.parseObject(
                    Files.readString(baselineTemplate, StandardCharsets.UTF_8));
            check.that("Option A A/B baseline template parses with experiments",
                    parsed.get("experiments") instanceof List<?> list && !list.isEmpty());
        }
    }

    private void preflightAndFailClosedChecks(Check check, Path sandbox, Path home) throws Exception {
        UserConfig user = UserConfig.load(home);

        // Uninitialized repo: oseer judge must refuse without writing .oseer/project.yaml.
        Path uninit = sandbox.resolve("uninit");
        Files.createDirectories(uninit);
        JudgeCommand.Outcome notInit = new JudgeCommand(new ProcessRunner()).run(
                JudgeCommand.parse(new String[] {"judge", "--project", uninit.toString(), "--writer", "claude", "Goal"}),
                user);
        check.that("uninitialized directory fails closed", !notInit.ok());
        check.eq("uninitialized directory reports project_not_initialized", "project_not_initialized", notInit.code());
        check.that("uninitialized refusal writes nothing under .oseer", !Files.exists(uninit.resolve(".oseer")));

        // Multi-scope project without --scope refuses rather than guessing blast radius.
        Path multi = newProject(sandbox, "multi-scope", """
                version: 1
                project: multi-scope
                base_ref: main
                checks:
                  fast: ["%s"]
                scopes:
                  code: [src]
                  docs: [docs]
                defaults:
                  checks: fast
                  risk: medium
                """.formatted(passingCheckCommand()));
        JudgeCommand.Outcome noScope = new JudgeCommand(new ProcessRunner()).run(
                JudgeCommand.parse(new String[] {"judge", "--project", multi.toString(), "--writer", "claude", "Goal"}),
                user);
        check.eq("multiple scopes require explicit --scope", "scope_required", noScope.code());

        JudgeCommand.Outcome badScope = new JudgeCommand(new ProcessRunner()).run(
                JudgeCommand.parse(new String[] {"judge", "--project", multi.toString(), "--scope", "ghost", "--writer", "claude", "Goal"}),
                user);
        check.eq("unknown scope is refused", "scope_unknown", badScope.code());

        JudgeCommand.Outcome badChecks = new JudgeCommand(new ProcessRunner()).run(
                JudgeCommand.parse(new String[] {"judge", "--project", multi.toString(), "--scope", "code", "--checks", "ghost", "--writer", "claude", "Goal"}),
                user);
        check.eq("unknown checks set is refused", "checks_unknown", badChecks.code());

        JudgeCommand.Outcome noWriter = new JudgeCommand(new ProcessRunner()).run(
                JudgeCommand.parse(new String[] {"judge", "--project", multi.toString(), "--scope", "code", "Goal"}),
                user);
        check.eq("review mode without --writer fails closed", "writer_required", noWriter.code());

        JudgeCommand.Outcome noGoal = new JudgeCommand(new ProcessRunner()).run(
                JudgeCommand.parse(new String[] {"judge", "--project", multi.toString(), "--scope", "code", "--writer", "claude"}),
                user);
        check.eq("review mode without goal fails closed", "goal_required", noGoal.code());

        JudgeCommand.Outcome noGsd = new JudgeCommand(new ProcessRunner()).run(
                JudgeCommand.parse(new String[] {"judge", "--project", multi.toString(), "--scope", "code", "--writer", "claude", "--from-gsd"}),
                user);
        check.eq("--from-gsd without .planning/STATE.md fails closed", "gsd_state_missing", noGsd.code());

        // Non-Latin goal via --goal-file arrives intact and validates cleanly.
        Path goalFile = sandbox.resolve("cyrillic-goal.txt");
        Files.writeString(goalFile, "Добавить кнопку сохранения и проверить обработку ошибок", StandardCharsets.UTF_8);
        JudgeCommand.Outcome cyrillicDry = new JudgeCommand(new ProcessRunner()).run(
                JudgeCommand.parse(new String[] {
                        "judge", "--project", multi.toString(), "--scope", "code", "--gates-only",
                        "--goal-file", goalFile.toString(), "--dry-run"
                }), user);
        check.that("UTF-8 Cyrillic goal file succeeds in dry-run", cyrillicDry.ok());
        check.eq("goal_source records goal_file", "goal_file", cyrillicDry.report().get("goal_source"));
    }

    private void gatesOnlyChecks(Check check, Path sandbox, Path home) throws Exception {
        UserConfig user = UserConfig.load(home);
        Path project = newProject(sandbox, "gates-only", singleScopeProject("gates-only", passingCheckCommand()));
        Files.writeString(project.resolve("src/result.txt"), "changed by external agent\n", StandardCharsets.UTF_8);

        JudgeCommand.Outcome dry = new JudgeCommand(new ProcessRunner()).run(
                JudgeCommand.parse(new String[] {
                        "judge", "--project", project.toString(), "--gates-only", "--dry-run", "--run-id", "jg-dry"
                }), user);
        check.that("--gates-only --dry-run succeeds without --writer", dry.ok());
        check.eq("--gates-only --dry-run reports dry_run", "dry_run", dry.code());
        check.eq("--gates-only --dry-run reports judge_gates_only", "judge_gates_only", dry.report().get("mode"));
        check.that("--gates-only --dry-run leaves no .oseer/runs directory", !Files.exists(project.resolve(".oseer/runs")));

        JudgeCommand.Outcome pass = new JudgeCommand(new ProcessRunner()).run(
                JudgeCommand.parse(new String[] {
                        "judge", "--project", project.toString(), "--gates-only", "--run-id", "jg-pass"
                }), user);
        check.that("--gates-only passes when check and scope hold", pass.ok());
        check.eq("--gates-only code is passed", "passed", pass.code());
        check.that("--gates-only writes machine-gate evidence",
                Files.isRegularFile(project.resolve(".oseer/runs/jg-pass/evidence.jsonl")));

        check.that("--gates-only does not dirty git status",
                !git(project, "status", "--porcelain", "--untracked-files=all").contains(".oseer/runs"));

        // Out-of-scope modification must still be caught by --gates-only.
        Files.writeString(project.resolve("outside.txt"), "rogue edit\n", StandardCharsets.UTF_8);
        JudgeCommand.Outcome outside = new JudgeCommand(new ProcessRunner()).run(
                JudgeCommand.parse(new String[] {
                        "judge", "--project", project.toString(), "--gates-only", "--run-id", "jg-outside"
                }), user);
        check.that("--gates-only refuses out-of-scope edits", !outside.ok());
        check.eq("--gates-only reports preflight_outside_scope", "preflight_outside_scope", outside.code());
    }

    private void fullReviewWithStubVendorChecks(Check check, Path sandbox, Path home) throws Exception {
        Path project = newProject(sandbox, "judge-review", singleScopeProject("judge-review", passingCheckCommand()));
        Files.writeString(project.resolve(".gitignore"), ".planning/\n", StandardCharsets.UTF_8);
        git(project, "add", ".gitignore");
        git(project, "commit", "-qm", "ignore local planning state");
        Files.createDirectories(project.resolve(".planning"));
        Files.writeString(project.resolve(".planning/STATE.md"), """
                # Phase 2: Checkout Safety
                Current goal: Guard concurrent checkout retries with idempotency keys.
                Status: Executed, awaiting verification.
                """, StandardCharsets.UTF_8);
        git(project, "checkout", "-qb", "feat/checkout-safety");
        Files.writeString(project.resolve("src/result.txt"), "idempotency guard implemented\n", StandardCharsets.UTF_8);
        git(project, "add", "src/result.txt");
        git(project, "commit", "-qm", "Guard checkout retries");

        Path implCounter = sandbox.resolve("judge-impl.count");
        Path authorReviewCounter = sandbox.resolve("judge-author-review.count");
        Path independentReviewCounter = sandbox.resolve("judge-indep-review.count");
        Path objectingReviewCounter = sandbox.resolve("judge-objecting-review.count");

        writeStubProfile(home, "judge-impl", "implementer", "implvendor", false,
                "implementer", "role, task_id, status, summary, files_changed", "impl", implCounter, 1);
        writeStubProfile(home, "judge-review-author", "reviewer", "authorvendor", true,
                "reviewer", "role, task_id, status, verdict, summary, findings", "review", authorReviewCounter, 1);
        writeStubProfile(home, "judge-review-indep", "reviewer", "reviewvendor", true,
                "reviewer", "role, task_id, status, verdict, summary, findings", "review", independentReviewCounter, 1);
        writeStubProfile(home, "judge-review-objecting", "reviewer", "reviewvendor", true,
                "reviewer", "role, task_id, status, verdict, summary, findings", "review", objectingReviewCounter, 99);

        writePolicy(home, "[judge-review-author, judge-review-indep]");
        UserConfig user = UserConfig.load(home);

        // 1. Dry run previews independent cast, skips implementer, and writes no .judge.yaml or decision.json.
        JudgeCommand.Outcome preview = new JudgeCommand(new ProcessRunner()).run(
                JudgeCommand.parse(new String[] {
                        "judge", "--project", project.toString(), "--writer", "authorvendor",
                        "--from-gsd", "--dry-run", "--run-id", "j-dry"
                }), user);
        check.that("judge --dry-run succeeds", preview.ok());
        check.eq("judge --dry-run records mode judge", "judge", preview.report().get("mode"));
        check.eq("judge --dry-run records gsd goal source", "gsd", preview.report().get("goal_source"));
        check.eq("judge --dry-run stays in place", Boolean.FALSE, preview.report().get("isolated"));
        check.that("judge --dry-run writes no ephemeral .judge.yaml",
                !Files.exists(project.resolve(".oseer/runs/j-dry.judge.yaml")));
        check.that("judge --dry-run writes no decision.json",
                !Files.exists(project.resolve(".oseer/runs/j-dry/decision.json")));
        check.that("judge --dry-run never dispatches implementer", !Files.exists(implCounter));

        // 2. Live offline judge run with StubVendor: skips implementer, excludes authorvendor, passes with reviewvendor.
        JudgeCommand.Outcome clean = new JudgeCommand(new ProcessRunner()).run(
                JudgeCommand.parse(new String[] {
                        "judge", "--project", project.toString(), "--writer", "authorvendor",
                        "--from-gsd", "--run-id", "j-clean"
                }), user);
        check.that("clean judge run succeeds", clean.ok());
        check.eq("clean judge stops at human_gate", "human_gate", clean.report().get("next_action"));
        check.eq("clean judge reason is ready_for_human", "ready_for_human", clean.code());
        check.eq("clean judge uses zero fix rounds", 0L, clean.summaryReport().get("attempts_used"));
        check.eq("clean judge attributes authorvendor in writer_vendors",
                List.of("authorvendor"), clean.summaryReport().get("writer_vendors"));
        check.eq("clean judge earns independent review_assurance",
                "independent", clean.summaryReport().get("review_assurance"));
        check.that("clean judge never dispatched implementer", !Files.exists(implCounter));
        check.that("clean judge excluded same-vendor reviewer (authorvendor)", !Files.exists(authorReviewCounter));
        check.that("clean judge ran independent reviewer (reviewvendor)", Files.exists(independentReviewCounter));
        check.that("clean judge wrote durable decision.json",
                Files.isRegularFile(project.resolve(".oseer/runs/j-clean/decision.json")));
        check.that("clean judge kept contract under .oseer/runs",
                Files.isRegularFile(project.resolve(".oseer/runs/j-clean.judge.yaml")));
        Path reviewPrompt = project.resolve(".oseer/runs/j-clean--reviewer-0/prompts/reviewer.md");
        check.that("reviewer prompt received GSD state goal",
                Files.isRegularFile(reviewPrompt)
                        && Files.readString(reviewPrompt).contains("Guard concurrent checkout retries"));
        String gitStatus = git(project, "status", "--porcelain", "--untracked-files=all");
        check.that("ephemeral judge evidence does not dirty git status",
                !gitStatus.contains(".oseer/runs"));

        // 3. Cross-vendor refusal: when writer is the ONLY vendor on the reviewer roster, judge stops before dispatch.
        writePolicy(home, "[judge-review-author]");
        UserConfig singleReviewerUser = UserConfig.load(home);
        JudgeCommand.Outcome noIndependent = new JudgeCommand(new ProcessRunner()).run(
                JudgeCommand.parse(new String[] {
                        "judge", "--project", project.toString(), "--writer", "authorvendor",
                        "--run-id", "j-no-indep", "Verify checkout safety"
                }), singleReviewerUser);
        check.that("judge refuses when no independent reviewer exists", !noIndependent.ok());
        check.that("same-vendor reviewer is never called", !Files.exists(authorReviewCounter));

        // 4. Blocking P1 finding: stops with blocking_findings_remain, zero fix rounds, no implementer call.
        writePolicy(home, "[judge-review-objecting]");
        UserConfig objectingUser = UserConfig.load(home);
        JudgeCommand.Outcome blocked = new JudgeCommand(new ProcessRunner()).run(
                JudgeCommand.parse(new String[] {
                        "judge", "--project", project.toString(), "--writer", "authorvendor",
                        "--run-id", "j-blocked", "Verify checkout safety"
                }), objectingUser);
        check.that("blocking P1 finding fails the judge run", !blocked.ok());
        check.eq("blocking P1 finding stops as blocking_findings_remain",
                "blocking_findings_remain", blocked.code());
        check.eq("blocking P1 finding triggers zero fix rounds", 0L, blocked.summaryReport().get("attempts_used"));
        check.eq("objecting stage is named", List.of("review"), blocked.report().get("objecting_stages"));
        check.that("blocking P1 never dispatches implementer", !Files.exists(implCounter));
    }

    private void saveTaskAndGitGoalChecks(Check check, Path sandbox, Path home) throws Exception {
        Path project = newProject(sandbox, "judge-git-save", singleScopeProject("judge-git-save", passingCheckCommand()));
        git(project, "checkout", "-qb", "feat/git-goal");
        Files.writeString(project.resolve("src/result.txt"), "added feature\n", StandardCharsets.UTF_8);
        git(project, "add", "src/result.txt");
        git(project, "commit", "-qm", "Add retry backoff header");

        Path indepCounter = sandbox.resolve("judge-save-review.count");
        writeStubProfile(home, "judge-save-review", "reviewer", "reviewvendor", true,
                "reviewer", "role, task_id, status, verdict, summary, findings", "review", indepCounter, 1);
        writePolicy(home, "[judge-save-review]");
        UserConfig user = UserConfig.load(home);

        JudgeCommand.Outcome saved = new JudgeCommand(new ProcessRunner()).run(
                JudgeCommand.parse(new String[] {
                        "judge", "--project", project.toString(), "--writer", "claude",
                        "--goal-from-git", "--base-ref", "main",
                        "--save-task", "pr-retry-header", "--run-id", "j-save-1"
                }), user);
        check.that("--goal-from-git and --save-task run succeeds", saved.ok());
        check.eq("--goal-from-git sets goal_source git", "git", saved.report().get("goal_source"));
        Path savedFile = project.resolve(".oseer/tasks/pr-retry-header.yaml");
        check.that("--save-task writes durable task contract", Files.isRegularFile(savedFile));
        String savedYaml = Files.readString(savedFile, StandardCharsets.UTF_8);
        check.contains("saved contract contains commit subject", savedYaml, "Add retry backoff header");
        check.contains("saved contract sets mode: review", savedYaml, "mode: review");

        // Conflicting --save-task refuses without overwriting existing contract.
        JudgeCommand.Outcome conflict = new JudgeCommand(new ProcessRunner()).run(
                JudgeCommand.parse(new String[] {
                        "judge", "--project", project.toString(), "--writer", "claude",
                        "--save-task", "pr-retry-header", "--run-id", "j-save-2", "Completely different goal"
                }), user);
        check.that("conflicting --save-task is refused", !conflict.ok());
        check.eq("conflicting --save-task reports task_conflict", "task_conflict", conflict.code());
        check.eq("existing saved task bytes remain intact", savedYaml, Files.readString(savedFile, StandardCharsets.UTF_8));
    }

    /** Every follow-up command must find the contract judge keeps beside its evidence. */
    private void continuationChecks(Check check, Path sandbox, Path home) throws Exception {
        Path project = newProject(sandbox, "judge-continue", singleScopeProject("judge-continue", passingCheckCommand()));
        git(project, "checkout", "-qb", "feat/continue");
        Files.writeString(project.resolve("src/result.txt"), "candidate\n", StandardCharsets.UTF_8);
        git(project, "commit", "-qam", "Candidate");
        writeStubProfile(home, "judge-cont-objecting", "reviewer", "reviewvendor", true,
                "reviewer", "role, task_id, status, verdict, summary, findings", "review",
                sandbox.resolve("judge-cont-obj.count"), 99);
        writeStubProfile(home, "judge-cont-passing", "reviewer", "reviewvendor", true,
                "reviewer", "role, task_id, status, verdict, summary, findings", "review",
                sandbox.resolve("judge-cont-pass.count"), 1);
        writePolicy(home, "[judge-cont-objecting]");
        JudgeCommand.Outcome blocked = new JudgeCommand(new ProcessRunner()).run(JudgeCommand.parse(new String[] {
                "judge", "--project", project.toString(), "--writer", "claude", "--run-id", "j-c1", "Judge it"}),
                UserConfig.load(home));
        check.eq("the run to continue is blocked", "blocking_findings_remain", blocked.code());
        String contract = ".oseer/runs/j-c1.judge.yaml";
        check.eq("the summary names the ephemeral contract", contract, blocked.summaryReport().get("contract_path"));
        check.contains("printed next steps name a contract that exists",
                String.valueOf(blocked.summaryReport().get("next_step")), "oseer run " + contract + " --continue j-c1");
        Map<String, Object> gap = new java.util.LinkedHashMap<>(blocked.summaryReport());
        gap.put("reason", "contract_mutated");
        check.contains("a fresh judge run stays on the candidate's own tree",
                String.valueOf(dev.oseer.run.NextStep.of("contract_mutated", gap, project)),
                "oseer run " + contract + " --in-place --run-id");
        check.that("no printed next step uses the task id, which finds nothing",
                !String.valueOf(blocked.summaryReport().get("next_step")).contains("oseer run judge-"));
        check.eq("the report still knows the goal", "Judge it",
                new dev.oseer.ledger.RunReport().of(project, "j-c1").get("goal"));

        // The contract is pinned like any other: an edit is a contract change, not evidence.
        Path file = project.resolve(contract);
        Map<String, String> pinned = dev.oseer.config.OverseerTree.snapshot(project, null, file);
        check.that("the judge contract is in the snapshot", pinned.containsKey(contract));
        String original = Files.readString(file, StandardCharsets.UTF_8);
        Files.writeString(file, original.replace("claude", "codex"), StandardCharsets.UTF_8);
        check.eq("rewriting prior_writers counts as a mutated contract", List.of(contract + " (modified)"),
                dev.oseer.config.OverseerTree.changedSince(project, pinned));
        Map<String, Object> restored = new dev.oseer.config.RestoreContractCommand().run(project, "j-c1");
        check.eq("restore-contract puts the judge contract back", Boolean.TRUE, restored.get("ok"));
        check.eq("restored bytes match", original, Files.readString(file, StandardCharsets.UTF_8));

        // The same id again must not replace the terms the first run was judged under.
        JudgeCommand.Outcome reused = new JudgeCommand(new ProcessRunner()).run(JudgeCommand.parse(new String[] {
                "judge", "--project", project.toString(), "--writer", "codex", "--run-id", "j-c1", "Other goal"}),
                UserConfig.load(home));
        check.eq("a used run id is refused", "run_id_exists", reused.code());
        check.eq("the first run's contract is untouched", original, Files.readString(file, StandardCharsets.UTF_8));

        // approve --decision advance, then land: the loop a person follows after a fix.
        writePolicy(home, "[judge-cont-passing]");
        // The stub answers no availability ping, and this path uses the live readiness check.
        Files.writeString(home.resolve("settings.yaml"), "version: 1\ncheck:\n  before_run: false\n",
                StandardCharsets.UTF_8);
        Files.writeString(project.resolve("src/result.txt"), "candidate fixed\n", StandardCharsets.UTF_8);
        git(project, "commit", "-qam", "Fix");
        var advanced = cli(project, home, "approve", "j-c1", "--decision", "advance", "--note", "fixed",
                "--no-orca-gate", "--no-workspace-status", "--quiet");
        check.contains("advance runs the judge contract again", advanced, "ready_for_human");
        String next = "";
        try (var runs = Files.list(project.resolve(".oseer/runs"))) {
            for (Path run : runs.toList()) {
                String name = run.getFileName().toString();
                if (!name.equals("j-c1") && !name.contains("--") && Files.isRegularFile(run.resolve("task-run.json"))) next = name;
            }
        }
        check.contains("the continued run keeps naming the contract",
                Files.readString(project.resolve(".oseer/runs").resolve(next).resolve("task-run.json")), contract);
        cli(project, home, "approve", next, "--decision", "accept");
        String landed = cli(project, home, "land", next);
        check.that("land finds the contract of an accepted judge run", !landed.contains("task not found"));
        check.contains("land previews the branch", landed, "feat/continue");
    }

    private void goalAndWriterGuardChecks(Check check, Path sandbox, Path home) throws Exception {
        UserConfig user = UserConfig.load(home);
        Path project = newProject(sandbox, "judge-guards",
                singleScopeProject("judge-guards", passingCheckCommand()).replace("risk: medium", "risk: high"));
        Files.writeString(project.resolve("src/result.txt"), "uncommitted\n", StandardCharsets.UTF_8);

        JudgeCommand.Outcome noCommits = judge(project, user, "--writer", "claude", "--goal-from-git", "--dry-run");
        check.eq("uncommitted work does not borrow the base's last commit subject",
                "git_goal_unavailable", noCommits.code());

        JudgeCommand.Outcome typo = judge(project, user, "--writer", "cladue", "--dry-run", "Goal");
        check.eq("a writer nobody can be compared with is refused", "writer_unknown", typo.code());
        check.eq("a router is not a writer", "writer_unknown",
                judge(project, user, "--writer", "openrouter", "--dry-run", "Goal").code());
        for (var alias : Map.of("glm", "z-ai", "gpt", "openai", "deepseek-v4-flash", "deepseek",
                "claude", "claude", "reviewvendor", "reviewvendor").entrySet()) {
            JudgeCommand.Outcome named = judge(project, user, "--writer", alias.getKey(), "--dry-run", "Goal");
            check.eq("--writer " + alias.getKey() + " excludes its developer",
                    List.of(alias.getValue()), named.report().get("prior_writers"));
            check.eq("a high project default is not lowered to medium",
                    "high", named.summaryReport().get("risk"));
        }

        Path bom = sandbox.resolve("bom-goal.txt");
        Files.writeString(bom, "\uFEFFПроверить", StandardCharsets.UTF_8);
        judge(project, user, "--writer", "claude", "--goal-file", bom.toString(), "--run-id", "j-bom");
        check.contains("a Windows BOM does not reach the goal",
                Files.readString(project.resolve(".oseer/runs/j-bom.judge.yaml"), StandardCharsets.UTF_8),
                "goal: \"Проверить\"");

        Files.createDirectories(project.resolve(".planning"));
        Files.writeString(project.resolve(".planning/STATE.md"),
                "---\ngsd_state_version: 1.0\nprogress:\n  percent: 40\n---\n# State\nPhase 2: Checkout\n",
                StandardCharsets.UTF_8);
        git(project, "add", "-A");
        judge(project, user, "--writer", "claude", "--from-gsd", "--run-id", "j-gsd");
        String gsd = Files.readString(project.resolve(".oseer/runs/j-gsd.judge.yaml"), StandardCharsets.UTF_8);
        check.contains("the GSD goal carries the phase", gsd, "Phase 2: Checkout");
        check.that("the GSD goal drops STATE.md metadata", !gsd.contains("gsd_state_version"));
    }

    private static JudgeCommand.Outcome judge(Path project, UserConfig user, String... rest) throws Exception {
        List<String> args = new ArrayList<>(List.of("judge", "--project", project.toString()));
        args.addAll(List.of(rest));
        return new JudgeCommand(new ProcessRunner()).run(JudgeCommand.parse(args.toArray(String[]::new)), user);
    }

    /** The real CLI in {@code project}; stdout is one JSON object. */
    private static String cli(Path project, Path home, String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of(javaBin(), "-cp", classPath(), "dev.oseer.Main"));
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command).directory(project.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().put("OSEER_CONFIG_HOME", home.toString());
        Process process = builder.start();
        process.getOutputStream().close();
        String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(60, TimeUnit.SECONDS)) process.destroyForcibly();
        return stdout;
    }

    private Path newProject(Path sandbox, String name, String projectYaml) throws Exception {
        Path project = sandbox.resolve(name);
        Files.createDirectories(project.resolve("src"));
        Files.createDirectories(project.resolve(".oseer"));
        Files.writeString(project.resolve("src/result.txt"), "base\n", StandardCharsets.UTF_8);
        Files.writeString(project.resolve(".oseer/project.yaml"), projectYaml, StandardCharsets.UTF_8);
        git(project, "init", "-q", "-b", "main", ".");
        git(project, "config", "user.email", "test@example.invalid");
        git(project, "config", "user.name", "test");
        git(project, "add", "-A");
        git(project, "commit", "-qm", "base");
        return project;
    }

    private static String singleScopeProject(String name, String checkCmd) {
        return """
                version: 1
                project: %s
                base_ref: main
                checks:
                  fast: ["%s"]
                scopes:
                  code: [src]
                defaults:
                  checks: fast
                  risk: medium
                """.formatted(name, checkCmd);
    }

    private static String passingCheckCommand() {
        return WINDOWS ? "cmd /c echo ok" : "echo ok";
    }

    private void writePolicy(Path home, String reviewerProfiles) throws IOException {
        Files.writeString(home.resolve("policy.yaml"), """
                version: 1
                roles:
                  implementer: { profiles: [judge-impl], strategy: first, require_independent_vendor: false }
                  reviewer: { profiles: %s, strategy: rotate, require_independent_vendor: true }
                review: { required_for_risk: [medium, high] }
                workflow:
                  stages:
                    - { stage: implement, run: role, role: implementer, on_fail: stop }
                    - { stage: gates, run: machine_gates, on_fail: fix }
                    - { stage: review, run: role, role: reviewer, when: [review_required], on_fail: stop, on_findings: fix }
                """.formatted(reviewerProfiles), StandardCharsets.UTF_8);
    }

    private void writeStubProfile(Path home, String name, String role, String vendor, boolean readOnly,
                                  String promptName, String requiredFields, String stubMode,
                                  Path counter, int threshold) throws IOException {
        Path dir = home.resolve("profiles");
        Files.createDirectories(dir);
        String javaExe = javaBin().replace("\\", "\\\\");
        String cp = classPath().replace("\\", "\\\\");
        String counterStr = counter.toAbsolutePath().toString().replace("\\", "\\\\");
        Files.writeString(dir.resolve(name + ".yaml"), """
                version: 1
                profile: %s
                role: %s
                vendor: %s
                command: "%s"
                read_only: %s
                args:
                  - "-cp"
                  - "%s"
                  - "dev.oseer.testing.StubVendor"
                  - "%s"
                  - "--counter"
                  - "%s"
                  - "--threshold"
                  - "%d"
                  - "--prompt-file"
                  - "{{prompt_file}}"
                limits: { wall_clock_minutes: 2 }
                prompt_template: prompts/%s.md
                json_schema: schemas/%s.json
                artifact:
                  required_fields: [%s]
                verification:
                  verified_on: "2026-12-21"
                """.formatted(name, role, vendor, javaExe, readOnly, cp, stubMode, counterStr, threshold,
                promptName, promptName, requiredFields), StandardCharsets.UTF_8);
    }

    private static String git(Path root, String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(args));
        ProcessRunner.Result result = new ProcessRunner().run(
                command, root, Duration.ofSeconds(20), ProcessRunner.DEFAULT_CAPTURE_BYTES, null);
        if (!result.ok()) {
            throw new IOException("git " + List.of(args) + " failed: " + result.stderr() + " / " + result.stdout());
        }
        return result.stdout();
    }

    private static String javaBin() {
        return Path.of(System.getProperty("java.home"), "bin", WINDOWS ? "java.exe" : "java").toString();
    }

    private static String classPath() {
        List<String> absolute = new ArrayList<>();
        for (String entry : System.getProperty("java.class.path")
                .split(java.util.regex.Pattern.quote(java.io.File.pathSeparator))) {
            absolute.add(Path.of(entry).toAbsolutePath().toString());
        }
        return String.join(java.io.File.pathSeparator, absolute);
    }

    private static void deleteTree(Path root) {
        if (root == null || !Files.exists(root)) return;
        try (var walk = Files.walk(root)) {
            walk.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }
}
