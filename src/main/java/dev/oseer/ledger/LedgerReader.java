package dev.oseer.ledger;

import dev.oseer.core.Maps;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Aggregates append-only run evidence without mutating or trusting model output.
 * Delegates per-call/telemetry/failover accounting to {@link LedgerMetrics}.
 */
public final class LedgerReader {

    private static final Set<String> CORPUS_ONLY_EVENTS = Set.of(
            "authority_denied", "run_prepared", "run_reserved", "vendor_attempt");

    private static List<Map<String, Object>> localView(List<Map<String, Object>> events) {
        return localView(events, false);
    }

    private static List<Map<String, Object>> localView(List<Map<String, Object>> events,
                                                        boolean includeAttempts) {
        List<Map<String, Object>> visible = new ArrayList<>(events.size());
        for (Map<String, Object> event : events) {
            Object type = event.get("type");
            if (type == null || !CORPUS_ONLY_EVENTS.contains(String.valueOf(type))
                    || (includeAttempts && "vendor_attempt".equals(type))) {
                visible.add(event);
            }
        }
        return visible;
    }

    public Map<String, Object> summarize(Path projectRoot) throws IOException {
        Path runs = projectRoot.resolve(".oseer/runs");
        List<Map<String, Object>> runRows = new ArrayList<>();
        LedgerMetrics metrics = new LedgerMetrics();
        long passed = 0;
        long failed = 0;
        List<JsonlDiagnostics.Skip> skipped = new ArrayList<>();
        if (Files.isDirectory(runs)) {
            try (var directories = Files.list(runs)) {
                for (Path run : directories.filter(Files::isDirectory)
                        .sorted(Comparator.comparing(Path::toString)).toList()) {
                    String label = ".oseer/runs/" + run.getFileName() + "/evidence.jsonl";
                    JsonlDiagnostics.Read read = JsonlDiagnostics.read(run.resolve("evidence.jsonl"), label);
                    skipped.addAll(read.skipped());
                    List<Map<String, Object>> events = localView(read.rows());
                    String verdict = "no_evidence";
                    for (Map<String, Object> event : events) {
                        if (event.get("ok") instanceof Boolean ok) verdict = ok ? "passed" : "failed";
                    }
                    if ("passed".equals(verdict)) passed++;
                    else if ("failed".equals(verdict)) failed++;
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("run_id", run.getFileName().toString());
                    row.put("verdict", verdict);
                    row.put("events", (long) events.size());
                    runRows.add(row);
                    metrics.accept(localView(read.rows(), true));
                }
            }
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("schema_version", 1L);
        summary.put("run_count", (long) runRows.size());
        summary.put("passed", passed);
        summary.put("failed", failed);
        summary.put("runs", runRows);
        summary.put("metrics", metrics.toMap());
        metrics.markAmbiguous(summary);
        summary.put("future_dimensions", List.of("vendor", "model", "duration_ms", "cost_usd",
                "fix_attempts", "review_findings", "human_decision"));
        markIncomplete(summary, skipped);
        return summary;
    }

    /** Same accounting for a bounded, confined dashboard read. Does not expose raw events. */
    public static Map<String, Object> summarizeRecords(List<Map<String, Object>> events) {
        LedgerMetrics metrics = new LedgerMetrics();
        metrics.accept(localView(events, true));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("metrics", metrics.toMap());
        result.put("settings", metrics.settingRows());
        result.put("calls", metrics.callTrace());
        metrics.markAmbiguous(result);
        return result;
    }

    public Map<String, Object> summarizeCorpus(Path home, String projectId) throws IOException {
        boolean unknownIdentity = projectId == null || projectId.isBlank();
        List<Map<String, Object>> events = new ArrayList<>();
        List<JsonlDiagnostics.Skip> skipped = new ArrayList<>();
        Path ledgerDir = home == null ? null : HomeCorpus.directory(home);
        Path segments = ledgerDir == null ? null : ledgerDir.resolve(HomeCorpus.SEGMENTS);
        if (segments != null && Files.isDirectory(segments)) {
            try (var files = Files.list(segments)) {
                List<Path> ordered = files.filter(path -> path.getFileName().toString().endsWith(".jsonl"))
                        .sorted(Comparator.comparing(Path::toString))
                        .toList();
                for (Path file : ordered) {
                    String label = HomeCorpus.SEGMENTS + "/" + file.getFileName();
                    JsonlDiagnostics.Read read = JsonlDiagnostics.read(file, label);
                    skipped.addAll(read.skipped());
                    for (Map<String, Object> row : read.rows()) {
                        if (matchesProject(row, projectId, unknownIdentity)) events.add(row);
                    }
                }
            }
        }
        if (ledgerDir != null) {
            skipped.addAll(CorpusImportReceipts.unresolvedSkips(
                    ledgerDir.resolve(CorpusImport.IMPORTS), projectId));
        }
        LedgerMetrics metrics = new LedgerMetrics();
        metrics.acceptCorpus(events);
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("schema_version", 1L);
        summary.put("source", "corpus");
        summary.put("project_id", unknownIdentity ? null : projectId);
        summary.putAll(identityOf(events));
        summary.put("outcomes", outcomesOf(events));
        summary.put("metrics", metrics.toMap());
        if (metrics.ambiguousCoverage() > 0) {
            summary.put("ambiguous_coverage", metrics.ambiguousCoverage());
            summary.put("incomplete", Boolean.TRUE);
            LedgerMetrics.withholdExactSpend(summary);
        }
        markIncomplete(summary, skipped);
        return summary;
    }

    private static boolean matchesProject(Map<String, Object> row, String projectId, boolean unknownIdentity) {
        String id = LedgerMetrics.text(row.get("project_id"));
        boolean rowUnknown = id == null || id.isBlank();
        return unknownIdentity ? rowUnknown : projectId.equals(id);
    }

    private static void markIncomplete(Map<String, Object> summary, List<JsonlDiagnostics.Skip> skipped) {
        if (skipped == null || skipped.isEmpty()) return;
        summary.put("incomplete", Boolean.TRUE);
        summary.put("skipped", JsonlDiagnostics.skippedMap(skipped));
        LedgerMetrics.withholdExactSpend(summary);
    }

    private static Map<String, Object> identityOf(List<Map<String, Object>> events) {
        Map<String, Instance> byId = new LinkedHashMap<>();
        long unknown = 0;
        for (Map<String, Object> event : events) {
            String id = LedgerMetrics.text(event.get("run_instance_id"));
            if (id == null || id.isBlank()) {
                unknown++;
                continue;
            }
            Instance instance = byId.computeIfAbsent(id, Instance::new);
            instance.events++;
            Object operator = event.get("operator_run_id");
            if (operator == null) operator = event.get("run_id");
            if (operator != null) instance.operatorRunId = String.valueOf(operator);
            Object parent = event.get("parent_run_instance_id");
            if (parent != null && !String.valueOf(parent).isBlank()) {
                instance.parent = String.valueOf(parent);
            }
        }
        Map<String, List<String>> members = new LinkedHashMap<>();
        for (String id : byId.keySet()) {
            String root = rootOf(id, byId);
            members.computeIfAbsent(root, key -> new ArrayList<>()).add(id);
        }
        Map<String, Object> instances = new LinkedHashMap<>();
        instances.put("count", (long) byId.size());
        instances.put("unknown_count", unknown);
        instances.put("ids", List.copyOf(byId.keySet()));

        Map<String, Object> lineages = new LinkedHashMap<>();
        lineages.put("count", (long) members.size());
        lineages.put("roots", List.copyOf(members.keySet()));
        lineages.put("members", members);

        Map<String, Object> identity = new LinkedHashMap<>();
        identity.put("run_instances", instances);
        identity.put("lineages", lineages);
        return identity;
    }

    private static String rootOf(String id, Map<String, Instance> byId) {
        Set<String> seen = new LinkedHashSet<>();
        String current = id;
        while (current != null && byId.containsKey(current)) {
            if (!seen.add(current)) break;
            String parent = byId.get(current).parent;
            if (parent == null || !byId.containsKey(parent)) return current;
            current = parent;
        }
        return current;
    }

    private static Map<String, Object> outcomesOf(List<Map<String, Object>> events) {
        long roleKnown = 0, roleUnknown = 0, roleTrue = 0, roleFalse = 0;
        long workflowKnown = 0, workflowUnknown = 0;
        Map<String, Long> workflowBy = new LinkedHashMap<>();
        long humanKnown = 0, humanUnknown = 0, humanTrue = 0, humanFalse = 0;

        for (Map<String, Object> event : events) {
            String type = LedgerMetrics.text(event.get("type"));
            Map<String, Object> outcomes = Maps.copyMap(event.get("outcomes"));
            if ("role_run".equals(type)) {
                Object ok = outcomes.get("role_ok");
                if (ok == null) ok = event.get("ok");
                if (ok instanceof Boolean value) {
                    roleKnown++;
                    if (value) roleTrue++;
                    else roleFalse++;
                } else {
                    roleUnknown++;
                }
            }
            if ("task_run".equals(type) || "task_dry_run".equals(type)) {
                Object workflow = outcomes.get("workflow_outcome");
                if (workflow == null) workflow = event.get("reason");
                if (workflow == null) workflow = event.get("next_action");
                if (workflow != null) {
                    workflowKnown++;
                    LedgerMetrics.increment(workflowBy, String.valueOf(workflow));
                } else {
                    workflowUnknown++;
                }
            }
            if ("human_decision".equals(type)) {
                Object accept = outcomes.get("human_accept");
                if (accept instanceof Boolean value) {
                    humanKnown++;
                    if (value) humanTrue++;
                    else humanFalse++;
                } else {
                    String decision = LedgerMetrics.text(event.get("decision"));
                    if (decision == null) {
                        humanUnknown++;
                    } else {
                        humanKnown++;
                        if ("accept".equals(decision) || "approved".equals(decision)) humanTrue++;
                        else humanFalse++;
                    }
                }
            }
        }
        Map<String, Object> role = LedgerMetrics.counts(roleKnown, roleUnknown);
        role.put("true", roleTrue);
        role.put("false", roleFalse);
        Map<String, Object> workflow = LedgerMetrics.counts(workflowKnown, workflowUnknown);
        workflow.put("by_value", workflowBy);
        Map<String, Object> human = LedgerMetrics.counts(humanKnown, humanUnknown);
        human.put("true", humanTrue);
        human.put("false", humanFalse);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("role_ok", role);
        result.put("workflow_outcome", workflow);
        result.put("human_accept", human);
        return result;
    }

    private static final class Instance {
        final String id;
        String operatorRunId;
        String parent;
        long events;

        Instance(String id) { this.id = id; }
    }
}
