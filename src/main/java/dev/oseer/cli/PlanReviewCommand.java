package dev.oseer.cli;

import dev.oseer.config.Connection;
import dev.oseer.config.Profile;
import dev.oseer.config.UserConfig;
import dev.oseer.planreview.PlanReviewAdmission;
import dev.oseer.planreview.PlanReviewBundle;
import dev.oseer.planreview.PlanReviewCliAdapter;
import dev.oseer.planreview.PlanReviewStore;
import dev.oseer.process.ProcessRunner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static dev.oseer.cli.CliOptions.defaultRunId;

/**
 * CLI entrypoint for {@code oseer plan-review export | import | status | run}.
 * Handles single-Markdown manual blind review export/import, status inspection, and thin
 * single-flight CLI auto-review with optional bounded Round-2 reconciliation.
 */
final class PlanReviewCommand {

    private static final Set<String> EXPORT_VALUE_FLAGS = Set.of(
            "--plan", "--project", "--goal", "--goal-file", "--scope",
            "--author-claim", "--evidence-ref", "--max-rounds", "--run-id");
    private static final Set<String> IMPORT_VALUE_FLAGS = Set.of(
            "--run-id", "--response", "--project", "--reviewer-claim");
    private static final Set<String> STATUS_VALUE_FLAGS = Set.of(
            "--run-id", "--project", "--store-dir");
    private static final Set<String> RUN_VALUE_FLAGS = Set.of(
            "--plan", "--project", "--store-dir", "--run-id", "--goal", "--goal-file", "--scope",
            "--evidence-ref", "--max-rounds", "--reviewer-profile", "--author-profile",
            "--author-vendor", "--home");
    private static final Set<String> RUN_BOOL_FLAGS = Set.of(
            "--allow-repo-read", "--permissive-provenance", "--require-subscription");
    private static final Set<String> ADMIT_VALUE_FLAGS = Set.of("--profile", "--home");
    private static final Set<String> DECIDE_VALUE_FLAGS = Set.of(
            "--run-id", "--project", "--store-dir", "--action");

    private PlanReviewCommand() {}

    static int run(String[] args) throws Exception {
        if (args.length < 2 || "--help".equals(args[1]) || "-h".equals(args[1])) {
            CliHelp.printPlanReview();
            return args.length < 2 ? 2 : 0;
        }
        String subcommand = args[1];
        return switch (subcommand) {
            case "export" -> exportCommand(args);
            case "import" -> importCommand(args);
            case "status" -> statusCommand(args);
            case "run" -> runCommand(args);
            case "admit" -> admitCommand(args);
            case "decide" -> decideCommand(args);
            default -> throw new IllegalArgumentException(
                    "plan-review expects export, import, status, run, admit or decide; got '" + subcommand + "'");
        };
    }

    private static int exportCommand(String[] args) throws IOException {
        if (containsHelp(args)) {
            CliHelp.printPlanReview();
            return 0;
        }
        validateFlags(args, EXPORT_VALUE_FLAGS, "plan-review export");
        String planArg = option(args, "--plan", null);
        if (planArg == null || planArg.isBlank()) {
            throw new IllegalArgumentException("plan-review export requires --plan <file.md>");
        }
        Path project = Path.of(option(args, "--project", "."));
        String runId = option(args, "--run-id", defaultRunId());
        String scope = option(args, "--scope", PlanReviewBundle.DEFAULT_TARGET_SCOPE);
        String authorClaim = option(args, "--author-claim", null);
        String goal = resolveGoal(args);
        int maxRounds = parseMaxRounds(option(args, "--max-rounds", "1"));
        List<String> extraRefs = repeatedOption(args, "--evidence-ref");

        PlanReviewStore.OperationResult result = PlanReviewStore.exportManual(
                new PlanReviewStore.ExportRequest(
                        project, runId, Path.of(planArg), goal, scope,
                        authorClaim, extraRefs, maxRounds, Instant.now()));
        return CliOutput.report(result.report());
    }

    private static int importCommand(String[] args) throws IOException {
        if (containsHelp(args)) {
            CliHelp.printPlanReview();
            return 0;
        }
        validateFlags(args, IMPORT_VALUE_FLAGS, "plan-review import");
        String runId = option(args, "--run-id", null);
        String responseArg = option(args, "--response", null);
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("plan-review import requires --run-id <id>");
        }
        if (responseArg == null || responseArg.isBlank()) {
            throw new IllegalArgumentException("plan-review import requires --response <file.json>");
        }
        Path project = Path.of(option(args, "--project", "."));
        String reviewerClaim = option(args, "--reviewer-claim", null);

