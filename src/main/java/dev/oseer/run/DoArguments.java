package dev.oseer.run;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * CLI argument parser and console-encoding guard for {@link DoCommand}.
 */
final class DoArguments {

    static final Set<String> VALUE_FLAGS = Set.of(
            "--goal", "--goal-file", "--project", "--scope", "--risk", "--task-id", "--run-id",
            "--base-ref", "--isolation", "--prepare", "--wait-for-gate", "--use", "--model", "--effort",
            "--host", "--mode", "--max-role-runs", "--max-cost-usd", "--reviewers");

    static final Set<String> SWITCH_FLAGS = Set.of(
            "--in-place", "--no-worktree", "--dry-run", "--conductor", "--auto-reject-gates",
            "--init-repo", "--draft-only", "--quiet", "--watch", "--no-orca-gate",
            "--no-wait-for-gate", "--no-workspace-status", "--no-decision-page");

    private DoArguments() {}

    static boolean argumentsCanCarryNonAscii() {
        String jnu = System.getProperty("sun.jnu.encoding", "");
        return jnu.toLowerCase(Locale.ROOT).replace("-", "").contains("utf8");
    }

    static boolean looksMangled(String goal) {
        return !argumentsCanCarryNonAscii() && goal.contains("??");
    }

    /** Windows editors and PowerShell 5 start a UTF-8 file with a BOM, which {@code strip()} keeps. */
    static String withoutBom(String text) {
        return text.startsWith("\uFEFF") ? text.substring(1) : text;
    }

    static DoCommand.Options parse(String[] args) {
        List<String> positional = positionalWords(args);
        String goalFile = option(args, "--goal-file", null);
        if (goalFile != null) {
            try {
                String fromFile = withoutBom(Files.readString(Path.of(goalFile), StandardCharsets.UTF_8)).strip();
                if (fromFile.isEmpty()) {
                    throw new IllegalArgumentException("--goal-file " + goalFile + " is empty");
                }
                return withGoal(args, fromFile);
            } catch (IOException unreadable) {
                throw new IllegalArgumentException("--goal-file " + goalFile + " could not be read: "
                        + unreadable.getMessage());
            }
        }
        String goal = option(args, "--goal", null);
        if (goal == null && !positional.isEmpty()) goal = String.join(" ", positional);
        if (goal == null || goal.isBlank()) {
            throw new IllegalArgumentException("do requires a goal, for example: "
                    + "oseer do --project C:/repo --scope code \"Add a Settings button\"");
        }
        return withGoal(args, goal.strip());
    }

    private static List<String> positionalWords(String[] args) {
        List<String> positional = new ArrayList<>();
        for (int index = 1; index < args.length; index++) {
            String arg = args[index];
            if (arg.startsWith("--")) {
                if (VALUE_FLAGS.contains(arg)) index++;
                else if (!SWITCH_FLAGS.contains(arg)) {
                    throw new IllegalArgumentException("do does not know " + arg + ". Flags that take "
                            + "a value: " + new TreeSet<>(VALUE_FLAGS) + "; switches: "
                            + new TreeSet<>(SWITCH_FLAGS));
                }
                continue;
            }
            positional.add(arg);
        }
        return positional;
    }

    private static DoCommand.Options withGoal(String[] args, String goal) {
        Path project = Path.of(option(args, "--project", "."));
        String maxRuns = option(args, "--max-role-runs", null);
        String maxCost = option(args, "--max-cost-usd", null);
        return new DoCommand.Options(
                project.toAbsolutePath().normalize(),
                goal,
                option(args, "--scope", null),
                option(args, "--risk", null),
                option(args, "--task-id", null),
                option(args, "--run-id", null),
                option(args, "--base-ref", "HEAD"),
                hasFlag(args, "--in-place") || hasFlag(args, "--no-worktree"),
                hasFlag(args, "--dry-run"),
                hasFlag(args, "--conductor"),
                hasFlag(args, "--auto-reject-gates"),
                hasFlag(args, "--init-repo"),
                hasFlag(args, "--draft-only"),
                option(args, "--isolation", null),
                option(args, "--prepare", "auto"),
                option(args, "--mode", null),
                maxRuns == null ? null : Long.valueOf(maxRuns),
                maxCost == null ? null : Double.valueOf(maxCost));
    }

    private static boolean hasFlag(String[] args, String name) {
        for (String argument : args) {
            if (argument.equals(name)) return true;
        }
        return false;
    }

    private static String option(String[] args, String name, String fallback) {
        for (int index = 0; index + 1 < args.length; index++) {
            if (args[index].equals(name)) return args[index + 1];
        }
        return fallback;
    }
}
