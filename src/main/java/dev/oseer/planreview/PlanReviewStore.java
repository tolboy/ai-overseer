package dev.oseer.planreview;

import dev.oseer.json.Json;
import dev.oseer.json.JsonFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Atomic immutable storage for single-Markdown {@code oseer plan-review} runs.
 *
 * <p>All export and import mutations serialize on a lock file <em>inside</em> the run's
 * {@code plan-review} directory (by passing a file inside that directory to
 * {@link JsonFile#underExclusiveLock}, never the directory itself). An export is invisible to
 * import until {@code export-ready.json} is published atomically as the final step. Import always
 * validates against the run's saved snapshot, rubric, and schema — never the current CLI bundle.
 */
public final class PlanReviewStore {

    public record ExportRequest(
            Path projectRoot,
            String runId,
            Path planFile,
            String goal,
            String targetScope,
            String authorClaim,
            List<String> extraEvidenceRefs,
            int maxRounds,
            Instant now) {}

    public record ImportRequest(
            Path projectRoot,
            String runId,
            Path responseFile,
            String reviewerClaim,
            Instant now) {}

    public record OperationResult(
            boolean ok,
            String code,
            String message,
            Map<String, Object> report) {}

    private PlanReviewStore() {}

    public static OperationResult exportManual(ExportRequest request) throws IOException {
        return exportManual(request, PlanReviewBundle.bundledStructuralSchemaBytes());
    }

    /** Export using explicit structural schema bytes (used by tests verifying saved-schema pinning). */
    public static OperationResult exportManual(ExportRequest request, byte[] schemaBytes) throws IOException {
        return exportInto(request, null, "manual", schemaBytes);
    }

    static Path resolveRunDir(Path projectRoot, Path storeRoot, String runId) {
        if (storeRoot != null) {
            return storeRoot.toAbsolutePath().normalize().resolve(runId);
        }
        return projectRoot.toAbsolutePath().normalize().resolve(".oseer").resolve("runs").resolve(runId);
    }

    static OperationResult exportInto(ExportRequest request, Path storeRoot, String mode,
                                      byte[] schemaBytes) throws IOException {
        if (schemaBytes == null || schemaBytes.length == 0) {
            throw new IllegalArgumentException("schema bytes must not be empty");
        }
        PlanReviewBundle.requireValidRunId(request.runId());
        if (request.maxRounds() < 1 || request.maxRounds() > 2) {
            throw new IllegalArgumentException("--max-rounds must be 1 or 2");
        }
        if (request.planFile() == null || !Files.isRegularFile(request.planFile())) {
            return fail("plan_file_not_found", "plan file not found: " + request.planFile(), request.runId());
        }
        byte[] planBytes = Files.readAllBytes(request.planFile());
        if (planBytes.length == 0) {
            return fail("plan_file_empty", "plan file is empty: " + request.planFile(), request.runId());
        }
        String planText;
        try {
            planText = PlanReviewBundle.decodeStrictUtf8(planBytes, "plan file");
        } catch (IllegalArgumentException invalidUtf8) {
            return fail("plan_invalid_utf8", invalidUtf8.getMessage(), request.runId());
        }
        if (planText.isBlank()) {
            return fail("plan_file_empty", "plan file contains only whitespace: " + request.planFile(), request.runId());
        }

        Path runDir = resolveRunDir(request.projectRoot(), storeRoot, request.runId());
        Path planReviewDir = runDir.resolve("plan-review");
        Path lockAnchor = planReviewDir.resolve("manifest.json");
        Instant timestamp = request.now() == null ? Instant.now() : request.now();

        String targetScope = request.targetScope() == null || request.targetScope().isBlank()
                ? PlanReviewBundle.DEFAULT_TARGET_SCOPE : request.targetScope().strip();
        String goal = request.goal() == null ? "" : request.goal().strip();
        List<String> inventory = PlanReviewBundle.normalizeInventory(request.extraEvidenceRefs());
        String planFilename = request.planFile().getFileName().toString();
        String expectedTransport = mode == null || mode.isBlank() ? "manual" : mode;

        return JsonFile.underExclusiveLock(lockAnchor, PlanReviewBundle.LOCK_NAME, () -> {
            Path roundDir = planReviewDir.resolve("round-1");
            if (Files.exists(lockAnchor)
                    || Files.exists(roundDir.resolve(PlanReviewBundle.READY_FILE))
                    || Files.exists(roundDir.resolve("assignment.json"))
                    || Files.exists(runDir.resolve("run.json"))) {
                return fail("run_id_exists",
                        "run id '" + request.runId() + "' already exists; choose a new --run-id",
                        request.runId());
            }

            // Reserve the run directory immediately inside the lock before writing round artifacts.
            Map<String, Object> runManifest = new LinkedHashMap<>();
            runManifest.put("schemaVersion", (long) PlanReviewBundle.SCHEMA_VERSION);
            runManifest.put("protocolVersion", (long) PlanReviewBundle.PROTOCOL_VERSION);
            runManifest.put("runId", request.runId());
            runManifest.put("currentRound", 1L);
            runManifest.put("maxRounds", (long) request.maxRounds());
            runManifest.put("mode", expectedTransport);
            runManifest.put("r2Funded", false);
            runManifest.put("createdAt", timestamp.toString());
            try {
                JsonFile.writeOnceBytesAtomically(lockAnchor, PlanReviewBundle.canonicalJsonBytes(runManifest));
            } catch (FileAlreadyExistsException race) {
                return fail("run_id_exists",
                        "run id '" + request.runId() + "' already exists; choose a new --run-id",
                        request.runId());
            }

            String revisionHash = PlanReviewBundle.sha256Hex(planBytes);
            String schemaHash = PlanReviewBundle.sha256Hex(schemaBytes);

            Map<String, Object> rubric = PlanReviewBundle.buildRubric(
                    PlanReviewBundle.DECISION_ID, revisionHash, targetScope, request.maxRounds());
            byte[] rubricBytes = PlanReviewBundle.canonicalJsonBytes(rubric);
            String rubricHash = PlanReviewBundle.sha256Hex(rubricBytes);

            Map<String, Object> contextManifest = PlanReviewBundle.buildContextManifest(
                    request.runId(), 1, PlanReviewBundle.DECISION_ID, targetScope, goal,
                    planFilename, revisionHash, rubricHash, schemaHash, inventory);
            byte[] contextManifestBytes = PlanReviewBundle.canonicalJsonBytes(contextManifest);
            String contextHash = PlanReviewBundle.sha256Hex(contextManifestBytes);

            String assignmentId = PlanReviewBundle.opaqueAssignmentId(request.runId(), 1, contextHash);
            Map<String, Object> assignment = PlanReviewBundle.buildAssignment(
                    request.runId(), 1, assignmentId, PlanReviewBundle.DECISION_ID,
                    revisionHash, rubricHash, contextHash, targetScope, expectedTransport, inventory);
            byte[] assignmentBytes = PlanReviewBundle.canonicalJsonBytes(assignment);
            String assignmentHash = PlanReviewBundle.sha256Hex(assignmentBytes);

            Map<String, Object> origin = new LinkedHashMap<>();
            origin.put("schemaVersion", (long) PlanReviewBundle.SCHEMA_VERSION);
            origin.put("sourceFilename", planFilename);
            if (request.authorClaim() != null && !request.authorClaim().isBlank()) {
                origin.put("declaredAuthor", request.authorClaim().strip());
            }
            byte[] originBytes = PlanReviewBundle.canonicalJsonBytes(origin);
            String originHash = PlanReviewBundle.sha256Hex(originBytes);

            String promptText = PlanReviewBundle.renderBlindPrompt(
                    planText, goal, targetScope, assignment, inventory, rubric);
            byte[] promptBytes = promptText.getBytes(StandardCharsets.UTF_8);
            String promptHash = PlanReviewBundle.sha256Hex(promptBytes);

            Path planSnapshotPath = roundDir.resolve("input").resolve("plan.md");
            Path rubricPath = roundDir.resolve("rubric.json");
            Path schemaPath = roundDir.resolve("schema.json");
            Path contextManifestPath = roundDir.resolve("context-manifest.json");
            Path assignmentPath = roundDir.resolve("assignment.json");
            Path originPath = roundDir.resolve("origin.json");
            Path promptPath = roundDir.resolve("prompt.md");

            JsonFile.writeOnceBytesAtomically(planSnapshotPath, planBytes);
            JsonFile.writeOnceBytesAtomically(rubricPath, rubricBytes);
            JsonFile.writeOnceBytesAtomically(schemaPath, schemaBytes);
            JsonFile.writeOnceBytesAtomically(contextManifestPath, contextManifestBytes);
            JsonFile.writeOnceBytesAtomically(assignmentPath, assignmentBytes);
            JsonFile.writeOnceBytesAtomically(originPath, originBytes);
            JsonFile.writeOnceBytesAtomically(promptPath, promptBytes);

            // Publish readiness marker LAST so import never sees a half-written export.
            Map<String, Object> ready = new LinkedHashMap<>();
            ready.put("schemaVersion", (long) PlanReviewBundle.SCHEMA_VERSION);
            ready.put("protocolVersion", (long) PlanReviewBundle.PROTOCOL_VERSION);
            ready.put("runId", request.runId());
            ready.put("round", 1L);
            ready.put("exportedAt", timestamp.toString());
            Map<String, Object> files = new LinkedHashMap<>();
            files.put("input/plan.md", revisionHash);
            files.put("rubric.json", rubricHash);
            files.put("schema.json", schemaHash);
            files.put("context-manifest.json", contextHash);
            files.put("assignment.json", assignmentHash);
            files.put("origin.json", originHash);
            files.put("prompt.md", promptHash);
            ready.put("files", files);
            Path readyPath = roundDir.resolve(PlanReviewBundle.READY_FILE);
            JsonFile.writeOnceBytesAtomically(readyPath, PlanReviewBundle.canonicalJsonBytes(ready));

            PlanReviewEvaluator.Evaluation evaluation = PlanReviewEvaluator.evaluate(
                    new PlanReviewEvaluator.Input(true, false, List.of(), 0, 1, request.maxRounds(), false));
            BriefPaths briefs = writeBriefs(
                    roundDir, request.runId(), 1, contextManifest, assignment, origin, evaluation, List.of(), List.of());

            Map<String, Object> report = new LinkedHashMap<>();
            report.put("ok", true);
            report.put("code", "exported");
            report.put("run_id", request.runId());
            report.put("round", 1L);
            report.put("status", evaluation.status().name());
            report.put("assignment_id", assignmentId);
            report.put("decision_id", PlanReviewBundle.DECISION_ID);
            report.put("revision_hash", revisionHash);
            report.put("rubric_hash", rubricHash);
            report.put("context_hash", contextHash);
            report.put("prompt_file", promptPath.toString());
            report.put("assignment_file", assignmentPath.toString());
            report.put("brief_markdown", briefs.markdown().toString());
            report.put("brief_json", briefs.json().toString());
            report.put("next_action", "Paste prompt_file into an independent reviewer, save the JSON reply, "
                    + "then run: oseer plan-review import --run-id " + request.runId() + " --response <file.json>");
            return new OperationResult(true, "exported", null, report);
        });
    }

    public static OperationResult importManual(ImportRequest request) throws IOException {
        PlanReviewBundle.requireValidRunId(request.runId());
        if (request.responseFile() == null || !Files.isRegularFile(request.responseFile())) {
            return fail("response_file_not_found", "response file not found: " + request.responseFile(), request.runId());
        }
        byte[] rawResponse = Files.readAllBytes(request.responseFile());
        Path projectRoot = request.projectRoot().toAbsolutePath().normalize();
        Path planReviewDir = projectRoot.resolve(".oseer").resolve("runs").resolve(request.runId()).resolve("plan-review");
        Path lockAnchor = planReviewDir.resolve("manifest.json");
        if (!Files.exists(planReviewDir)) {
            return fail("run_not_found", "plan-review run not found: " + request.runId(), request.runId());
        }
        Instant timestamp = request.now() == null ? Instant.now() : request.now();

        try (var guard = PlanReviewCliAdapter.tryDispatchLock(planReviewDir)) {
            if (guard == null) {
                return fail("dispatch_active", "wait for the active plan-review dispatch before importing", request.runId());
            }
            return importUnderLock(request, rawResponse, planReviewDir, lockAnchor, timestamp);
        }
    }

    private static OperationResult importUnderLock(ImportRequest request, byte[] rawResponse,
            Path planReviewDir, Path lockAnchor, Instant timestamp) throws IOException {
        return JsonFile.underExclusiveLock(lockAnchor, PlanReviewBundle.LOCK_NAME, () -> {
            Path roundDir = planReviewDir.resolve("round-1");
            LoadedExport loaded = loadVerifiedExport(roundDir, request.runId());
            if (!loaded.ok()) {
                return fail(loaded.errorCode(), loaded.errorMessage(), request.runId());
            }
            quarantineUnsealedReceipts(roundDir);

            List<Map<String, Object>> existingReceipts = loadAcceptedReceipts(roundDir);
            List<Map<String, Object>> diagnostics = loadDiagnostics(roundDir);
            int maxRounds = loaded.maxRounds();

            ReviewResponseValidator.Result validation = ReviewResponseValidator.validateRawBytes(
                    rawResponse, loaded.savedSchema(), loaded.expectedAssignment());

            if (!validation.valid()) {
                Map<String, Object> diagnostic = new LinkedHashMap<>();
                diagnostic.put("importedAt", timestamp.toString());
                diagnostic.put("layer", validation.layer());
                diagnostic.put("rawBytesSha256", PlanReviewBundle.sha256Hex(rawResponse));
                diagnostic.put("errors", validation.errors());
                saveDiagnostic(roundDir, diagnostics.size() + 1, diagnostic);
                diagnostics = loadDiagnostics(roundDir);

                PlanReviewEvaluator.Evaluation evaluation = PlanReviewEvaluator.evaluate(
                        new PlanReviewEvaluator.Input(true, false, existingReceipts, diagnostics.size(),
                                1, maxRounds, r2Funded(planReviewDir)),
                        blockingSeverities(loaded));
                BriefPaths briefs = writeBriefs(roundDir, request.runId(), 1,
                        loaded.contextManifest(), loaded.assignment(), loaded.origin(),
                        evaluation, existingReceipts, diagnostics);

                String code = "import_invalid_" + validation.layer();
                Map<String, Object> report = new LinkedHashMap<>();
                report.put("ok", false);
                report.put("code", code);
                report.put("message", "imported response failed " + validation.layer() + " validation");
                report.put("run_id", request.runId());
                report.put("round", 1L);
                report.put("layer", validation.layer());
                report.put("errors", validation.errors());
                report.put("status", evaluation.status().name());
                report.put("reason", evaluation.reason());
                report.put("brief_markdown", briefs.markdown().toString());
                report.put("brief_json", briefs.json().toString());
                return new OperationResult(false, code, String.valueOf(report.get("message")), report);
            }

            Map<String, Object> parsed = validation.parsed();
            String canonicalSha = PlanReviewBundle.canonicalPayloadSha256(parsed);
            String rawSha = PlanReviewBundle.sha256Hex(rawResponse);

            String publishNonce = PlanReviewBundle.newPublishNonce();
            Map<String, Object> envelope = buildManualReceiptEnvelope(
                    request.runId(), 1, parsed, canonicalSha, rawSha, request.reviewerClaim(),
                    timestamp, loaded.origin(), publishNonce);
            byte[] envelopeBytes = PlanReviewBundle.canonicalJsonBytes(envelope);
            String importAction;
            boolean alreadyInConflict = existingReceipts.size() > 1;
            boolean matchesSaved = existingReceipts.stream()
                    .anyMatch(r -> canonicalSha.equals(r.get("canonicalPayloadSha256")));
            if (!matchesSaved) recordPublication(roundDir, envelope);

            if (existingReceipts.isEmpty()) {
                JsonFile.writeOnceBytesAtomically(roundDir.resolve("receipt.json"), envelopeBytes);
                importAction = "accepted";
            } else if (alreadyInConflict) {
                if (!matchesSaved) {
                    Path conflictFile = roundDir.resolve("conflicts")
                            .resolve("receipt-" + canonicalSha + ".json");
                    JsonFile.writeOnceBytesAtomically(conflictFile, envelopeBytes);
                    importAction = "conflict_recorded";
                } else {
                    importAction = "conflict_retained";
                }
            } else if (matchesSaved) {
                importAction = "idempotent_duplicate";
            } else {
                Path conflictFile = roundDir.resolve("conflicts")
                        .resolve("receipt-" + canonicalSha + ".json");
                JsonFile.writeOnceBytesAtomically(conflictFile, envelopeBytes);
                importAction = "conflict_recorded";
            }

            List<Map<String, Object>> currentReceipts = loadAcceptedReceipts(roundDir);
            PlanReviewEvaluator.Evaluation evaluation = PlanReviewEvaluator.evaluate(
                    new PlanReviewEvaluator.Input(true, false, currentReceipts, diagnostics.size(),
                            1, maxRounds, r2Funded(planReviewDir)),
                    blockingSeverities(loaded));
            BriefPaths briefs = writeBriefs(roundDir, request.runId(), 1,
                    loaded.contextManifest(), loaded.assignment(), loaded.origin(),
                    evaluation, currentReceipts, diagnostics);

            boolean conflict = evaluation.conflict();
            Map<String, Object> report = new LinkedHashMap<>();
            report.put("ok", !conflict);
            report.put("code", conflict ? "receipt_conflict" : importAction);
            report.put("import_action", importAction);
            report.put("run_id", request.runId());
            report.put("round", 1L);
            report.put("status", evaluation.status().name());
            report.put("reason", evaluation.reason());
            report.put("conflict", conflict);
            report.put("canonical_payload_sha256", canonicalSha);
            report.put("receipt_count", (long) currentReceipts.size());
            report.put("evaluation", evaluation.toMap());
            report.put("brief_markdown", briefs.markdown().toString());
            report.put("brief_json", briefs.json().toString());
            if (conflict) {
                report.put("message", "conflicting valid receipt detected for assignment "
                        + loaded.expectedAssignment().assignmentId());
            }
            return new OperationResult(!conflict, String.valueOf(report.get("code")),
                    conflict ? String.valueOf(report.get("message")) : null, report);
        });
    }

    public static OperationResult status(Path projectRoot, String runId) throws IOException {
        return status(projectRoot, null, runId);
    }

    public static OperationResult status(Path projectRoot, Path storeRoot, String runId) throws IOException {
        PlanReviewBundle.requireValidRunId(runId);
        Path planReviewDir = resolveRunDir(projectRoot, storeRoot, runId).resolve("plan-review");
        Path lockAnchor = planReviewDir.resolve("manifest.json");
        if (!Files.exists(planReviewDir)) {
            return fail("run_not_found", "plan-review run not found: " + runId, runId);
        }
        return JsonFile.underExclusiveLock(lockAnchor, PlanReviewBundle.LOCK_NAME, () -> {
            Path round2Dir = planReviewDir.resolve("round-2");
            boolean hasRound2 = Files.isRegularFile(round2Dir.resolve(PlanReviewBundle.READY_FILE));
            int activeRound = hasRound2 ? 2 : 1;
            Path roundDir = hasRound2 ? round2Dir : planReviewDir.resolve("round-1");

            // Before the R2 export is published, its author intent/response describes the handoff.
            boolean responseAwaitingPublication = Files.isRegularFile(
                    round2Dir.resolve(PlanReviewBundle.AUTHOR_RECEIPT_FILE));
            if (!hasRound2 && (hasUnsettledAuthorIntent(round2Dir) || responseAwaitingPublication)) {
                List<Map<String, Object>> diag = loadDiagnostics(round2Dir);
                PlanReviewEvaluator.Evaluation holdEval = PlanReviewEvaluator.evaluate(
                        new PlanReviewEvaluator.Input(true, true, List.of(), diag.size(), 2, 2, false));
                Map<String, Object> report = new LinkedHashMap<>();
                report.put("ok", true);
                report.put("code", "ok");
                report.put("run_id", runId);
                report.put("round", 2L);
                report.put("status", holdEval.status().name());
                report.put("reason", responseAwaitingPublication
                        ? "author_response_awaiting_export" : "author_intent_without_terminal_response");
                report.put("conflict", false);
                report.put("receipt_count", 0L);
                report.put("evaluation", holdEval.toMap());
                return new OperationResult(true, "ok", null, report);
            }

            LoadedExport loaded = loadVerifiedExport(roundDir, runId);
            if (!loaded.ok()) {
                return fail(loaded.errorCode(), loaded.errorMessage(), runId);
            }
            List<Map<String, Object>> receipts = loadAcceptedReceipts(roundDir);
            List<Map<String, Object>> diagnostics = loadDiagnostics(roundDir);
            boolean pendingIntent = (receipts.isEmpty() && Files.isRegularFile(
                    roundDir.resolve(PlanReviewBundle.INTENT_FILE))) || hasUnsettledAuthorIntent(roundDir);
            PlanReviewEvaluator.Evaluation evaluation = PlanReviewEvaluator.evaluate(
                    new PlanReviewEvaluator.Input(true, pendingIntent, receipts, diagnostics.size(),
                            activeRound, loaded.maxRounds(), r2Funded(planReviewDir)),
                    blockingSeverities(loaded));

            Map<String, Object> report = new LinkedHashMap<>();
            report.put("ok", true);
            report.put("code", "ok");
            report.put("run_id", runId);
            report.put("round", (long) activeRound);
            report.put("status", evaluation.status().name());
            report.put("reason", evaluation.reason());
            report.put("conflict", evaluation.conflict());
            report.put("receipt_count", (long) receipts.size());
            if (receipts.size() == 1) copyModelReport(report, receipts.getFirst());
            if (activeRound == 2) copyAuthorModelReport(report, roundDir);
            report.put("revision_hash", loaded.expectedAssignment().revisionHash());
            report.put("context_hash", loaded.expectedAssignment().contextHash());
            report.put("evaluation", evaluation.toMap());
            report.put("brief_markdown", roundDir.resolve("decision-brief.md").toString());
            report.put("brief_json", roundDir.resolve("decision-brief.json").toString());
            return new OperationResult(true, "ok", null, report);
        });
    }

    static void copyModelReport(Map<String, Object> report, Map<String, Object> receipt) {
        Map.of("requestedModel", "model_requested", "sessionModel", "model_session",
                "sessionModelSource", "model_session_source", "modelReported", "model_reported",
                "provenanceStatus", "provenance_status", "assurance", "assurance")
                .forEach((field, label) -> {
                    if (receipt.get(field) instanceof String value) report.put(label, value);
                });
    }

    static void copyAuthorModelReport(Map<String, Object> report, Path roundDir) throws IOException {
        Map<String, Object> fields = new LinkedHashMap<>();
        copyModelReport(fields, publishedAuthorModel(roundDir));
        fields.forEach((name, value) -> report.put("author_" + name, value));
    }

    public static Map<String, Object> publishedAuthorModel(Path roundDir) throws IOException {
        Path model = roundDir.resolve(PlanReviewBundle.AUTHOR_MODEL_FILE);
        Path ready = roundDir.resolve(PlanReviewBundle.READY_FILE);
        if (!Files.isRegularFile(model, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(ready, LinkOption.NOFOLLOW_LINKS)) return Map.of();
        try {
            Map<String, Object> published = Json.parseObjectStrictUtf8(Files.readAllBytes(ready));
            if (!(published.get("files") instanceof Map<?, ?> files)
                    || !(files.get(PlanReviewBundle.AUTHOR_MODEL_FILE) instanceof String expected)) return Map.of();
            byte[] bytes = Files.readAllBytes(model);
            return expected.equals(PlanReviewBundle.sha256Hex(bytes))
                    ? Json.parseObjectStrictUtf8(bytes) : Map.of();
        } catch (Json.JsonException unavailable) {
            return Map.of();
        }
    }

    static boolean hasUnsettledAuthorIntent(Path roundDir) {
        return Files.isRegularFile(roundDir.resolve(PlanReviewBundle.AUTHOR_INTENT_FILE))
                && !Files.isRegularFile(roundDir.resolve(PlanReviewBundle.AUTHOR_RECEIPT_FILE));
    }

    record LoadedExport(
            boolean ok,
            String errorCode,
            String errorMessage,
            Object savedSchema,
            Map<String, Object> contextManifest,
            Map<String, Object> assignment,
            Map<String, Object> origin,
            ReviewResponseValidator.ExpectedAssignment expectedAssignment,
            int maxRounds,
            Set<String> blockingAmendSeverities) {}

    @SuppressWarnings("unchecked")
    static LoadedExport loadVerifiedExport(Path roundDir, String runId) throws IOException {
        Path readyPath = roundDir.resolve(PlanReviewBundle.READY_FILE);
        if (!Files.isRegularFile(readyPath)) {
            return new LoadedExport(false, "export_incomplete",
                    "export is incomplete (missing " + PlanReviewBundle.READY_FILE + ") for run " + runId,
                    null, null, null, null, null, 1, Set.of());
        }
        Map<String, Object> ready;
        try {
            ready = Json.parseObjectStrictUtf8(Files.readAllBytes(readyPath));
        } catch (Json.JsonException corrupted) {
            return new LoadedExport(false, "export_corrupted",
                    "export-ready.json is corrupted: " + corrupted.getMessage(),
                    null, null, null, null, null, 1, Set.of());
        }
        if (!(ready.get("files") instanceof Map<?, ?> expectedFiles)) {
            return new LoadedExport(false, "export_corrupted",
                    "export-ready.json missing files map", null, null, null, null, null, 1, Set.of());
        }

        List<String> requiredFiles = new ArrayList<>(List.of(
                "input/plan.md", "rubric.json", "schema.json", "context-manifest.json",
                "assignment.json", "origin.json", "prompt.md"));
        for (String optional : List.of(PlanReviewBundle.AUTHOR_RECEIPT_FILE,
                PlanReviewBundle.AUTHOR_MODEL_FILE, PlanReviewBundle.PLAN_DIFF_FILE)) {
            if (expectedFiles.containsKey(optional)) requiredFiles.add(optional);
        }
        Map<String, byte[]> verifiedBytes = new LinkedHashMap<>();
        for (String rel : requiredFiles) {
            Object expectedHashObj = expectedFiles.get(rel);
            if (!(expectedHashObj instanceof String expectedHash)) {
                return new LoadedExport(false, "export_corrupted",
                        "export-ready.json missing hash for " + rel, null, null, null, null, null, 1, Set.of());
            }
            Path file = roundDir.resolve(rel);
            if (!Files.isRegularFile(file)) {
                return new LoadedExport(false, "export_corrupted",
                        "saved export file missing: " + rel, null, null, null, null, null, 1, Set.of());
            }
            byte[] actualBytes = Files.readAllBytes(file);
            String actualHash = PlanReviewBundle.sha256Hex(actualBytes);
            if (!expectedHash.equals(actualHash)) {
                return new LoadedExport(false, "export_corrupted",
                        "saved export file hash mismatch for " + rel + ": expected " + expectedHash
                                + ", got " + actualHash,
                        null, null, null, null, null, 1, Set.of());
            }
            verifiedBytes.put(rel, actualBytes);
        }

        try {
            Object savedSchema = Json.parseStrictUtf8(verifiedBytes.get("schema.json"));
            Map<String, Object> savedRubric = Json.parseObjectStrictUtf8(verifiedBytes.get("rubric.json"));
            Map<String, Object> contextManifest = Json.parseObjectStrictUtf8(verifiedBytes.get("context-manifest.json"));
            Map<String, Object> assignment = Json.parseObjectStrictUtf8(verifiedBytes.get("assignment.json"));
            Map<String, Object> origin = Json.parseObjectStrictUtf8(verifiedBytes.get("origin.json"));

            String planHash = PlanReviewBundle.sha256Hex(verifiedBytes.get("input/plan.md"));
            String rubricHash = PlanReviewBundle.sha256Hex(verifiedBytes.get("rubric.json"));
            String schemaHash = PlanReviewBundle.sha256Hex(verifiedBytes.get("schema.json"));
            String contextHash = PlanReviewBundle.sha256Hex(verifiedBytes.get("context-manifest.json"));
            if (!planHash.equals(assignment.get("revisionHash"))
                    || !planHash.equals(contextManifest.get("revisionHash"))
                    || !rubricHash.equals(assignment.get("rubricHash"))
                    || !rubricHash.equals(contextManifest.get("rubricHash"))
                    || !schemaHash.equals(contextManifest.get("schemaHash"))
                    || !contextHash.equals(assignment.get("contextHash"))) {
                return new LoadedExport(false, "export_corrupted",
                        "saved manifest hashes disagree with the sealed bytes",
                        null, null, null, null, null, 1, Set.of());
            }
            if (!inventoryEquals(contextManifest.get("evidenceInventory"), assignment.get("evidenceInventory"))) {
                return new LoadedExport(false, "export_corrupted",
                        "assignment evidenceInventory disagrees with the sealed context manifest",
                        null, null, null, null, null, 1, Set.of());
            }

            Set<String> inventory = new LinkedHashSet<>();
            if (contextManifest.get("evidenceInventory") instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof String ref) inventory.add(ref);
                }
            }
            ReviewResponseValidator.ExpectedAssignment expected = new ReviewResponseValidator.ExpectedAssignment(
                    String.valueOf(assignment.get("assignmentId")),
                    String.valueOf(assignment.get("decisionId")),
                    String.valueOf(assignment.get("revisionHash")),
                    String.valueOf(assignment.get("rubricHash")),
                    String.valueOf(assignment.get("contextHash")),
                    Set.copyOf(inventory));

            int maxRounds = savedRubric.get("maxRounds") instanceof Number n ? n.intValue() : 1;
            return new LoadedExport(true, null, null, savedSchema, contextManifest, assignment, origin, expected,
                    maxRounds, amendBlockingSeverities(savedRubric));
        } catch (Json.JsonException corrupted) {
            return new LoadedExport(false, "export_corrupted",
                    "saved export JSON corrupted: " + corrupted.getMessage(),
                    null, null, null, null, null, 1, Set.of());
        }
    }

    private static Map<String, Object> buildManualReceiptEnvelope(
            String runId, int round, Map<String, Object> parsedPayload,
            String canonicalSha, String rawSha, String reviewerClaim, Instant timestamp,
            Map<String, Object> origin, String publishNonce) {
        Map<String, Object> receipt = new LinkedHashMap<>();
        receipt.put("schemaVersion", (long) PlanReviewBundle.SCHEMA_VERSION);
        receipt.put("publisher", PlanReviewBundle.PUBLISHER);
        receipt.put("runId", runId);
        receipt.put("round", (long) round);
        receipt.put("transport", "manual");
        receipt.put("assurance", "unproven");
        receipt.put("importedAt", timestamp.toString());
        if (origin != null && origin.get("declaredAuthor") instanceof String author && !author.isBlank()) {
            receipt.put("declaredOrigin", author);
        }
        if (reviewerClaim != null && !reviewerClaim.isBlank()) {
            receipt.put("reviewerClaim", reviewerClaim.strip());
        }
        receipt.put("canonicalPayloadSha256", canonicalSha);
        receipt.put("rawBytesSha256", rawSha);
        receipt.put("publishNonce", publishNonce);
        receipt.put("payload", parsedPayload);
        return receipt;
    }

    static void recordPublication(Path roundDir, Map<String, Object> receipt) throws IOException {
        Path file = roundDir.resolve(PlanReviewBundle.PUBLISH_FILE);
        Map<String, Object> body = new LinkedHashMap<>();
        List<Object> entries = new ArrayList<>();
        if (Files.isRegularFile(file)) {
            try {
                Map<String, Object> existing = Json.parseObjectStrictUtf8(Files.readAllBytes(file));
                if (existing.get("entries") instanceof List<?> list) entries.addAll(list);
            } catch (Json.JsonException ignored) {
                entries.clear();
            }
        }
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("canonicalPayloadSha256", receipt.get("canonicalPayloadSha256"));
        entry.put("publishNonce", receipt.get("publishNonce"));
        entry.put("receiptSha256", PlanReviewBundle.canonicalPayloadSha256(receipt));
        entries.add(entry);
        body.put("schemaVersion", (long) PlanReviewBundle.SCHEMA_VERSION);
        body.put("entries", entries);
        JsonFile.writeBytesAtomically(file, PlanReviewBundle.canonicalJsonBytes(body));
    }

    static boolean r2Funded(Path planReviewDir) {
        Path manifest = planReviewDir.resolve("manifest.json");
        if (!Files.isRegularFile(manifest)) return false;
        try {
            Map<String, Object> body = Json.parseObjectStrictUtf8(Files.readAllBytes(manifest));
            return Boolean.TRUE.equals(body.get("r2Funded"));
        } catch (Exception ignored) {
            return false;
        }
    }

    public static OperationResult abandonIntent(Path projectRoot, Path storeRoot, String runId) throws IOException {
        PlanReviewBundle.requireValidRunId(runId);
        Path planReviewDir = resolveRunDir(projectRoot, storeRoot, runId).resolve("plan-review");
        Path lockAnchor = planReviewDir.resolve("manifest.json");
        if (!Files.isDirectory(planReviewDir)) {
            return fail("run_not_found", "plan-review run not found: " + runId, runId);
        }
        try (var guard = PlanReviewCliAdapter.tryDispatchLock(planReviewDir)) {
            if (guard == null) {
                return fail("dispatch_active", "wait for the active plan-review dispatch before abandoning", runId);
            }
            return abandonUnderLock(planReviewDir, lockAnchor, runId);
        }
    }

    private static OperationResult abandonUnderLock(Path planReviewDir, Path lockAnchor, String runId)
            throws IOException {
        return JsonFile.underExclusiveLock(lockAnchor, PlanReviewBundle.LOCK_NAME, () -> {
            int archived = 0;
            for (String roundName : List.of("round-1", "round-2")) {
                Path roundDir = planReviewDir.resolve(roundName);
                if (!Files.isDirectory(roundDir)) continue;
                quarantineUnsealedReceipts(roundDir);
                if (!loadAcceptedReceipts(roundDir).isEmpty()) continue;
                archived += archiveIntent(roundDir, PlanReviewBundle.INTENT_FILE);
                archived += archiveIntent(roundDir, PlanReviewBundle.AUTHOR_INTENT_FILE);
            }
            if (archived == 0) {
                return fail("nothing_to_abandon",
                        "no unsettled intent without a sealed receipt for run " + runId, runId);
            }
            Map<String, Object> report = new LinkedHashMap<>();
            report.put("ok", true);
            report.put("code", "intent_abandoned");
            report.put("run_id", runId);
            report.put("abandoned_intents", (long) archived);
            return new OperationResult(true, "intent_abandoned", null, report);
        });
    }

    private static int archiveIntent(Path roundDir, String name) throws IOException {
        Path intent = roundDir.resolve(name);
        if (!Files.isRegularFile(intent)) return 0;
        Path destDir = roundDir.resolve("decisions");
        Files.createDirectories(destDir);
        Files.move(intent, destDir.resolve(name + "-abandoned-" + System.nanoTime() + ".json"));
        Map<String, Object> decision = new LinkedHashMap<>();
        decision.put("action", "abandon");
        decision.put("intent", name);
        decision.put("at", Instant.now().toString());
        JsonFile.writeBytesAtomically(destDir.resolve("decision-" + name + ".json"),
                PlanReviewBundle.canonicalJsonBytes(decision));
        return 1;
    }

    static void markR2Funded(Path planReviewDir) throws IOException {
        Path manifest = planReviewDir.resolve("manifest.json");
        if (!Files.isRegularFile(manifest)) return;
        Map<String, Object> body = new LinkedHashMap<>(Json.parseObjectStrictUtf8(Files.readAllBytes(manifest)));
        body.put("r2Funded", true);
        JsonFile.writeBytesAtomically(manifest, PlanReviewBundle.canonicalJsonBytes(body));
    }

    static Set<String> blockingSeverities(LoadedExport loaded) {
        if (loaded == null || loaded.blockingAmendSeverities() == null) return Set.of();
        return loaded.blockingAmendSeverities();
    }

    private static Set<String> amendBlockingSeverities(Map<String, Object> rubric) {
        if (rubric.get("blockingPolicy") instanceof Map<?, ?> policy
                && policy.get("amendBlockingSeverities") instanceof List<?> list && !list.isEmpty()) {
            Set<String> severities = new LinkedHashSet<>();
            for (Object item : list) {
                if (item instanceof String severity && !severity.isBlank()) severities.add(severity);
            }
            if (!severities.isEmpty()) return Set.copyOf(severities);
        }
        return Set.of("MEDIUM", "HIGH", "CRITICAL");
    }

    private static boolean inventoryEquals(Object left, Object right) {
        return inventoryList(left).equals(inventoryList(right));
    }

    private static List<String> inventoryList(Object raw) {
        if (!(raw instanceof List<?> list)) return List.of();
        List<String> values = new ArrayList<>();
        for (Object item : list) values.add(String.valueOf(item));
        return values;
    }

    /** Check whether the receipt matches a controller publication for this run and round. */
    public static boolean isSealedReceipt(Path roundDir, Map<String, Object> receipt) {
        if (receipt == null || !PlanReviewBundle.PUBLISHER.equals(receipt.get("publisher"))) return false;
        if (!roundDir.getParent().getParent().getFileName().toString().equals(receipt.get("runId"))) return false;
        if (!(receipt.get("round") instanceof Long round) || (round != 1L && round != 2L)
                || !roundDir.getFileName().toString().equals("round-" + round)) return false;
        if (!(receipt.get("payload") instanceof Map<?, ?> payload)) return false;
        if (!(receipt.get("publishNonce") instanceof String nonce) || nonce.isBlank()) return false;
        String sha = String.valueOf(receipt.get("canonicalPayloadSha256"));
        if (!sha.equals(PlanReviewBundle.canonicalPayloadSha256(payload))) return false;
        Path publish = roundDir.resolve(PlanReviewBundle.PUBLISH_FILE);
        if (!Files.isRegularFile(publish, LinkOption.NOFOLLOW_LINKS)) return false;
        try {
            Map<String, Object> body = Json.parseObjectStrictUtf8(Files.readAllBytes(publish));
            if (!(body.get("entries") instanceof List<?> entries)) return false;
            for (Object item : entries) {
                if (!(item instanceof Map<?, ?> entry)) continue;
                if (sha.equals(entry.get("canonicalPayloadSha256")) && nonce.equals(entry.get("publishNonce"))) {
                    // Previously published runs only recorded the payload hash and nonce.
                    if (!entry.containsKey("receiptSha256")) return true;
                    return PlanReviewBundle.canonicalPayloadSha256(receipt).equals(entry.get("receiptSha256"));
                }
            }
        } catch (IOException | Json.JsonException invalid) {
            return false;
        }
        return false;
    }

    static void quarantineUnsealedReceipts(Path roundDir) throws IOException {
        quarantineIfUnsealed(roundDir, roundDir.resolve("receipt.json"));
        Path conflictsDir = roundDir.resolve("conflicts");
        if (!Files.isDirectory(conflictsDir)) return;
        List<Path> files;
        try (Stream<Path> listed = Files.list(conflictsDir)) {
            files = listed.filter(Files::isRegularFile).toList();
        }
        for (Path file : files) quarantineIfUnsealed(roundDir, file);
    }

    static void quarantineFile(Path roundDir, Path file) throws IOException {
        if (!Files.isRegularFile(file)) return;
        Path destDir = roundDir.resolve("quarantine");
        Files.createDirectories(destDir);
        Files.move(file, destDir.resolve(file.getFileName().toString() + "-" + System.nanoTime() + ".json"));
    }

    private static void quarantineIfUnsealed(Path roundDir, Path file) throws IOException {
        if (!Files.isRegularFile(file)) return;
        Map<String, Object> parsed;
        try {
            parsed = Json.parseObjectStrictUtf8(Files.readAllBytes(file));
        } catch (Json.JsonException invalid) {
            parsed = null;
        }
        if (isSealedReceipt(roundDir, parsed)) return;
        Path destDir = roundDir.resolve("quarantine");
        Files.createDirectories(destDir);
        String name = file.getFileName().toString() + "-" + System.nanoTime() + ".json";
        Files.move(file, destDir.resolve(name));
    }

    static List<Map<String, Object>> loadAcceptedReceipts(Path roundDir) throws IOException {
        List<Map<String, Object>> receipts = new ArrayList<>();
        Path primary = roundDir.resolve("receipt.json");
        if (Files.isRegularFile(primary)) {
            Map<String, Object> parsed = Json.parseObjectStrictUtf8(Files.readAllBytes(primary));
            if (isSealedReceipt(roundDir, parsed)) receipts.add(parsed);
        }
        Path conflictsDir = roundDir.resolve("conflicts");
        if (Files.isDirectory(conflictsDir)) {
            try (Stream<Path> files = Files.list(conflictsDir)) {
                List<Path> sorted = files.filter(Files::isRegularFile)
                        .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                        .toList();
                for (Path conflict : sorted) {
                    Map<String, Object> parsed = Json.parseObjectStrictUtf8(Files.readAllBytes(conflict));
                    if (isSealedReceipt(roundDir, parsed)) receipts.add(parsed);
                }
            }
        }
        return receipts;
    }

    static List<Map<String, Object>> loadDiagnostics(Path roundDir) throws IOException {
        List<Map<String, Object>> diagnostics = new ArrayList<>();
        Path diagDir = roundDir.resolve("diagnostics");
        if (!Files.isDirectory(diagDir)) return diagnostics;
        try (Stream<Path> files = Files.list(diagDir)) {
            List<Path> sorted = files.filter(Files::isRegularFile)
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
            for (Path file : sorted) {
                diagnostics.add(Json.parseObjectStrictUtf8(Files.readAllBytes(file)));
            }
        }
        return diagnostics;
    }

    static void saveDiagnostic(Path roundDir, int sequence, Map<String, Object> diagnostic) throws IOException {
        Path diagDir = roundDir.resolve("diagnostics");
        Files.createDirectories(diagDir);
        String filename = String.format("import-%04d.json", sequence);
        JsonFile.writeOnceBytesAtomically(diagDir.resolve(filename), PlanReviewBundle.canonicalJsonBytes(diagnostic));
    }

    record BriefPaths(Path json, Path markdown) {}

    static BriefPaths writeBriefs(
            Path roundDir, String runId, int round,
            Map<String, Object> contextManifest, Map<String, Object> assignment,
            Map<String, Object> origin, PlanReviewEvaluator.Evaluation evaluation,
            List<Map<String, Object>> acceptedReceipts, List<Map<String, Object>> diagnostics) throws IOException {
        Map<String, Object> briefJson = DecisionBriefRenderer.buildJson(
                runId, round, contextManifest, assignment, origin, evaluation, acceptedReceipts, diagnostics);
        String briefMarkdown = DecisionBriefRenderer.renderMarkdown(briefJson);
        Path jsonPath = roundDir.resolve("decision-brief.json");
        Path mdPath = roundDir.resolve("decision-brief.md");
        JsonFile.writeBytesAtomically(jsonPath, PlanReviewBundle.canonicalJsonBytes(briefJson));
        JsonFile.writeBytesAtomically(mdPath, briefMarkdown.getBytes(StandardCharsets.UTF_8));
        return new BriefPaths(jsonPath, mdPath);
    }

    static OperationResult fail(String code, String message, String runId) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("ok", false);
        report.put("code", code);
        report.put("message", message);
        if (runId != null) report.put("run_id", runId);
        return new OperationResult(false, code, message, report);
    }
}
