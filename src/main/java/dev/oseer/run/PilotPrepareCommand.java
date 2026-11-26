package dev.oseer.run;

import dev.oseer.config.ConfigException;
import dev.oseer.config.ConfigLoader;
import dev.oseer.config.PilotPrepareSpec;
import dev.oseer.config.Policy;
import dev.oseer.config.Profile;
import dev.oseer.config.RepoPath;
import dev.oseer.config.TaskSpec;
import dev.oseer.config.UserConfig;
import dev.oseer.config.Workflow;
import dev.oseer.core.OseerLog;
import dev.oseer.core.Platform;
import dev.oseer.core.Preconditions;
import dev.oseer.json.Json;
import dev.oseer.process.ProcessRunner;
import dev.oseer.role.RoleResolver;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * {@code oseer pilot prepare --spec FILE --output DIR}
 *
 * <p>Turns an explicit operator spec into a reviewable, self-contained pilot bundle.
 * Delegates safe file copying/YAML generation/hashing to {@link PilotBundleWriter} and
 * report/runbook/observation rendering to {@link PilotRunbookRenderer}.
 */
public final class PilotPrepareCommand {

    private static final OseerLog LOG = OseerLog.of(PilotPrepareCommand.class);

    public static final String PREPARED_CODE = "prepared";
    public static final String OUTPUT_EXISTS = "output_exists";
    public static final String INVALID_SPEC = "invalid_spec";
    public static final String PREPARE_REFUSED = "prepare_refused";
    public static final String USAGE = "usage";

    private static final Duration GIT_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration WHICH_TIMEOUT = Duration.ofSeconds(10);
    private static final int PUBLISH_ATTEMPTS = 40;
    private static final Duration PUBLISH_PAUSE = Duration.ofMillis(50);

    public record Options(Path spec, Path output) {}

    public record Outcome(boolean ok, String code, Map<String, Object> report) {
        public int exitCode() { return ok ? 0 : 1; }
    }

    @FunctionalInterface
    public interface Rename {
        void move(Path from, Path to) throws IOException;
    }

    record Generated(ConfigLoader.Loaded loaded, UserConfig user, Profile writer,
                     Profile reviewer, CallPlan plan, int requiredCalls,
                     String targetRevision, String oseerRevision) {}

    private final ProcessRunner processes;
    private final boolean windowsExecutableLookup;

    public PilotPrepareCommand() { this(new ProcessRunner(), windowsOs()); }

    public PilotPrepareCommand(ProcessRunner processes) { this(processes, windowsOs()); }

    public PilotPrepareCommand(ProcessRunner processes, boolean windowsExecutableLookup) {
        this.processes = Preconditions.requireNonNull(processes, "processes");
        this.windowsExecutableLookup = windowsExecutableLookup;
    }

    static boolean windowsOs() {
        return Platform.isWindows();
    }

    public Outcome run(String[] args) {
        try {
            return run(parse(args));
        } catch (IllegalArgumentException usage) {
            return fail(USAGE, List.of(usage.getMessage()), Map.of(
                    "next", "oseer pilot prepare --spec <json-file> --output <new-directory>"));
        }
    }

    public static Options parse(String[] args) {
        if (args.length < 2 || !"prepare".equals(args[1])) {
            throw new IllegalArgumentException(
                    "unknown pilot subcommand; use `oseer pilot prepare --spec FILE --output DIR`");
        }
        String spec = null;
        String output = null;
        for (int index = 2; index < args.length; index++) {
            String arg = args[index];
            switch (arg) {
                case "--spec" -> spec = needValue(args, ++index, "--spec");
                case "--output" -> output = needValue(args, ++index, "--output");
                default -> throw new IllegalArgumentException("pilot prepare: unknown argument '" + arg + "'");
            }
        }
        if (spec == null || spec.isBlank()) {
            throw new IllegalArgumentException("pilot prepare requires --spec <json-file>");
        }
        if (output == null || output.isBlank()) {
            throw new IllegalArgumentException("pilot prepare requires --output <new-directory>");
        }
        return new Options(Path.of(spec).toAbsolutePath().normalize(),
                Path.of(output).toAbsolutePath().normalize());
    }

