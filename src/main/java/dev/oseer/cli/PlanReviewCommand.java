package dev.oseer.cli;

import dev.oseer.planreview.PlanReviewBundle;
import dev.oseer.planreview.PlanReviewStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static dev.oseer.cli.CliOptions.defaultRunId;

/**
 * CLI entrypoint for {@code oseer plan-review export | import | status}.
 * Handles single-Markdown manual blind review export, strict raw-JSON import, and brief rendering.
 */
final class PlanReviewCommand {

    private static final Set<String> EXPORT_VALUE_FLAGS = Set.of(
            "--plan", "--project", "--goal", "--goal-file", "--scope",
            "--author-claim", "--evidence-ref", "--max-rounds", "--run-id");
    private static final Set<String> IMPORT_VALUE_FLAGS = Set.of(
            "--run-id", "--response", "--project", "--reviewer-claim");
    private static final Set<String> STATUS_VALUE_FLAGS = Set.of(
            "--run-id", "--project");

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
            default -> throw new IllegalArgumentException(
                    "plan-review expects export, import or status; got '" + subcommand + "'");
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
        validateFlags(args, STATUS_VALUE_FLAGS, "plan-review status");
        String runId = option(args, "--run-id", null);
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("plan-review status requires --run-id <id>");
        }
        Path project = Path.of(option(args, "--project", "."));
        PlanReviewStore.OperationResult result = PlanReviewStore.status(project, runId);
        return CliOutput.report(result.report());
    }

    private static boolean containsHelp(String[] args) {
        for (int index = 2; index < args.length; index++) {
            if ("--help".equals(args[index]) || "-h".equals(args[index])) return true;
        }
        return false;
    }

    private static void validateFlags(String[] args, Set<String> allowedValueFlags, String commandLabel) {
        for (int index = 2; index < args.length; index++) {
            String token = args[index];
            if (!allowedValueFlags.contains(token)) {
                throw new IllegalArgumentException(commandLabel + " does not accept '" + token
                        + "'; allowed flags: " + new TreeSet<>(allowedValueFlags));
            }
            if (index + 1 >= args.length) {
                throw new IllegalArgumentException(commandLabel + ": " + token + " requires a value");
            }
            index++;
        }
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
        for (int index = 2; index + 1 < args.length; index += 2) {
            if (args[index].equals(flag)) value = args[index + 1];
        }
        return value;
    }

    private static List<String> repeatedOption(String[] args, String flag) {
        List<String> values = new ArrayList<>();
        for (int index = 2; index + 1 < args.length; index += 2) {
            if (args[index].equals(flag)) values.add(args[index + 1]);
        }
        return values;
    }
}
