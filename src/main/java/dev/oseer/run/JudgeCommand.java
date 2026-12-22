package dev.oseer.run;

import dev.oseer.config.ConfigLoader;
import dev.oseer.config.ContractRef;
import dev.oseer.config.ModelDeveloper;
import dev.oseer.config.Profile;
import dev.oseer.config.ProjectConfig;
import dev.oseer.config.RepoPath;
import dev.oseer.config.RunOverride;
import dev.oseer.config.TaskDraft;
import dev.oseer.config.TaskSpec;
import dev.oseer.config.UserConfig;
import dev.oseer.execution.ModelCheck;
import dev.oseer.execution.WorktreeLease;
import dev.oseer.gate.GateRunner;
import dev.oseer.git.GitRepository;
import dev.oseer.git.RunsExclusion;
import dev.oseer.ledger.EvidenceLedger;
import dev.oseer.process.ProcessRunner;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * First-class Judge / Gatekeeper entry point ({@code oseer judge}).
 *
 * <p>Judges the current checkout or worktree in place — typically code already written outside
 * Overseer (for example by Orca with GSD, BMAD, Superpowers, Claude Code, Codex or Grok) —
 * without cutting another worktree, without dispatching an implementer or planner, and without
 * editing tracked repository files. All mechanical invariants remain in force: machine gates,
 * blast radius, {@code .oseer} contract integrity, read-only fingerprints, independent
 * cross-vendor review against {@code prior_writers}, citation verification, evidence ledger and
 * a durable human decision bound to the candidate tree.</p>
 */
public final class JudgeCommand {

    public static final int MAX_DERIVED_GOAL_CHARS = 1200;

    static final Set<String> VALUE_FLAGS = Set.of(
            "--project", "--writer", "--prior-writer", "--goal", "--goal-file",
            "--scope", "--checks", "--risk", "--base-ref", "--run-id", "--save-task",
            "--max-role-runs", "--max-cost-usd", "--manual-check",
            "--reviewers", "--use", "--model", "--effort", "--host", "--wait-for-gate");

    static final Set<String> SWITCH_FLAGS = Set.of(
            "--gates-only", "--from-gsd", "--goal-from-git", "--dry-run",
            "--quiet", "--watch", "--no-orca-gate", "--no-workspace-status", "--no-decision-page");

    private static final List<String> KNOWN_WRITERS = List.of("human", "claude", "codex", "google", "grok",
            "deepseek", "glm", "minimax", "qwen", "llama", "mistral");

    @FunctionalInterface
    public interface LoopFactory {
        TaskLoop create(ProcessRunner processes, Progress progress, Workspace workspace,
                        boolean orcaGate, RunOverride override, TaskRouting routing,
                        RunReadiness readiness, Path watchNarration);
    }

    public record Options(
            Path project,
            String goal,
            Path goalFile,
            boolean fromGsd,
            boolean goalFromGit,
            List<String> writers,
            String scope,
            String checks,
            String risk,
            String baseRef,
            String runId,
            String saveTaskId,
            boolean gatesOnly,
            boolean dryRun,
            Long maxRoleRuns,
            Double maxCostUsd,
            List<String> manualVerification) {

        public Options {
            project = project == null ? Path.of(".").toAbsolutePath().normalize()
                    : project.toAbsolutePath().normalize();
            writers = writers == null ? List.of() : List.copyOf(writers);
            manualVerification = manualVerification == null ? List.of() : List.copyOf(manualVerification);
            if (risk != null && !ProjectConfig.RISK_LEVELS.contains(risk)) {
                throw new IllegalArgumentException("--risk must be one of " + new TreeSet<>(ProjectConfig.RISK_LEVELS));
            }
            if (baseRef != null && !RepoPath.isSafeRef(baseRef)) {
                throw new IllegalArgumentException("--base-ref is not a safe git revision name: " + baseRef);
            }
            if (runId != null && !runId.matches("[A-Za-z0-9._-]{1,120}")) {
                throw new IllegalArgumentException("--run-id must match [A-Za-z0-9._-]{1,120}, got '" + runId + "'");
            }
            if (saveTaskId != null && !RepoPath.isSlug(saveTaskId)) {
                throw new IllegalArgumentException("--save-task must be a lowercase slug of at most 80 characters, got '"
                        + saveTaskId + "'");
            }
            if (maxRoleRuns != null && (maxRoleRuns < 1 || maxRoleRuns > 50)) {
                throw new IllegalArgumentException("--max-role-runs must be 1..50");
            }
            if (maxCostUsd != null && (!Double.isFinite(maxCostUsd) || maxCostUsd < 0 || maxCostUsd > 10000)) {
                throw new IllegalArgumentException("--max-cost-usd must be 0..10000");
            }
            int explicitSources = (goal != null ? 1 : 0) + (goalFile != null ? 1 : 0) + (fromGsd ? 1 : 0) + (goalFromGit ? 1 : 0);
            if (explicitSources > 1) {
                throw new IllegalArgumentException("choose at most one of goal text, --goal-file, "
                        + "--from-gsd and --goal-from-git");
            }
            if (gatesOnly && saveTaskId != null) {
                throw new IllegalArgumentException("--save-task cannot be combined with --gates-only");
            }
        }
    }