    public Outcome run(Options options) {
        if (Files.exists(options.output())) {
            return fail(OUTPUT_EXISTS, List.of(
                    "output '" + options.output() + "' already exists; this command never overwrites "
                            + "or reuses a bundle. Choose a new directory"),
                    Map.of("output", options.output().toString(), "preserved", true));
        }
        if (!Files.isRegularFile(options.spec())) {
            return fail(INVALID_SPEC, List.of("spec file not found: " + options.spec()),
                    Map.of("spec", options.spec().toString()));
        }

        PilotPrepareSpec spec;
        try {
            spec = PilotPrepareSpec.parse(Files.readString(options.spec(), StandardCharsets.UTF_8),
                    options.spec().toString());
        } catch (ConfigException | Json.JsonException invalid) {
            return fail(INVALID_SPEC, issuesOf(invalid), Map.of("spec", options.spec().toString()));
        } catch (IOException unreadable) {
            return fail(INVALID_SPEC, List.of("cannot read spec: " + unreadable.getMessage()),
                    Map.of("spec", options.spec().toString()));
        }

        ConfigException.Collector issues = new ConfigException.Collector(options.spec().toString());
        List<String> unresolved = new ArrayList<>();
        Set<String> copiedResources = new LinkedHashSet<>();

        if (!Files.isDirectory(spec.targetRoot())) {
            issues.add("target.root is not an existing directory: " + spec.targetRoot()
                    + ". This command reads it for provenance only and will not create it");
        }
        if (!Files.isDirectory(spec.sourceHome())) {
            issues.add("profiles.source_home is not an existing directory: " + spec.sourceHome());
        }
        UserConfig source = null;
        Profile implementer = null;
        Profile reviewer = null;
        if (Files.isDirectory(spec.sourceHome())) {
            try {
                source = UserConfig.load(spec.sourceHome());
            } catch (IOException load) {
                issues.add("cannot load profiles.source_home: " + load.getMessage());
            }
        }
        if (source != null) {
            implementer = source.profiles().get(spec.implementerProfile());
            reviewer = source.profiles().get(spec.reviewerProfile());
            if (implementer == null) {
                issues.add("implementer profile '" + spec.implementerProfile()
                        + "' was not found in " + spec.sourceHome() + "/profiles. Known: "
                        + source.profiles().keySet());
            } else {
                checkWriter(issues, implementer);
            }
            if (reviewer == null) {
                issues.add("reviewer profile '" + spec.reviewerProfile()
                        + "' was not found in " + spec.sourceHome() + "/profiles. Known: "
                        + source.profiles().keySet());
            } else {
                checkReviewer(issues, reviewer);
            }
            if (implementer != null && reviewer != null
                    && implementer.vendor().equals(reviewer.vendor())) {
                issues.add("reviewer vendor '" + reviewer.vendor()
                        + "' matches the implementer; require_independent_vendor cannot be satisfied");
            }
        }

        Path policyTemplate = locateShipped("examples/pilot/policy.yaml");
        if (policyTemplate == null) {
            issues.add("cannot locate the shipped examples/pilot/policy.yaml; run from an Overseer "
                    + "checkout or set OSEER_HOME");
        }
        if (issues.hasIssues()) {
            return fail(PREPARE_REFUSED, issues.issues(), Map.of(
                    "spec", options.spec().toString(), "output", options.output().toString()));
        }

        Path parent = options.output().getParent();
        if (parent == null) parent = Path.of(".").toAbsolutePath().normalize();
        try {
            Files.createDirectories(parent);
        } catch (IOException mkdir) {
            return fail(PREPARE_REFUSED, List.of("cannot create output parent: " + mkdir.getMessage()),
                    Map.of("output", options.output().toString()));
        }

        Path staging = parent.resolve(".oseer-pilot-prepare-" + UUID.randomUUID());
        try {
            Files.createDirectories(staging);
            Path configHome = staging.resolve("config");
            Path targetOverseer = staging.resolve("target").resolve(".oseer");
            Files.createDirectories(configHome.resolve("profiles"));
            Files.createDirectories(targetOverseer.resolve("tasks"));

            Files.copy(policyTemplate, configHome.resolve("policy.yaml"));
            PilotBundleWriter.copyProfile(source, implementer, spec.sourceHome(), configHome,
                    PilotPrepareSpec.IMPLEMENTER_BUNDLE_NAME, copiedResources, unresolved, issues);
            PilotBundleWriter.copyProfile(source, reviewer, spec.sourceHome(), configHome,
                    PilotPrepareSpec.REVIEWER_BUNDLE_NAME, copiedResources, unresolved, issues);
            PilotBundleWriter.writeProject(targetOverseer.resolve("project.yaml"), spec);
            PilotBundleWriter.writeTask(targetOverseer.resolve("tasks").resolve(spec.taskId() + ".yaml"), spec);

            if (issues.hasIssues()) {
                return fail(PREPARE_REFUSED, issues.issues(), Map.of(
                        "spec", options.spec().toString(), "output", options.output().toString()));
            }

            Generated generated = validateGenerated(staging, spec, issues, unresolved);
            if (issues.hasIssues() || generated == null) {
                return fail(PREPARE_REFUSED, issues.issues(), Map.of(
                        "spec", options.spec().toString(), "output", options.output().toString()));
            }

            String previewRunId = "pilot-preview-" + LocalDate.now().toString().replace("-", "")
                    + "-" + UUID.randomUUID().toString().substring(0, 8);
            Files.writeString(staging.resolve("RUNBOOK.md"),
                    PilotRunbookRenderer.runbook(options, spec, generated, previewRunId, unresolved),
                    StandardCharsets.UTF_8);
            Files.writeString(staging.resolve("observations.md"),
                    PilotRunbookRenderer.observations(spec, generated),
                    StandardCharsets.UTF_8);
            Map<String, String> fileHashes = PilotBundleWriter.hashTree(staging);
            Map<String, Object> report = PilotRunbookRenderer.buildReport(
                    options, spec, generated, copiedResources, unresolved, fileHashes, previewRunId);
            Files.writeString(staging.resolve("prepare-report.json"), Json.writePretty(report),
                    StandardCharsets.UTF_8);

            if (Files.exists(options.output())) {
                return fail(OUTPUT_EXISTS, List.of(
                        "output '" + options.output() + "' appeared before publish; the existing "
                                + "directory was left unchanged"),
                        Map.of("output", options.output().toString(), "preserved", true));
            }
            try {
                publish(staging, options.output(), Files::move, PUBLISH_ATTEMPTS, PUBLISH_PAUSE);
            } catch (FileAlreadyExistsException raced) {
                return fail(OUTPUT_EXISTS, List.of(
                        "output '" + options.output() + "' appeared before publish; the existing "
                                + "directory was left unchanged"),
                        Map.of("output", options.output().toString(), "preserved", true));
            } catch (IOException move) {
                return fail(PREPARE_REFUSED, List.of("cannot publish bundle: " + move),
                        Map.of("output", options.output().toString()));
            }
            staging = null;
            return new Outcome(true, PREPARED_CODE, report);
        } catch (Exception failure) {
            return fail(PREPARE_REFUSED, List.of(String.valueOf(failure.getMessage())), Map.of(
                    "spec", options.spec().toString(), "output", options.output().toString()));
        } finally {
            if (staging != null) PilotBundleWriter.deleteQuietly(staging);
        }
    }

