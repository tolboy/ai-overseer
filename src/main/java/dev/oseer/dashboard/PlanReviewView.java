package dev.oseer.dashboard;

import dev.oseer.planreview.PlanReviewStore;

import java.io.IOException;
import java.io.InputStream;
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
                    if (Files.isSymbolicLink(dir)) continue;
                    if (!Files.isRegularFile(dir.resolve("plan-review").resolve("manifest.json"))) continue;
                    String runId = dir.getFileName().toString();
                    if (!safeRunId(runId)) continue;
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
        if (!safeRunId(runId)) throw new NotFound();
        PlanReviewStore.OperationResult status = PlanReviewStore.status(project, runId);
        if (!status.ok() && "run_not_found".equals(status.code())) {
            throw new NotFound();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        if (status.report() != null) body.putAll(status.report());
        Path round = roundDir(project, runId, body.get("round"));
        Bounded brief = readLimited(round.resolve("decision-brief.md"), round);
        Bounded diff = readLimited(round.resolve("input").resolve("plan.diff"), round);
        body.put("brief_markdown_text", brief.text());
        body.put("brief_truncated", brief.truncated());
        body.put("plan_diff_text", diff.text());
        body.put("diff_truncated", diff.truncated());
        body.put("hold", "HOLD".equals(String.valueOf(body.get("status"))));
        return body;
    }

    private static boolean safeRunId(String runId) {
        return runId != null && runId.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,79}")
                && !runId.contains("..");
    }

    private static Path roundDir(Path project, String runId, Object round) throws IOException {
        if (!safeRunId(runId)) throw new NotFound();
        Path runs = project.resolve(".oseer").resolve("runs").toAbsolutePath().normalize();
        Path run = runs.resolve(runId).normalize();
        if (!run.startsWith(runs) || Files.isSymbolicLink(run)) throw new NotFound();
        String name = round instanceof Number number && number.intValue() == 2 ? "round-2" : "round-1";
        Path preferred = run.resolve("plan-review").resolve(name);
        if (Files.isDirectory(preferred) && !Files.isSymbolicLink(preferred)) return preferred;
        return run.resolve("plan-review").resolve("round-1");
    }

    private record Bounded(String text, boolean truncated) {}

    private static Bounded readLimited(Path file, Path roundDir) throws IOException {
        if (!Files.isRegularFile(file) || Files.isSymbolicLink(file)) return new Bounded("", false);
        Path normalized = file.toAbsolutePath().normalize();
        Path root = roundDir.toAbsolutePath().normalize();
        if (!normalized.startsWith(root)) return new Bounded("", false);
        long size = Files.size(file);
        if (size > MAX_TEXT) {
            byte[] buf = new byte[MAX_TEXT];
            try (InputStream in = Files.newInputStream(file)) {
                int read = in.read(buf);
                String text = new String(buf, 0, Math.max(0, read), StandardCharsets.UTF_8);
                return new Bounded(text + "\n…", true);
            }
        }
        return new Bounded(Files.readString(file, StandardCharsets.UTF_8), false);
    }

    static final class NotFound extends RuntimeException {}
}