    public record Outcome(
            boolean ok,
            String code,
            Path root,
            String runId,
            Path contractFile,
            Map<String, Object> report,
            Map<String, Object> summaryReport) {}

    private record ResolvedGoal(String text, String source, String reference) {}

    private final ProcessRunner processes;
    private final Progress progress;
    private final Workspace.Source board;
    private final boolean watch;
    private final boolean orcaGate;
    private final RunOverride override;
    private RunReadiness readiness;
    private TaskRouting taskRouting;
    private LoopFactory loopFactory = JudgeCommand::defaultLoop;

    public JudgeCommand(ProcessRunner processes) {
        this(processes, Progress.SILENT, Workspace.Source.NONE, false, false, RunOverride.NONE);
    }

    public JudgeCommand(ProcessRunner processes, Progress progress) {
        this(processes, progress, Workspace.Source.NONE, false, false, RunOverride.NONE);
    }

    private JudgeCommand(ProcessRunner processes, Progress progress, Workspace.Source board,
                         boolean watch, boolean orcaGate, RunOverride override) {
        this.processes = processes;
        this.progress = progress == null ? Progress.SILENT : progress;
        this.board = board == null ? Workspace.Source.NONE : board;
        this.watch = watch;
        this.orcaGate = orcaGate;
        this.override = override == null ? RunOverride.NONE : override;
    }

    public JudgeCommand withTaskRouting(TaskRouting next) {
        this.taskRouting = next;
        return this;
    }

    public JudgeCommand withReadiness(RunReadiness next) {
        this.readiness = next;
        return this;
    }

    public JudgeCommand withLoopFactory(LoopFactory next) {
        this.loopFactory = next == null ? JudgeCommand::defaultLoop : next;
        return this;
    }

    public JudgeCommand withOrcaGate(boolean publish) {
        return copyState(new JudgeCommand(processes, progress, board, watch, publish, override));
    }

    public JudgeCommand withOverride(RunOverride next) {
        return copyState(new JudgeCommand(processes, progress, board, watch, orcaGate, next));
    }

    public JudgeCommand withWorkspace(Workspace.Source source, boolean watch) {
        return copyState(new JudgeCommand(processes, progress, source, watch, orcaGate, override));
    }

    private JudgeCommand copyState(JudgeCommand copy) {
        copy.readiness = this.readiness;
        copy.taskRouting = this.taskRouting;
        copy.loopFactory = this.loopFactory;
        return copy;
    }

    private static TaskLoop defaultLoop(ProcessRunner processes, Progress progress, Workspace workspace,
                                        boolean orcaGate, RunOverride override, TaskRouting routing,
                                        RunReadiness readiness, Path watchNarration) {
        TaskLoop loop = new TaskLoop(processes)
                .withProgress(progress)
                .withWorkspace(workspace)
                .withOrcaGate(orcaGate)
                .withOverride(override)
                .withWatch(watchNarration);
        if (routing != null) loop = loop.withTaskRouting(routing);
        if (readiness != null) loop = loop.withReadiness(readiness);
        return loop;
    }