        PlanReviewStore.OperationResult result = PlanReviewStore.importManual(
                new PlanReviewStore.ImportRequest(
                        project, runId, Path.of(responseArg), reviewerClaim, Instant.now()));
        return CliOutput.report(result.report());
    }

    private static int statusCommand(String[] args) throws IOException {
        if (containsHelp(args)) {
            CliHelp.printPlanReview();
            return 0;
        }
        validateFlags(args, STATUS_VALUE_FLAGS, Set.of(), "plan-review status");
        String runId = option(args, "--run-id", null);
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("plan-review status requires --run-id <id>");
        }
        Path project = Path.of(option(args, "--project", "."));
        String storeDirArg = option(args, "--store-dir", null);
        Path storeRoot = storeDirArg == null || storeDirArg.isBlank() ? null : Path.of(storeDirArg);
        PlanReviewStore.OperationResult result = PlanReviewStore.status(project, storeRoot, runId);
        return CliOutput.report(result.report());
    }

    private static int runCommand(String[] args) throws Exception {
        if (containsHelp(args)) {
            CliHelp.printPlanReview();
            return 0;
        }
        validateFlags(args, RUN_VALUE_FLAGS, RUN_BOOL_FLAGS, "plan-review run");
        String planArg = option(args, "--plan", null);
        String runIdArg = option(args, "--run-id", null);
        if ((planArg == null || planArg.isBlank()) && (runIdArg == null || runIdArg.isBlank())) {
            throw new IllegalArgumentException("plan-review run requires --plan <file.md> or an existing --run-id <id>");
        }
        String reviewerName = option(args, "--reviewer-profile", null);
        if (reviewerName == null || reviewerName.isBlank()) {
            throw new IllegalArgumentException("plan-review run requires --reviewer-profile <name>");
        }
        String authorName = option(args, "--author-profile", null);
        String authorVendor = option(args, "--author-vendor", null);
        String homeArg = option(args, "--home", null);
        UserConfig user = homeArg == null || homeArg.isBlank()
                ? UserConfig.load()
                : UserConfig.load(Path.of(homeArg));
        Profile reviewer = user.profiles().get(reviewerName);
        if (reviewer == null) {
            throw new IllegalArgumentException("unknown --reviewer-profile '" + reviewerName + "'");
        }
        Profile author = null;
        if (authorName != null && !authorName.isBlank()) {
            author = user.profiles().get(authorName);
            if (author == null) {
                throw new IllegalArgumentException("unknown --author-profile '" + authorName + "'");
            }
        }

        Path project = Path.of(option(args, "--project", "."));
        String storeDirArg = option(args, "--store-dir", null);
        Path storeRoot = storeDirArg == null || storeDirArg.isBlank() ? null : Path.of(storeDirArg);
        String runId = runIdArg == null || runIdArg.isBlank() ? defaultRunId() : runIdArg;
        String scope = option(args, "--scope", PlanReviewBundle.DEFAULT_TARGET_SCOPE);
        String goal = resolveGoal(args);
        int maxRounds = parseMaxRounds(option(args, "--max-rounds", "1"));
        List<String> extraRefs = repeatedOption(args, "--evidence-ref");
        boolean allowRepoRead = hasFlag(args, "--allow-repo-read");
        boolean strictProvenance = !hasFlag(args, "--permissive-provenance");
        boolean requireSubscription = hasFlag(args, "--require-subscription");
        Path reviewerLauncher = PlanReviewAdmission.require(reviewer, user.home()).executable();
        Path authorLauncher = author == null ? null : PlanReviewAdmission.require(author, user.home()).executable();

        Set<String> extraScrub = new LinkedHashSet<>();
        if (user.connections() != null) {
            for (Connection conn : user.connections().values()) {
                if (conn != null && conn.apiKeyEnv() != null && !conn.apiKeyEnv().isBlank()) {
                    extraScrub.add(conn.apiKeyEnv());
                }
            }
        }

        PlanReviewStore.OperationResult result = PlanReviewCliAdapter.run(
                new PlanReviewCliAdapter.RunRequest(
                        project,
                        storeRoot,
                        runId,
                        planArg == null || planArg.isBlank() ? null : Path.of(planArg),
                        goal,
                        scope,
                        extraRefs,
                        maxRounds,
                        reviewer,
                        author,
                        authorVendor,
                        allowRepoRead,
                        strictProvenance,
                        requireSubscription,
                        extraScrub,
                        new ProcessRunner(),
                        Instant.now(),
                        reviewerLauncher,
                        authorLauncher));
        return CliOutput.report(result.report());
    }

    private static int admitCommand(String[] args) throws IOException {
        if (containsHelp(args)) {
            CliHelp.printPlanReview();
            return 0;
        }
        validateFlags(args, ADMIT_VALUE_FLAGS, "plan-review admit");
        String name = option(args, "--profile", null);
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("plan-review admit requires --profile <name>");
        }
        String homeArg = option(args, "--home", null);
        UserConfig user = homeArg == null || homeArg.isBlank()
                ? UserConfig.load()
                : UserConfig.load(Path.of(homeArg));
        Profile profile = user.profiles().get(name);
        if (profile == null) throw new IllegalArgumentException("unknown profile '" + name + "'");
        PlanReviewAdmission.Admission admission = PlanReviewAdmission.admit(profile, user.home());
        return CliOutput.report(Map.of(
                "ok", true,
                "code", "admitted",
                "profile", name,
                "admission_scope", admission.scope(),
                "os_sandbox_verified", false,
                "stamp", PlanReviewAdmission.stampFile(user.home(), name).toString()));
    }

    private static int decideCommand(String[] args) throws IOException {
        if (containsHelp(args)) {
            CliHelp.printPlanReview();
            return 0;
        }
        validateFlags(args, DECIDE_VALUE_FLAGS, "plan-review decide");
        String runId = option(args, "--run-id", null);
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("plan-review decide requires --run-id <id>");
        }
        String action = option(args, "--action", null);
        if (!"abandon".equals(action)) {
            throw new IllegalArgumentException("plan-review decide --action must be abandon");
        }
        Path project = Path.of(option(args, "--project", "."));
        String storeDirArg = option(args, "--store-dir", null);
        Path storeRoot = storeDirArg == null || storeDirArg.isBlank() ? null : Path.of(storeDirArg);
        PlanReviewStore.OperationResult result = PlanReviewStore.abandonIntent(project, storeRoot, runId);
        return CliOutput.report(result.report());
    }

    private static boolean containsHelp(String[] args) {
        for (int index = 2; index < args.length; index++) {
            if ("--help".equals(args[index]) || "-h".equals(args[index])) return true;
        }
        return false;
    }

    private static void validateFlags(String[] args, Set<String> allowedValueFlags, String commandLabel) {
        validateFlags(args, allowedValueFlags, Set.of(), commandLabel);
    }

    private static void validateFlags(String[] args, Set<String> allowedValueFlags,
                                      Set<String> allowedBoolFlags, String commandLabel) {
        for (int index = 2; index < args.length; index++) {
            String token = args[index];
            if (allowedBoolFlags.contains(token)) {
                continue;
            }
            if (!allowedValueFlags.contains(token)) {
                Set<String> all = new TreeSet<>(allowedValueFlags);
                all.addAll(allowedBoolFlags);
                throw new IllegalArgumentException(commandLabel + " does not accept '" + token
                        + "'; allowed flags: " + all);
            }
            if (index + 1 >= args.length) {
                throw new IllegalArgumentException(commandLabel + ": " + token + " requires a value");
            }
            index++;
        }
    }

    private static boolean hasFlag(String[] args, String flag) {
        for (int index = 2; index < args.length; index++) {
            if (args[index].equals(flag)) return true;
            if (RUN_VALUE_FLAGS.contains(args[index])) index++;
        }
        return false;
    }

    private static String resolveGoal(String[] args) throws IOException {
        String goal = option(args, "--goal", null);
        String goalFile = option(args, "--goal-file", null);
        if (goal != null && goalFile != null) {
            throw new IllegalArgumentException("pass either --goal or --goal-file, not both");
        }
        if (goalFile != null) {
            Path path = Path.of(goalFile);
            if (!Files.isRegularFile(path)) {
                throw new IllegalArgumentException("--goal-file not found: " + goalFile);
            }
            byte[] bytes = Files.readAllBytes(path);
            return PlanReviewBundle.decodeStrictUtf8(bytes, "--goal-file").strip();
        }
        return goal == null ? "" : goal.strip();
    }

    private static int parseMaxRounds(String raw) {
        int value;
        try {
            value = Integer.parseInt(raw);
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("--max-rounds must be 1 or 2; got '" + raw + "'");
        }
        if (value < 1 || value > 2) {
            throw new IllegalArgumentException("--max-rounds must be 1 or 2; got " + value);
        }
        return value;
    }

    private static String option(String[] args, String flag, String fallback) {
        String value = fallback;
        for (int index = 2; index < args.length; index++) {
            String token = args[index];
            if (RUN_BOOL_FLAGS.contains(token)) continue;
            if (index + 1 < args.length) {
                if (token.equals(flag)) value = args[index + 1];
                index++;
            }
        }
        return value;
    }

    private static List<String> repeatedOption(String[] args, String flag) {
        List<String> values = new ArrayList<>();
        for (int index = 2; index < args.length; index++) {
            String token = args[index];
            if (RUN_BOOL_FLAGS.contains(token)) continue;
            if (index + 1 < args.length) {
                if (token.equals(flag)) values.add(args[index + 1]);
                index++;
            }
        }
        return values;
    }
}
