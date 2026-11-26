package dev.oseer.run;

import dev.oseer.config.ProjectConfig;
import dev.oseer.core.Maps;
import dev.oseer.core.OseerLog;
import dev.oseer.json.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Formats conventional commit messages, pull-request bodies, and dry-run command plans
 * for {@link LandCommand}.
 */
final class LandMessageFormatter {

    private static final OseerLog LOG = OseerLog.of(LandMessageFormatter.class);
    private static final int SUBJECT_LIMIT = 72;

    private LandMessageFormatter() {}

    static String commitMessage(Map<String, Object> report, String type) {
        String goal = String.valueOf(report.getOrDefault("goal", report.get("task_id")));
        String taskId = String.valueOf(report.get("task_id"));
        StringBuilder message = new StringBuilder(subjectFor(type, taskId, goal)).append("\n\n");
        message.append(goal);
        if (!goal.endsWith("\n")) message.append('\n');
        message.append('\n');
        String checks = checksFrom(report);
        if (!checks.isEmpty()) message.append(checks);
        message.append("the evidence is in .oseer/runs/").append(report.get("run_id")).append(".\n");
        for (Map<String, Object> row : Maps.mapListOf(report.get("vendors"))) {
            message.append("\nRan-by: ").append(row.get("vendor")).append('/').append(row.get("model"));
        }
        return message.toString().strip() + "\n";
    }

    static String subjectFor(String type, String taskId, String goal) {
        String prefix = type + "(" + taskId + "): ";
        String claim = claimFrom(goal);
        String raw = prefix + claim;
        if (raw.length() <= SUBJECT_LIMIT) return raw;
        int budget = SUBJECT_LIMIT - prefix.length();
        if (budget <= 0) return raw.substring(0, SUBJECT_LIMIT);
        return prefix + cutAtWordBoundary(claim, budget);
    }

    static String checksFrom(Map<String, Object> report) {
        Map<String, Boolean> lastOk = new LinkedHashMap<>();
        for (Map<String, Object> row : Maps.mapListOf(report.get("stages"))) {
            String step = Maps.stringOrNull(row.get("step"));
            if (step == null) continue;
            lastOk.put(step, Boolean.TRUE.equals(row.get("ok")));
        }
        List<String> passed = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (Map.Entry<String, Boolean> entry : lastOk.entrySet()) {
            (entry.getValue() ? passed : failed).add(entry.getKey());
        }

        Map<String, List<String>> skippedByReason = new LinkedHashMap<>();
        for (Map<String, Object> row : Maps.mapListOf(report.get("skipped_stages"))) {
            String stage = Maps.stringOrNull(row.get("stage"));
            if (stage == null) continue;
            String reason = Maps.stringOrNull(row.get("reason"));
            List<String> names = skippedByReason.computeIfAbsent(
                    reason == null ? "" : reason, ignored -> new ArrayList<>());
            if (!names.contains(stage)) names.add(stage);
        }

        List<String> clauses = new ArrayList<>();
        if (!failed.isEmpty()) clauses.add(joinEnglish(failed) + " failed");
        if (!passed.isEmpty()) clauses.add(joinEnglish(passed) + " passed");
        for (Map.Entry<String, List<String>> entry : skippedByReason.entrySet()) {
            List<String> names = entry.getValue();
            String clause = joinEnglish(names) + (names.size() == 1 ? " was skipped" : " were skipped");
            if (!entry.getKey().isEmpty()) clause += " (" + entry.getKey() + ")";
            clauses.add(clause);
        }
        if (clauses.isEmpty()) return "";
        return String.join(". ", clauses) + ";\n";
    }

    static String pullRequestBody(Path root, Map<String, Object> report) {
        StringBuilder body = new StringBuilder();
        body.append("## What this changes\n\n").append(report.get("goal")).append("\n\n");

        body.append("## How it was checked\n\n");
        body.append("| stage | vendor / model | outcome | cost |\n|---|---|---|---|\n");
        for (Map<String, Object> stage : Maps.mapListOf(report.get("stages"))) {
            String who = "role".equals(stage.get("kind"))
                    ? stage.get("vendor") + " / " + stage.get("model") : "—";
            body.append("| ").append(stage.get("step")).append(" | ").append(who)
                    .append(" | ").append(Boolean.TRUE.equals(stage.get("ok")) ? "passed" : "failed")
                    .append(" | ").append(stage.get("cost_usd") == null ? "—" : stage.get("cost_usd"))
                    .append(" |\n");
        }

        Map<String, Object> visual = Maps.copyMapOrNull(report.get("visual"));
        if (visual != null) {
            List<Map<String, Object>> scenarios = Maps.mapListOf(visual.get("scenarios"));
            if (!scenarios.isEmpty()) {
                body.append("\nBrowser scenarios, at the viewports named:\n\n");
                for (Map<String, Object> row : scenarios) {
                    body.append("- ").append(Boolean.TRUE.equals(row.get("ok")) ? "✔" : "✘")
                            .append(" `").append(row.get("scenario")).append("`\n");
                }
            }
        }

        appendVerdict(body, root, report, "reviewer", "An independent review read the diff");
        appendVerdict(body, root, report, "visual_qa", "A second model read the screenshots");

        body.append("\n## Files\n\n");
        for (Object path : Maps.listOf(report.get("changed_files"))) {
            body.append("- `").append(path).append("`\n");
        }

        body.append("\n---\n\nAssembled by Overseer from run `").append(report.get("run_id"))
                .append("`. Overseer merges nothing; this is a request.\n");
        return body.toString();
    }

