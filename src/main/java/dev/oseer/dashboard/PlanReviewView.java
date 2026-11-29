package dev.oseer.dashboard;

import dev.oseer.json.Json;
import dev.oseer.planreview.PlanReviewBundle;
import dev.oseer.planreview.PlanReviewStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

/** Read-only view of {@code oseer plan-review} runs stored under a project. */
final class PlanReviewView {

    private static final int MAX_TEXT = 80_000;
    private static final List<String> STATUS_FILES = List.of(
            PlanReviewBundle.READY_FILE, PlanReviewBundle.INTENT_FILE, PlanReviewBundle.AUTHOR_INTENT_FILE,
            PlanReviewBundle.AUTHOR_RECEIPT_FILE, PlanReviewBundle.AUTHOR_MODEL_FILE, PlanReviewBundle.PUBLISH_FILE,
            "receipt.json", "rubric.json", "schema.json", "context-manifest.json", "assignment.json", "origin.json",
            "prompt.md", "input/plan.md", "quarantine");

    private PlanReviewView() {}

    static Map<String, Object> list(Path project) throws IOException {
        List<Map<String, Object>> runs = new ArrayList<>();
        Path metadata = project.resolve(".oseer");
        Path runsDir = metadata.resolve("runs");
        if (directory(metadata) && directory(runsDir)) {
            try (Stream<Path> listed = Files.list(runsDir)) {
                List<Path> dirs = listed.filter(dir -> safeRunId(dir.getFileName().toString()))
                        .filter(PlanReviewView::reviewDirectory)
                        .sorted(Comparator.comparingLong((Path dir) ->
                                dir.resolve("plan-review/manifest.json").toFile().lastModified()).reversed())
                        .limit(40)
                        .toList();
                for (Path dir : dirs) {
                    String runId = dir.getFileName().toString();
                    try {
                        runs.add(summary(PlanReviewStore.status(project, runId), dir.resolve("plan-review"), runId));
                    } catch (IOException | Json.JsonException unavailable) {
                        runs.add(Map.of("run_id", runId, "code", "plan_review_unavailable", "ok", false));
                    }
                }
            }
        }
        return Map.of("runs", runs);
    }

    static Map<String, Object> detail(Path project, String runId) throws IOException {
        if (!safeRunId(runId)) throw new NotFound();
        Path metadata = project.resolve(".oseer");
        Path runs = metadata.resolve("runs");
        Path run = runs.resolve(runId);
        if (!directory(metadata) || !directory(runs) || !reviewDirectory(run)) throw new NotFound();
        Path review = run.resolve("plan-review");
        PlanReviewStore.OperationResult status = PlanReviewStore.status(project, runId);
        if ("run_not_found".equals(status.code())) throw new NotFound();
        Map<String, Object> body = summary(status, review, runId);
        Path first = review.resolve("round-1");
        Path second = review.resolve("round-2");
        boolean reachedSecond = directory(second);
        Path active = Long.valueOf(2L).equals(body.get("round")) ? second : first;
        List<Map<String, Object>> timeline = new ArrayList<>();
        addReviewer(timeline, first, 1, reachedSecond || hasOneReceipt(status));
        if (reachedSecond) {
            addAuthor(timeline, second, status.ok() && regular(second.resolve(PlanReviewBundle.READY_FILE)));
            addReviewer(timeline, second, 2, hasOneReceipt(status));
        }
        body.put("timeline", timeline);
        if (status.ok()) {
            copy(body, readObject(active.resolve("context-manifest.json")), "goal", "planFilename");
            String heading = planHeading(active.resolve("input").resolve("plan.md"));
            if (heading != null) body.put("plan_heading", heading);
        }
        Map<String, Object> savedBrief = readObject(active.resolve("decision-brief.json"));
        Bounded brief = status.ok() && Objects.equals(body.get("status"), savedBrief.get("status"))
                && Objects.equals(body.get("receipt_count"), savedBrief.get("receiptCount"))
                ? readLimited(active.resolve("decision-brief.md")) : Bounded.EMPTY;
        Path input = second.resolve("input");
        Bounded diff = reachedSecond && directory(input) ? readLimited(input.resolve("plan.diff")) : Bounded.EMPTY;
        body.put("brief_markdown_text", brief.text());
        body.put("brief_truncated", brief.truncated());
        body.put("plan_diff_text", diff.text());
        body.put("diff_truncated", diff.truncated());
        body.put("hold", "HOLD".equals(String.valueOf(body.get("status"))));
        return body;
    }

    private static Map<String, Object> summary(PlanReviewStore.OperationResult status, Path review, String runId)
            throws IOException {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("run_id", runId);
        row.put("code", status.code());
        row.put("ok", status.ok());
        if (status.report() != null) {
            copy(row, status.report(), "round", "status", "reason", "revision_hash", "receipt_count");
        }
        copy(row, readObject(review.resolve("manifest.json")), "createdAt", "maxRounds");
        return row;
    }

    private static boolean hasOneReceipt(PlanReviewStore.OperationResult status) {
        return status.ok() && status.report().get("receipt_count") instanceof Number count && count.intValue() == 1;
    }

