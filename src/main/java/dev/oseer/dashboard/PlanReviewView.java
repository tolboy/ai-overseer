package dev.oseer.dashboard;

import dev.oseer.planreview.PlanReviewStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** Read-only view of {@code oseer plan-review} runs stored under a project. */
final class PlanReviewView {

    private static final int MAX_TEXT = 80_000;

    private PlanReviewView() {}

    static Map<String, Object> list(Path project) throws IOException {
        List<Map<String, Object>> runs = new ArrayList<>();
        Path runsDir = project.resolve(".oseer").resolve("runs");
        if (Files.isDirectory(runsDir)) {
            try (Stream<Path> listed = Files.list(runsDir)) {
                List<Path> dirs = listed.filter(Files::isDirectory)
                        .sorted(Comparator.comparing((Path path) -> path.toFile().lastModified()).reversed())
                        .limit(40)
                        .toList();
                for (Path dir : dirs) {
                    if (!Files.isRegularFile(dir.resolve("plan-review").resolve("manifest.json"))) continue;
                    String runId = dir.getFileName().toString();
                    PlanReviewStore.OperationResult status = PlanReviewStore.status(project, runId);
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("run_id", runId);
                    if (status.report() != null) row.putAll(status.report());
                    row.remove("evaluation");
                    runs.add(row);
                }
            }
        }
        return Map.of("runs", runs);
    }

    static Map<String, Object> detail(Path project, String runId) throws IOException {
        PlanReviewStore.OperationResult status = PlanReviewStore.status(project, runId);
        if (!status.ok() && "run_not_found".equals(status.code())) {
            throw new NotFound();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        if (status.report() != null) body.putAll(status.report());
        Path round = roundDir(project, runId, body.get("round"));
        body.put("brief_markdown_text", readLimited(round.resolve("decision-brief.md")));
        body.put("plan_diff_text", readLimited(round.resolve("input").resolve("plan.diff")));
        body.put("hold", "HOLD".equals(String.valueOf(body.get("status"))));
        return body;
    }

    private static Path roundDir(Path project, String runId, Object round) {
        String name = round instanceof Number number && number.intValue() == 2 ? "round-2" : "round-1";
        Path preferred = project.resolve(".oseer").resolve("runs").resolve(runId).resolve("plan-review").resolve(name);
        if (Files.isDirectory(preferred)) return preferred;
        return project.resolve(".oseer").resolve("runs").resolve(runId).resolve("plan-review").resolve("round-1");
    }

    private static String readLimited(Path file) throws IOException {
        if (!Files.isRegularFile(file)) return "";
        String text = Files.readString(file, StandardCharsets.UTF_8);
        if (text.length() <= MAX_TEXT) return text;
        return text.substring(0, MAX_TEXT) + "\n…";
    }

    static final class NotFound extends RuntimeException {}
}