    private static void appendVerdict(StringBuilder body, Path root, Map<String, Object> report,
                                      String role, String lead) {
        for (Map<String, Object> stage : Maps.mapListOf(report.get("stages"))) {
            if (!role.equals(stage.get("role")) || !(stage.get("artifact_path") instanceof String at)) continue;
            Path file = root.resolve(at);
            if (!Files.isRegularFile(file)) continue;
            try {
                Map<String, Object> artifact = Json.parseObject(Files.readString(file, StandardCharsets.UTF_8));
                body.append("\n").append(lead).append(" (")
                        .append(stage.get("vendor")).append(", verdict `")
                        .append(artifact.get("verdict")).append("`):\n\n> ")
                        .append(String.valueOf(artifact.get("summary")).replace("\n", "\n> "))
                        .append('\n');
                List<Map<String, Object>> findings = Maps.mapListOf(artifact.get("findings"));
                if (!findings.isEmpty()) {
                    body.append("\nIt also noted, without blocking:\n\n");
                    for (Map<String, Object> finding : findings) {
                        body.append("- **").append(finding.get("severity")).append("** ")
                                .append(finding.get("message")).append('\n');
                    }
                }
            } catch (IOException | RuntimeException unreadable) {
                LOG.debug("Ignoring unreadable stage artifact when assembling PR body: " + file, unreadable);
            }
            return;
        }
    }

    static List<String> plan(List<String> paths, List<String> toStage, String branch, String remote,
                             String base, ProjectConfig.Land land, String title, LandCommand.Options options,
                             GithubPullRequests.PullRequest existingPr) {
        List<String> plan = new ArrayList<>();
        if (paths.isEmpty()) {
            plan.add("(nothing to commit: every accepted path is already at HEAD)");
        } else {
            if (!toStage.isEmpty()) plan.add(String.join(" ", addCommand(toStage)));
            plan.add(String.join(" ", commitCommand("<message file>", paths)));
        }
        if (existingPr != null && options.bundleFile() != null) {
            plan.add("git bundle create " + options.bundleFile() + " refs/heads/" + existingPr.head()
                    + " ^" + existingPr.headSha());
        } else if (existingPr != null) {
            plan.add(String.join(" ", LandPrUpdater.updatePushCommand(existingPr.remote().pushUrl(),
                    existingPr.head(), existingPr.headSha(), "<accepted commit SHA>")));
        } else if (options.push() || options.pullRequest()) {
            plan.add("git push -u " + (remote == null ? "<remote>" : remote) + " " + branch);
        }
        if (options.pullRequest()) {
            plan.add(land.opensRequests()
                    ? String.join(" ", render(land.pullRequest(), remote, branch, base, title,
                            "<the body above, on disk>"))
                    : "(this project declares no land.pull_request command)");
        }
        return plan;
    }

    static List<String> addCommand(List<String> paths) {
        List<String> command = new ArrayList<>(List.of("git", "--literal-pathspecs", "add", "--"));
        command.addAll(paths);
        return command;
    }

    static List<String> commitCommand(String messageFile, List<String> paths) {
        List<String> command = new ArrayList<>(List.of(
                "git", "--literal-pathspecs", "commit", "--only", "-F", messageFile, "--"));
        command.addAll(paths);
        return command;
    }

    static List<String> render(List<String> template, String remote, String branch,
                               String base, String title, String bodyFile) {
        List<String> command = new ArrayList<>();
        for (String part : template) {
            command.add(part
                    .replace("{{remote}}", remote == null ? "" : remote)
                    .replace("{{branch}}", branch)
                    .replace("{{base}}", base)
                    .replace("{{title}}", title)
                    .replace("{{body_file}}", bodyFile));
        }
        return command;
    }

    static String firstLine(String text) {
        int newline = text.indexOf('\n');
        String line = newline < 0 ? text : text.substring(0, newline);
        return line.strip();
    }

    static String joinEnglish(List<String> items) {
        if (items.isEmpty()) return "";
        if (items.size() == 1) return items.get(0);
        if (items.size() == 2) return items.get(0) + " and " + items.get(1);
        StringBuilder out = new StringBuilder();
        for (int index = 0; index < items.size(); index++) {
            if (index > 0) out.append(index == items.size() - 1 ? " and " : ", ");
            out.append(items.get(index));
        }
        return out.toString();
    }

    private static String claimFrom(String goal) {
        String line = firstLine(goal);
        if (line.endsWith(".")) line = line.substring(0, line.length() - 1);
        if (line.isEmpty()) return line;
        char first = line.charAt(0);
        return Character.isUpperCase(first) ? Character.toLowerCase(first) + line.substring(1) : line;
    }

    private static String cutAtWordBoundary(String text, int max) {
        if (text.length() <= max) return text;
        String head = text.substring(0, max);
        int space = head.lastIndexOf(' ');
        return space <= 0 ? head : head.substring(0, space);
    }
}