    public static void publish(Path staging, Path output, Rename rename, int attempts, Duration pause)
            throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                rename.move(staging, output);
                return;
            } catch (AccessDeniedException busy) {
                if (attempt >= attempts || Files.exists(output)) throw busy;
            }
            try {
                Thread.sleep(pause.toMillis());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while publishing " + output, interrupted);
            }
        }
    }

    static boolean presentOnPosixPath(String command) {
        if (command == null || command.isEmpty() || command.indexOf('\0') >= 0) return false;
        if (command.indexOf('/') >= 0) return false;
        String path = System.getenv("PATH");
        if (path == null || path.isBlank()) return false;
        for (String dir : path.split(":", -1)) {
            if (dir.isEmpty()) continue;
            try {
                Path candidate = Path.of(dir).resolve(command);
                if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) return true;
            } catch (RuntimeException ignored) {
                LOG.debug("Ignoring unusable PATH entry while probing " + command + " in " + dir, ignored);
            }
        }
        return false;
    }

    static Path locateShipped(String relative) {
        List<Path> candidates = new ArrayList<>();
        String home = System.getenv("OSEER_HOME");
        if (home != null && !home.isBlank()) candidates.add(Path.of(home).resolve(relative));
        Path cwd = Path.of("").toAbsolutePath().normalize();
        for (Path dir = cwd; dir != null; dir = dir.getParent()) {
            candidates.add(dir.resolve(relative));
        }
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate)) return candidate.toAbsolutePath().normalize();
        }
        return null;
    }

    static Path locateOverseerRoot() {
        Path policy = locateShipped("examples/pilot/policy.yaml");
        if (policy == null) return Path.of("").toAbsolutePath().normalize();
        return policy.getParent().getParent().getParent();
    }

    private Generated validateGenerated(Path staging, PilotPrepareSpec spec,
                                        ConfigException.Collector issues, List<String> unresolved)
            throws Exception {
        Path targetRoot = staging.resolve("target");
        Path configHome = staging.resolve("config");
        ConfigLoader.Loaded loaded;
        try {
            loaded = new ConfigLoader().load(targetRoot, spec.taskId());
        } catch (RuntimeException | IOException invalid) {
            issues.add("generated project/task failed validation: " + invalid.getMessage());
            return null;
        }
        TaskSpec.ResolvedTask resolved = loaded.resolved();
        if (!resolved.baselineCommands().equals(spec.baselineCommands())) {
            issues.add("generated baseline commands " + resolved.baselineCommands()
                    + " do not match the spec " + spec.baselineCommands());
        }
        for (String command : spec.acceptanceCommands()) {
            if (resolved.baselineCommands().contains(command)) {
                issues.add("acceptance command '" + command + "' landed in the green baseline");
            }
            if (!resolved.acceptanceCommands().contains(command)) {
                issues.add("acceptance command '" + command + "' is missing from the generated task");
            }
        }
        UserConfig user;
        try {
            user = UserConfig.load(configHome);
        } catch (IOException load) {
            issues.add("generated config home failed to load: " + load.getMessage());
            return null;
        }
        if (!user.policyPresent() || user.policy() == null) {
            issues.add("generated config home has no loadable policy.yaml");
            return null;
        }
        for (Map.Entry<String, String> problem : user.problems().entrySet()) {
            issues.add("generated " + problem.getKey() + ": " + problem.getValue());
        }
        if (!user.danglingProfileReferences().isEmpty()) {
            issues.add("generated policy references missing profiles: " + user.danglingProfileReferences());
        }
        Policy policy = user.policy();
        if (!"stop".equals(policy.failoverMode())) {
            issues.add("pilot policy must stop on quota exhaustion, got " + policy.failoverMode());
        }
        if (!"full".equals(policy.repairReserve())) {
            issues.add("pilot policy must use budget.repair_reserve: full, got " + policy.repairReserve());
        }
        Policy.RoleSpec writerRole = policy.roles().get("implementer");
        Policy.RoleSpec reviewerRole = policy.roles().get("reviewer");
        if (writerRole == null || writerRole.profiles().size() != 1
                || !PilotPrepareSpec.IMPLEMENTER_BUNDLE_NAME.equals(writerRole.profiles().get(0))) {
            issues.add("pilot policy must use a singleton writer roster of " + PilotPrepareSpec.IMPLEMENTER_BUNDLE_NAME);
        }
        if (reviewerRole == null || !reviewerRole.requireIndependentVendor()) {
            issues.add("pilot policy must require an independent reviewer");
        }
        Profile writer = user.profiles().get(PilotPrepareSpec.IMPLEMENTER_BUNDLE_NAME);
        Profile reader = user.profiles().get(PilotPrepareSpec.REVIEWER_BUNDLE_NAME);
        if (writer == null || reader == null) {
            issues.add("generated config home is missing remapped pilot profiles");
            return null;
        }
        CallPlan plan = new CallPlan(policy.workflow(), stage -> false);
        int requiredCalls = requiredCallBudget(plan, policy.workflow());
        if (spec.maxRoleRuns() < requiredCalls) {
            issues.add("budgets.max_role_runs is " + spec.maxRoleRuns()
                    + " but the three-stage one-repair workflow needs at least " + requiredCalls
                    + " (clean path " + plan.minimumToFinish() + ")");
        }
        try {
            new RoleResolver().resolve("implementer", policy, user.profiles(), null, 0,
                    profile -> executableObserved(profile, unresolved));
            new RoleResolver().resolve("reviewer", policy, user.profiles(), writer.vendor(), 0,
                    profile -> executableObserved(profile, unresolved));
        } catch (RoleResolver.Unresolvable unresolvedRole) {
            issues.add("generated roster cannot fill a required role: " + unresolvedRole.getMessage()
                    + " " + unresolvedRole.rejected());
        }
        if (issues.hasIssues()) return null;
        return new Generated(loaded, user, writer, reader, plan, requiredCalls,
                gitRevision(spec.targetRoot(), spec.base()),
                gitRevision(locateOverseerRoot(), "HEAD"));
    }

    private boolean executableObserved(Profile profile, List<String> unresolved) {
        if ("local".equals(profile.runner()) || "api".equals(profile.runner())) return true;
        String command = "orca".equals(profile.runner()) ? "orca" : profile.command();
        if (command == null || command.isBlank()) {
            unresolved.add("profile " + profile.name() + " has no command to resolve");
            return true;
        }
        if (command.contains("/") || command.contains("\\")) {
            Path path = Path.of(command);
            if (!(Files.isRegularFile(path) || Files.isExecutable(path))) {
                unresolved.add("absolute command not found (not executed): " + command);
            }
            return true;
        }
        if (windowsExecutableLookup) {
            try {
                ProcessRunner.Result result = processes.run(
                        List.of("where.exe", command), Path.of("."), WHICH_TIMEOUT);
                if (!(result.ok() && !result.stdout().isBlank())) {
                    unresolved.add("command not found on PATH (not executed): " + command);
                }
            } catch (Exception failure) {
                Preconditions.restoreInterrupt(failure);
                LOG.debug("where.exe check failed for " + command, failure);
                unresolved.add("command resolution skipped for " + command);
            }
            return true;
        }
        if (!presentOnPosixPath(command)) {
            unresolved.add("command not found on PATH (not executed): " + command);
        }
        return true;
    }

    private String gitRevision(Path root, String ref) {
        if (root == null || !Files.isDirectory(root)) return "unknown";
        if (ref == null || !RepoPath.isSafeRef(ref)) return "unknown";
        try {
            ProcessRunner.Result result = processes.run(
                    List.of("git", "-C", root.toString(), "rev-parse", "--verify", ref),
                    root, GIT_TIMEOUT);
            if (result.ok()) {
                String sha = result.stdout().strip();
                return sha.isEmpty() ? "unknown" : sha;
            }
        } catch (Exception failure) {
            Preconditions.restoreInterrupt(failure);
            LOG.debug("Unable to read git revision for " + ref + " in " + root, failure);
        }
        return "unknown";
    }

    private static void checkWriter(ConfigException.Collector issues, Profile profile) {
        if (!"implementer".equals(profile.role())) {
            issues.add("implementer profile '" + profile.name() + "' has role '" + profile.role()
                    + "', expected implementer");
        }
        if (profile.readOnly()) {
            issues.add("implementer profile '" + profile.name() + "' is read_only; the writer must be writable");
        }
        if (!profile.verified()) {
            issues.add("implementer profile '" + profile.name()
                    + "' is unverified; this command does not invent verification.verified_on");
        }
    }

    private static void checkReviewer(ConfigException.Collector issues, Profile profile) {
        if (!"reviewer".equals(profile.role())) {
            issues.add("reviewer profile '" + profile.name() + "' has role '" + profile.role()
                    + "', expected reviewer");
        }
        if (!profile.readOnly()) {
            issues.add("reviewer profile '" + profile.name()
                    + "' is writable; the independent reviewer must be read_only");
        }
        if (!profile.verified()) {
            issues.add("reviewer profile '" + profile.name()
                    + "' is unverified; this command does not invent verification.verified_on");
        }
    }

    private static int requiredCallBudget(CallPlan plan, Workflow workflow) {
        int required = plan.minimumToFinish();
        List<Workflow.Stage> stages = workflow.stages();
        for (int index = 0; index < stages.size(); index++) {
            Workflow.Stage stage = stages.get(index);
            if (!"fix".equals(stage.onFail()) && !"fix".equals(stage.onFindings())) continue;
            int through = plan.minimumToFinish() - plan.callsAfter(index);
            required = Math.max(required, through + plan.reserveForRepair(index));
        }
        return required;
    }

    private static List<String> issuesOf(RuntimeException failure) {
        return failure instanceof ConfigException config ? config.issues() : List.of(String.valueOf(failure.getMessage()));
    }

    private static Outcome fail(String code, List<String> issues, Map<String, Object> extra) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("ok", false);
        report.put("code", code);
        report.put("issues", issues);
        report.put("message", String.join("; ", issues));
        report.putAll(extra);
        report.put("ready", false);
        return new Outcome(false, code, report);
    }

    private static String needValue(String[] args, int index, String flag) {
        if (index >= args.length) throw new IllegalArgumentException(flag + " needs a value");
        return args[index];
    }
}