    public static Options parse(String[] args) {
        List<String> positional = new ArrayList<>();
        Set<String> writers = new LinkedHashSet<>();
        List<String> manualChecks = new ArrayList<>();
        String project = ".";
        String goalFlag = null;
        String goalFile = null;
        boolean fromGsd = false;
        boolean goalFromGit = false;
        String scope = null;
        String checks = null;
        String risk = null;
        String baseRef = null;
        String runId = null;
        String saveTask = null;
        boolean gatesOnly = false;
        boolean dryRun = false;
        Long maxRoleRuns = null;
        Double maxCostUsd = null;

        for (int index = 1; index < args.length; index++) {
            String arg = args[index];
            if (arg.startsWith("--")) {
                if (SWITCH_FLAGS.contains(arg)) {
                    switch (arg) {
                        case "--gates-only" -> gatesOnly = true;
                        case "--from-gsd" -> fromGsd = true;
                        case "--goal-from-git" -> goalFromGit = true;
                        case "--dry-run" -> dryRun = true;
                        default -> { /* handled by CLI wrapper */ }
                    }
                    continue;
                }
                if (!VALUE_FLAGS.contains(arg)) {
                    throw new IllegalArgumentException("judge does not know " + arg + ". Flags that take "
                            + "a value: " + new TreeSet<>(VALUE_FLAGS) + "; switches: "
                            + new TreeSet<>(SWITCH_FLAGS));
                }
                if (index + 1 >= args.length) {
                    throw new IllegalArgumentException(arg + " requires a value");
                }
                String value = args[++index];
                // `--writer --dry-run` used to name a vendor "--dry-run" and start a paid run.
                if (VALUE_FLAGS.contains(value) || SWITCH_FLAGS.contains(value)) {
                    throw new IllegalArgumentException(arg + " requires a value, but the next argument is the option "
                            + value);
                }
                switch (arg) {
                    case "--project" -> project = value;
                    case "--writer", "--prior-writer" -> addWriters(writers, value);
                    case "--goal" -> goalFlag = value;
                    case "--goal-file" -> goalFile = value;
                    case "--scope" -> scope = value;
                    case "--checks" -> checks = value;
                    case "--risk" -> risk = value;
                    case "--base-ref" -> baseRef = value;
                    case "--run-id" -> runId = value;
                    case "--save-task" -> saveTask = value;
                    case "--max-role-runs" -> maxRoleRuns = parseLong(arg, value);
                    case "--max-cost-usd" -> maxCostUsd = parseDouble(arg, value);
                    case "--manual-check" -> {
                        if (!value.isBlank()) manualChecks.add(value.strip());
                    }
                    default -> { /* handled by RunOverride / RunCommand / JudgeCli */ }
                }
                continue;
            }
            positional.add(arg);
        }

        if (goalFlag != null && !positional.isEmpty()) {
            throw new IllegalArgumentException("the goal was given twice: --goal \"" + goalFlag
                    + "\" and the text \"" + String.join(" ", positional) + "\"; quote the whole goal once");
        }
        String goal = goalFlag != null ? goalFlag.strip()
                : positional.isEmpty() ? null : String.join(" ", positional).strip();
        if (goal != null && goal.isBlank()) goal = null;
        return new Options(
                Path.of(project).toAbsolutePath().normalize(),
                goal,
                goalFile == null ? null : Path.of(goalFile),
                fromGsd,
                goalFromGit,
                List.copyOf(writers),
                scope,
                checks,
                risk,
                baseRef,
                runId,
                saveTask,
                gatesOnly,
                dryRun,
                maxRoleRuns,
                maxCostUsd,
                manualChecks);
    }