    private static String planHeading(Path snapshot) throws IOException {
        if (!regular(snapshot)) return null;
        try (var in = Files.newInputStream(snapshot, LinkOption.NOFOLLOW_LINKS)) {
            String start = new String(in.readNBytes(2_048), StandardCharsets.UTF_8);
            String first = start.lines().map(String::strip).filter(line -> !line.isEmpty())
                    .findFirst().orElse("").replaceFirst("^\ufeff", "");
            if (!first.startsWith("# ")) return null;
            String heading = first.substring(2).strip();
            return !heading.isEmpty() && heading.length() <= 120 ? heading : null;
        }
    }

    private static void addReviewer(List<Map<String, Object>> timeline, Path round, int number, boolean accepted)
            throws IOException {
        Map<String, Object> intent = readObject(round.resolve(PlanReviewBundle.INTENT_FILE));
        if (number == 2 && intent.isEmpty() && !regular(round.resolve(PlanReviewBundle.READY_FILE))) return;
        Map<String, Object> stage = new LinkedHashMap<>();
        stage.put("role", "reviewer");
        stage.put("round", number);
        copy(stage, intent, "profile", "declaredModel", "startedAt");
        if (accepted && regular(round.resolve("receipt.json"))) {
            Map<String, Object> receipt = readObject(round.resolve("receipt.json"));
            if (PlanReviewStore.isSealedReceipt(round, receipt) && receipt.get("payload") instanceof Map<?, ?> payload) {
                copy(stage, receipt, "profile", "declaredModel", "requestedModel", "sessionModel",
                        "sessionModelSource", "modelReported", "provenanceStatus");
                copy(stage, payload, "verdict", "severity", "reason", "amendment", "objection", "abstention");
            }
        }
        timeline.add(stage);
    }

    private static void addAuthor(List<Map<String, Object>> timeline, Path round, boolean published) throws IOException {
        Map<String, Object> intent = readObject(round.resolve(PlanReviewBundle.AUTHOR_INTENT_FILE));
        Map<String, Object> response = readObject(round.resolve(PlanReviewBundle.AUTHOR_RECEIPT_FILE));
        if (intent.isEmpty() && response.isEmpty()) return;
        Map<String, Object> stage = new LinkedHashMap<>();
        stage.put("role", "author");
        stage.put("round", 2);
        copy(stage, intent, "profile", "declaredModel", "startedAt");
        copy(stage, response, "action");
        if (published) {
            copy(stage, PlanReviewStore.publishedAuthorModel(round),
                    "requestedModel", "sessionModel", "sessionModelSource", "modelReported", "provenanceStatus");
        }
        if (response.get("responses") instanceof List<?> responses) {
            List<Map<String, Object>> findings = new ArrayList<>();
            for (Object value : responses) {
                if (!(value instanceof Map<?, ?> finding)) continue;
                Map<String, Object> projected = new LinkedHashMap<>();
                copy(projected, finding, "findingId", "rationale", "disposition");
                findings.add(projected);
            }
            stage.put("responses", findings);
        }
        timeline.add(stage);
    }

    private static void copy(Map<String, Object> target, Map<?, ?> source, String... keys) {
        for (String key : keys) {
            Object value = source.get(key);
            if (value instanceof String || value instanceof Number || value instanceof Boolean) target.put(key, value);
        }
    }

    private static boolean safeRunId(String runId) {
        return runId != null && runId.matches(PlanReviewBundle.RUN_ID_REGEX) && !runId.contains("..");
    }

    private static boolean reviewDirectory(Path run) {
        Path review = run.resolve("plan-review");
        return directory(run) && directory(review) && regular(review.resolve("manifest.json"))
                && !Files.isSymbolicLink(review.resolve(PlanReviewBundle.LOCK_NAME))
                && safeRound(review.resolve("round-1")) && safeRound(review.resolve("round-2"));
    }

    private static boolean safeRound(Path round) {
        if (!Files.exists(round, LinkOption.NOFOLLOW_LINKS)) return true;
        if (!directory(round) || Files.isSymbolicLink(round.resolve("input"))) return false;
        return STATUS_FILES.stream().noneMatch(name -> Files.isSymbolicLink(round.resolve(name)))
                && noLinkedEntries(round.resolve("conflicts")) && noLinkedEntries(round.resolve("diagnostics"));
    }

    private static boolean noLinkedEntries(Path path) {
        if (Files.isSymbolicLink(path)) return false;
        if (!directory(path)) return true;
        try (Stream<Path> entries = Files.list(path)) {
            return entries.noneMatch(Files::isSymbolicLink);
        } catch (IOException unreadable) {
            return false;
        }
    }

    private static boolean directory(Path path) {
        return Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS);
    }

    private static boolean regular(Path path) {
        return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS);
    }

    private static Map<String, Object> readObject(Path file) throws IOException {
        byte[] bytes = readBytes(file);
        if (bytes.length == 0 || bytes.length > MAX_TEXT) return Map.of();
        try {
            return Json.parseObjectStrictUtf8(bytes);
        } catch (Json.JsonException malformed) {
            return Map.of();
        }
    }

    private record Bounded(String text, boolean truncated) {
        private static final Bounded EMPTY = new Bounded("", false);
    }

    private static Bounded readLimited(Path file) throws IOException {
        byte[] bytes = readBytes(file);
        return new Bounded(new String(bytes, 0, Math.min(bytes.length, MAX_TEXT), StandardCharsets.UTF_8),
                bytes.length > MAX_TEXT);
    }

    private static byte[] readBytes(Path file) throws IOException {
        if (!regular(file)) return new byte[0];
        try (var in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            return in.readNBytes(MAX_TEXT + 1);
        }
    }

    static final class NotFound extends RuntimeException {}
}