    private static void addWriters(Set<String> into, String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("--writer requires a non-empty vendor name (e.g. claude, codex, grok)");
        }
        for (String piece : raw.split(",")) {
            String trimmed = piece.strip().toLowerCase(Locale.ROOT);
            if (!trimmed.isEmpty()) into.add(trimmed);
        }
        if (into.isEmpty()) {
            throw new IllegalArgumentException("--writer requires a non-empty vendor name (e.g. claude, codex, grok)");
        }
    }

    private static Long parseLong(String flag, String raw) {
        try {
            return Long.valueOf(raw.strip());
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException(flag + " must be an integer, got '" + raw + "'");
        }
    }

    private static Double parseDouble(String flag, String raw) {
        try {
            return Double.valueOf(raw.strip());
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException(flag + " must be a number, got '" + raw + "'");
        }
    }

    public Outcome run(Options options, UserConfig user) throws Exception {
        String runId = options.runId() != null ? options.runId() : defaultRunId();

        if (options.goal() != null && DoArguments.looksMangled(options.goal())) {
            return fail("goal_mangled_by_console_encoding", options.project(), runId,
                    "the goal arrived as \"" + options.goal() + "\". This JVM decodes command-line "
                            + "arguments with sun.jnu.encoding=" + System.getProperty("sun.jnu.encoding")
                            + ", which turns non-Latin text into '?' before main() is entered. "
                            + "Write the goal to a UTF-8 file and pass --goal-file <path>.");
        }

        ConfigLoader loader = new ConfigLoader();
        var located = loader.locateProjectRoot(options.project());
        if (located.isEmpty()) {
            return fail("project_not_initialized", options.project(), runId,
                    "no .oseer/project.yaml found from " + options.project()
                            + " — oseer judge never writes project contracts silently; run 'oseer init' "
                            + "and review .oseer/project.yaml first");
        }
        Path root = located.get();
        Path projectFile = root.resolve(".oseer/project.yaml");
        ProjectConfig project = ProjectConfig.parse(
                Files.readString(projectFile, StandardCharsets.UTF_8), projectFile.toString());

        String scope = options.scope();
        if (scope == null) {
            if (project.scopes().size() == 1) {
                scope = project.scopes().keySet().iterator().next();
            } else {
                return fail("scope_required", root, runId,
                        "project has multiple scopes " + project.scopes().keySet()
                                + "; pass --scope <name> rather than guessing a blast radius");
            }
        }
        if (!project.scopes().containsKey(scope)) {
            return fail("scope_unknown", root, runId,
                    "scope '" + scope + "' is not defined. Available: " + project.scopes().keySet());
        }

        String checks = options.checks() != null ? options.checks() : project.defaultChecks();
        if (checks != null && !project.checks().containsKey(checks)) {
            return fail("checks_unknown", root, runId,
                    "checks '" + checks + "' is not defined. Available: " + project.checks().keySet());
        }

        if (!options.gatesOnly() && options.writers().isEmpty()) {
            return fail("writer_required", root, runId,
                    "oseer judge requires --writer <vendor> (for example --writer claude or --writer codex) "
                            + "so independent review enforces exclusion of whoever wrote the branch; "
                            + "pass --gates-only to run mechanical gates without an AI reviewer");
        }

        List<String> writers = new ArrayList<>();
        for (String named : options.gatesOnly() ? List.<String>of() : options.writers()) {
            String developer = writerDeveloper(named, user);
            if (developer == null) {
                return fail("writer_unknown", root, runId,
                        "--writer " + named + " names no model developer Overseer can compare a reviewer with, "
                                + "so a reviewer from that same vendor would be called independent. Use one of "
                                + new TreeSet<>(KNOWN_WRITERS) + ", a model id such as glm-5 or claude-opus-5, "
                                + "or the vendor of a configured profile");
            }
            if (!writers.contains(developer)) writers.add(developer);
        }

        String effectiveBaseRef = options.baseRef() != null ? options.baseRef() : project.baseRef();
        ResolvedGoal goal;
        try {
            goal = resolveGoal(options, root, effectiveBaseRef);
        } catch (GoalResolutionException problem) {
            return fail(problem.code, root, runId, problem.getMessage());
        }

        String risk = options.risk() != null ? options.risk()
                : options.gatesOnly() || "high".equals(project.defaultRisk()) ? project.defaultRisk() : "medium";
        String taskId = options.saveTaskId() != null ? options.saveTaskId() : judgeTaskId(goal.text(), options.gatesOnly());
        String yaml = buildContractYaml(taskId, goal.text(), risk, scope, checks,
                options.baseRef(), writers, options.gatesOnly(),
                options.maxRoleRuns(), options.maxCostUsd(), options.manualVerification());

        Path contractFile = options.saveTaskId() != null
                ? root.resolve(".oseer/tasks").resolve(taskId + ".yaml")
                : ContractRef.judgeFile(root, runId);
        // Before the contract is written: a reused id would replace the terms an earlier run's
        // verdicts were reached under. The ledger's own reservation still decides a race.
        if (!options.gatesOnly() && (Files.exists(ContractRef.judgeFile(root, runId))
                || Files.exists(root.resolve(".oseer/runs").resolve(runId)))) {
            return fail("run_id_exists", root, runId,
                    "run " + runId + " already has evidence here; choose another --run-id");
        }

        TaskSpec spec = TaskSpec.parse(yaml, contractFile.toString());
        TaskSpec.ResolvedTask resolved = spec.resolve(project, contractFile.toString());
        ConfigLoader.Loaded loaded = new ConfigLoader.Loaded(root, projectFile, contractFile, project, spec, resolved);

        if (options.saveTaskId() != null) {
            if (Files.isRegularFile(contractFile)) {
                String existing = Files.readString(contractFile, StandardCharsets.UTF_8);
                if (!existing.equals(yaml)) {
                    return fail("task_conflict", root, runId,
                            "task '" + taskId + "' already exists at " + contractFile
                                    + " with different content; choose another --save-task id or run that task directly");
                }
            } else if (!options.dryRun()) {
                Files.createDirectories(contractFile.getParent());
                ModelCheck.atomicWrite(contractFile, yaml);
            }
        }

        if (options.gatesOnly()) {
            return runGatesOnly(loaded, user, options, runId, scope, effectiveBaseRef, goal);
        }

        Path writtenContract = null;
        if (!options.dryRun()) {
            if (options.saveTaskId() == null) {
                RunsExclusion.ensure(root);
                Files.createDirectories(contractFile.getParent());
                ModelCheck.atomicWrite(contractFile, yaml);
            }
            writtenContract = contractFile;
        }

        Path narrationPath = root.resolve(".oseer/runs").resolve(runId).resolve("narration.log");
        Progress combinedProgress = options.dryRun() ? progress
                : Progress.tee(progress, Progress.toFile(narrationPath));
        Workspace card = board.at(root);
        TaskLoop loop = loopFactory.create(
                processes,
                combinedProgress,
                card,
                !options.dryRun() && orcaGate,
                override,
                taskRouting,
                readiness,
                watch && !options.dryRun() ? narrationPath : null);

        TaskLoop.Outcome outcome;
        try {
            outcome = loop.run(loaded, user, runId, options.dryRun());
        } catch (Exception refused) {
            // Refused before the run existed (another run holds this worktree): no record to
            // explain the contract, and the id stays free for the retry.
            if (writtenContract != null && options.saveTaskId() == null
                    && !Files.exists(root.resolve(".oseer/runs").resolve(runId).resolve("task-run.json"))) {
                Files.deleteIfExists(writtenContract);
            }
            throw refused;
        }
        Map<String, Object> summary = outcome.summaryReport();
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("ok", outcome.ok());
        report.put("code", outcome.reason());
        report.put("reason", outcome.reason());
        report.put("next_action", outcome.nextAction());
        report.put("mode", "judge");
        report.put("run_id", runId);
        report.put("task_id", taskId);
        report.put("worktree", root.toString());
        report.put("isolated", false);
        report.put("scope", scope);
        report.put("base_ref", effectiveBaseRef);
        report.put("prior_writers", writers);
        report.put("goal_source", goal.source());
        if (goal.reference() != null) report.put("goal_ref", goal.reference());
        if (writtenContract != null) {
            report.put("contract_path", root.relativize(writtenContract).toString().replace('\\', '/'));
        }
        report.put("summary", String.valueOf(outcome.summary()));
        for (String field : List.of("steps", "decision_path", "decision_state", "decision_kind",
                "decision_reason", "decision_options", "decision_updated_at", "failover_pending")) {
            report.put(field, summary.get(field));
        }
        for (String field : List.of("corpus_status", "corpus_undelivered", "corpus_reason", "tree_safe_to_delete",
                "would_stop", "cast", "skipped_stages", "resolution", "routing_warning", "budget_plan",
                "objecting_stages")) {
            Object value = summary.get(field);
            if (value != null) report.put(field, value);
        }
        return new Outcome(outcome.ok(), outcome.reason(), root, runId, writtenContract, report, summary);
    }

    private Outcome runGatesOnly(ConfigLoader.Loaded loaded, UserConfig user, Options options,
                                 String runId, String scope, String baseRef, ResolvedGoal goal)
            throws Exception {
        Path root = loaded.root();
        TaskSpec.ResolvedTask task = loaded.resolved();
        if (options.dryRun()) {
            Map<String, Object> report = new LinkedHashMap<>();
            report.put("ok", true);
            report.put("code", "dry_run");
            report.put("reason", "dry_run");
            report.put("mode", "judge_gates_only");
            report.put("dry_run", true);
            report.put("run_id", runId);
            report.put("task_id", task.id());
            report.put("project", loaded.project().project());
            report.put("worktree", root.toString());
            report.put("isolated", false);
            report.put("scope", scope);
            report.put("scope_paths", task.scopePaths());
            report.put("base_ref", baseRef);
            report.put("baseline_commands", task.baselineCommands());
            report.put("acceptance_commands", task.acceptanceCommands());
            report.put("goal_source", goal.source());
            if (goal.reference() != null) report.put("goal_ref", goal.reference());
            return new Outcome(true, "dry_run", root, runId, null, report, report);
        }

        // Only a reserved run did this, so gates alone left `?? .oseer/runs/` in git status.
        RunsExclusion.ensure(root);
        GateRunner.Outcome gate;
        try (var lease = WorktreeLease.acquire(root, runId)) {
            gate = new GateRunner(processes).withHome(user.home()).run(loaded, runId);
        }
        EvidenceLedger ledger = new EvidenceLedger(root, runId, user.home());
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("ok", gate.ok());
        report.put("code", gate.code());
        report.put("reason", gate.code());
        report.put("mode", "judge_gates_only");
        report.put("run_id", runId);
        report.put("task_id", task.id());
        report.put("worktree", root.toString());
        report.put("isolated", false);
        report.put("scope", scope);
        report.put("base_ref", baseRef);
        report.put("goal_source", goal.source());
        if (goal.reference() != null) report.put("goal_ref", goal.reference());
        report.put("report", gate.report().toString());
        ledger.recordCorpusVisibility(report);
        return new Outcome(gate.ok(), gate.code(), root, runId, null, report, gate.data());
    }

    private ResolvedGoal resolveGoal(Options options, Path root, String baseRef)
            throws IOException, InterruptedException, GoalResolutionException {
        if (options.goalFile() != null) {
            Path path = options.goalFile();
            if (!path.isAbsolute()) path = options.project().resolve(path).normalize();
            String text;
            try {
                text = DoArguments.withoutBom(Files.readString(path, StandardCharsets.UTF_8)).strip();
            } catch (IOException unreadable) {
                throw new GoalResolutionException("goal_file_unreadable",
                        "--goal-file " + options.goalFile() + " could not be read: " + unreadable.getMessage());
            }
            if (text.isEmpty()) {
                throw new GoalResolutionException("goal_file_empty",
                        "--goal-file " + options.goalFile() + " is empty");
            }
            return new ResolvedGoal(text, "goal_file", options.goalFile().toString().replace('\\', '/'));
        }

        if (options.fromGsd()) {
            return readGsdGoal(root);
        }

        if (options.goalFromGit()) {
            return readGitGoal(root, baseRef);
        }

        if (options.goal() != null && !options.goal().isBlank()) {
            return new ResolvedGoal(options.goal().strip(), "cli", null);
        }

        if (options.gatesOnly()) {
            return new ResolvedGoal("Run deterministic machine gates on current checkout", "default_gates_only", null);
        }

        throw new GoalResolutionException("goal_required",
                "oseer judge needs a goal to tell independent reviewers what the change should accomplish. "
                        + "Pass positional text (\"Add dark mode toggle\"), --goal-file <path>, --from-gsd "
                        + "(reads .planning/STATE.md), or --goal-from-git (reads commit subjects since base_ref).");
    }

    private ResolvedGoal readGsdGoal(Path root) throws IOException, GoalResolutionException {
        Path state = root.resolve(".planning/STATE.md");
        if (!Files.isRegularFile(state)) {
            throw new GoalResolutionException("gsd_state_missing",
                    "--from-gsd expected .planning/STATE.md under " + root
                            + ", but it does not exist; pass an explicit goal or --goal-from-git");
        }
        String stateText = withoutFrontMatter(
                DoArguments.withoutBom(Files.readString(state, StandardCharsets.UTF_8)).strip());
        if (stateText.isEmpty()) {
            throw new GoalResolutionException("gsd_state_missing",
                    ".planning/STATE.md says nothing outside its metadata; write current phase state or pass an explicit goal");
        }
        String summary = compactMarkdown(stateText, MAX_DERIVED_GOAL_CHARS);
        if (summary.isEmpty()) {
            throw new GoalResolutionException("gsd_state_missing",
                    ".planning/STATE.md contains no readable text");
        }
        return new ResolvedGoal("GSD state: " + summary, "gsd", ".planning/STATE.md");
    }

    private ResolvedGoal readGitGoal(Path root, String baseRef)
            throws IOException, InterruptedException, GoalResolutionException {
        GitRepository git = new GitRepository(root, processes);
        String mergeBase;
        try {
            mergeBase = git.mergeBase(baseRef);
        } catch (Exception unresolvable) {
            throw new GoalResolutionException("git_goal_unavailable",
                    "--goal-from-git could not resolve merge-base against " + baseRef + ": "
                            + unresolvable.getMessage());
        }
        ProcessRunner.Result range = processes.run(
                List.of("git", "log", "--reverse", "--no-merges", "--format=%s", mergeBase + "..HEAD"),
                root, Duration.ofSeconds(15), ProcessRunner.DEFAULT_CAPTURE_BYTES, null);
        String subjects = range.ok() ? cleanLines(range.stdout()) : "";
        String reference = mergeBase + "..HEAD";
        if (subjects.isEmpty()) {
            // HEAD here is the base's own last commit. Handing its subject over told the
            // reviewer that uncommitted work was meant to do something unrelated.
            throw new GoalResolutionException("git_goal_unavailable",
                    "--goal-from-git found no commits since " + baseRef + " to describe this change"
                            + (range.ok() ? "" : " (git log failed)")
                            + "; commit the work first or pass an explicit goal");
        }
        return new ResolvedGoal("Branch commits (" + reference + "): " + clip(subjects, MAX_DERIVED_GOAL_CHARS),
                "git", reference);
    }

    /** GSD opens STATE.md with a YAML metadata block; counters are not intent. */
    static String withoutFrontMatter(String text) {
        List<String> lines = text.lines().toList();
        if (lines.isEmpty() || !lines.get(0).strip().equals("---")) return text;
        for (int index = 1; index < lines.size(); index++) {
            if (lines.get(index).strip().equals("---")) {
                return String.join("\n", lines.subList(index + 1, lines.size())).strip();
            }
        }
        return text;
    }

    /**
     * The developer {@code named} stands for, or null when it stands for none. Independence is a
     * comparison of vendor names, so a typo or an unlisted alias ({@code glm}, {@code gpt})
     * matched no reviewer and excluded nobody.
     */
    static String writerDeveloper(String named, UserConfig user) {
        if (ModelDeveloper.known(named) != null) return named;
        if (named.equals("human")) return named;
        if (named.equals("gpt")) return "openai";
        String developer = ModelDeveloper.of(named);
        if (developer != null) return developer;
        if (ModelDeveloper.isUnprovenDeveloper(named)) return null;
        for (Profile profile : user.profiles().values()) {
            if (named.equalsIgnoreCase(profile.independenceVendor())) return named;
        }
        return null;
    }

    static String compactMarkdown(String text, int maxChars) {
        List<String> lines = new ArrayList<>();
        for (String line : text.split("\\R")) {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.equals("---")) continue;
            lines.add(trimmed);
            if (String.join(" | ", lines).length() >= maxChars) break;
        }
        return clip(String.join(" | ", lines), maxChars);
    }

    private static String cleanLines(String stdout) {
        List<String> lines = new ArrayList<>();
        for (String line : stdout.split("\\R")) {
            String trimmed = line.strip();
            if (!trimmed.isEmpty()) lines.add(trimmed);
        }
        return String.join("; ", lines);
    }

    private static String clip(String text, int maxChars) {
        if (text.length() <= maxChars) return text;
        return text.substring(0, Math.max(0, maxChars - 3)).stripTrailing() + "...";
    }

    private static String judgeTaskId(String goal, boolean gatesOnly) {
        String prefix = gatesOnly ? "judge-gates-" : "judge-";
        String slug = TaskDraft.slug(goal);
        String combined = prefix + slug;
        if (combined.length() > 80) combined = combined.substring(0, 80);
        while (combined.endsWith("-")) combined = combined.substring(0, combined.length() - 1);
        return RepoPath.isSlug(combined) ? combined : (gatesOnly ? "judge-gates" : "judge-review");
    }

    static String buildContractYaml(
            String taskId, String goal, String risk, String scope, String checks,
            String baseRef, List<String> writers, boolean gatesOnly,
            Long maxRoleRuns, Double maxCostUsd, List<String> manualVerification) {
        StringBuilder yaml = new StringBuilder();
        yaml.append("version: 1\n");
        yaml.append("id: ").append(taskId).append('\n');
        yaml.append("goal: ").append(TaskDraft.quote(goal)).append('\n');
        if (!gatesOnly) {
            yaml.append("mode: review\n");
        }
        yaml.append("non_goals:\n");
        yaml.append("  - \"Do not modify repository files or .oseer contract files during review\"\n");
        yaml.append("risk: ").append(risk).append('\n');
        yaml.append("scope: ").append(scope).append('\n');
        if (checks != null && !checks.isBlank()) {
            yaml.append("checks: ").append(checks).append('\n');
        }
        if (baseRef != null && !baseRef.isBlank()) {
            yaml.append("base_ref: ").append(TaskDraft.quote(baseRef)).append('\n');
        }
        if (!gatesOnly && !writers.isEmpty()) {
            yaml.append("prior_writers:\n");
            for (String writer : writers) {
                yaml.append("  - ").append(TaskDraft.quote(writer)).append('\n');
            }
        }
        if (!manualVerification.isEmpty()) {
            yaml.append("manual_verification:\n");
            for (String item : manualVerification) {
                yaml.append("  - ").append(TaskDraft.quote(item)).append('\n');
            }
        }
        yaml.append("authority:\n");
        yaml.append("  workspace_write: false\n");
        yaml.append("  network: false\n");
        yaml.append("  land: false\n");
        yaml.append("visual_qa:\n");
        yaml.append("  required: false\n");
        yaml.append("  scenarios: []\n");
        if (maxRoleRuns != null || maxCostUsd != null) {
            yaml.append("budgets:\n");
            if (maxRoleRuns != null) yaml.append("  max_role_runs: ").append(maxRoleRuns).append('\n');
            if (maxCostUsd != null) yaml.append("  max_cost_usd: ").append(maxCostUsd).append('\n');
        }
        return yaml.toString();
    }

    private static Outcome fail(String code, Path root, String runId, String message) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("ok", false);
        report.put("code", code);
        report.put("reason", code);
        report.put("mode", "judge");
        report.put("run_id", runId);
        report.put("worktree", root.toString());
        report.put("message", message);
        return new Outcome(false, code, root, runId, null, report, report);
    }

    private static String defaultRunId() {
        return "judge-" + Long.toUnsignedString(System.currentTimeMillis(), 36)
                + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    @SuppressWarnings("serial")
    private static final class GoalResolutionException extends Exception {
        final String code;

        GoalResolutionException(String code, String message) {
            super(message);
            this.code = code;
        }
    }
}
