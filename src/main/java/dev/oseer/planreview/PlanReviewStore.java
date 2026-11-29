package dev.oseer.planreview;

import dev.oseer.json.Json;
import dev.oseer.json.JsonFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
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

            String promptText = PlanReviewBundle.renderBlindPrompt(
                    planText, goal, targetScope, assignment, inventory);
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

        return JsonFile.underExclusiveLock(lockAnchor, PlanReviewBundle.LOCK_NAME, () -> {
            Path roundDir = planReviewDir.resolve("round-1");
            LoadedExport loaded = loadVerifiedExport(roundDir, request.runId());
            if (!loaded.ok()) {
                return fail(loaded.errorCode(), loaded.errorMessage(), request.runId());
            }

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
                                1, maxRounds, false));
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
            String canonicalSha = PlanReviewBundle.sha256Hex(Json.write(parsed).getBytes(StandardCharsets.UTF_8));
            String rawSha = PlanReviewBundle.sha256Hex(rawResponse);

            Map<String, Object> envelope = buildManualReceiptEnvelope(
                    request.runId(), 1, parsed, canonicalSha, rawSha, request.reviewerClaim(), timestamp);
            byte[] envelopeBytes = PlanReviewBundle.canonicalJsonBytes(envelope);

            String importAction;
            boolean alreadyInConflict = existingReceipts.size() > 1;
            boolean matchesSaved = existingReceipts.stream()
                    .anyMatch(r -> canonicalSha.equals(r.get("canonicalPayloadSha256")));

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
                            1, maxRounds, false));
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
            boolean hasRound2 = Files.isDirectory(round2Dir);
            int activeRound = hasRound2 ? 2 : 1;
            Path roundDir = hasRound2 ? round2Dir : planReviewDir.resolve("round-1");

            // Round-2 author dispatch may be unsettled before round-2/export-ready.json exists.
            if (hasRound2 && !Files.isRegularFile(roundDir.resolve(PlanReviewBundle.READY_FILE))
                    && hasUnsettledAuthorIntent(roundDir)) {
                List<Map<String, Object>> diag = loadDiagnostics(roundDir);
                PlanReviewEvaluator.Evaluation holdEval = PlanReviewEvaluator.evaluate(
                        new PlanReviewEvaluator.Input(true, true, List.of(), diag.size(), 2, 2, false));
                Map<String, Object> report = new LinkedHashMap<>();
                report.put("ok", true);
                report.put("code", "ok");
                report.put("run_id", runId);
                report.put("round", 2L);
                report.put("status", holdEval.status().name());
                report.put("reason", "author_intent_without_terminal_response");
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
            boolean pendingIntent = hasUnsettledReviewerIntent(roundDir) || hasUnsettledAuthorIntent(roundDir);
            PlanReviewEvaluator.Evaluation evaluation = PlanReviewEvaluator.evaluate(
                    new PlanReviewEvaluator.Input(true, pendingIntent, receipts, diagnostics.size(),
                            activeRound, loaded.maxRounds(), false));

            Map<String, Object> report = new LinkedHashMap<>();
            report.put("ok", true);
            report.put("code", "ok");
            report.put("run_id", runId);
            report.put("round", (long) activeRound);
            report.put("status", evaluation.status().name());
            report.put("reason", evaluation.reason());
            report.put("conflict", evaluation.conflict());
            report.put("receipt_count", (long) receipts.size());
            report.put("revision_hash", loaded.expectedAssignment().revisionHash());
            report.put("context_hash", loaded.expectedAssignment().contextHash());
            report.put("evaluation", evaluation.toMap());
            report.put("brief_markdown", roundDir.resolve("decision-brief.md").toString());
            report.put("brief_json", roundDir.resolve("decision-brief.json").toString());
            return new OperationResult(true, "ok", null, report);
        });
    }

    static boolean hasUnsettledReviewerIntent(Path roundDir) {
        return Files.isRegularFile(roundDir.resolve(PlanReviewBundle.INTENT_FILE))
                && !Files.isRegularFile(roundDir.resolve("receipt.json"));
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
            int maxRounds) {}

    @SuppressWarnings("unchecked")
    static LoadedExport loadVerifiedExport(Path roundDir, String runId) throws IOException {
        Path readyPath = roundDir.resolve(PlanReviewBundle.READY_FILE);
        if (!Files.isRegularFile(readyPath)) {
            return new LoadedExport(false, "export_incomplete",
                    "export is incomplete (missing " + PlanReviewBundle.READY_FILE + ") for run " + runId,
                    null, null, null, null, null, 1);
        }
        Map<String, Object> ready;
        try {
            ready = Json.parseObjectStrictUtf8(Files.readAllBytes(readyPath));
        } catch (Json.JsonException corrupted) {
            return new LoadedExport(false, "export_corrupted",
                    "export-ready.json is corrupted: " + corrupted.getMessage(),
                    null, null, null, null, null, 1);
        }
        if (!(ready.get("files") instanceof Map<?, ?> expectedFiles)) {
            return new LoadedExport(false, "export_corrupted",
                    "export-ready.json missing files map", null, null, null, null, null, 1);
        }

        List<String> requiredFiles = List.of(
                "input/plan.md", "rubric.json", "schema.json", "context-manifest.json", "assignment.json", "prompt.md");
        Map<String, byte[]> verifiedBytes = new LinkedHashMap<>();
        for (String rel : requiredFiles) {
            Object expectedHashObj = expectedFiles.get(rel);
            if (!(expectedHashObj instanceof String expectedHash)) {
                return new LoadedExport(false, "export_corrupted",
                        "export-ready.json missing hash for " + rel, null, null, null, null, null, 1);
            }
            Path file = roundDir.resolve(rel);
            if (!Files.isRegularFile(file)) {
                return new LoadedExport(false, "export_corrupted",
                        "saved export file missing: " + rel, null, null, null, null, null, 1);
            }
            byte[] actualBytes = Files.readAllBytes(file);
            String actualHash = PlanReviewBundle.sha256Hex(actualBytes);
            if (!expectedHash.equals(actualHash)) {
                return new LoadedExport(false, "export_corrupted",
                        "saved export file hash mismatch for " + rel + ": expected " + expectedHash
                                + ", got " + actualHash,
                        null, null, null, null, null, 1);
            }
            verifiedBytes.put(rel, actualBytes);
        }

        try {
            Object savedSchema = Json.parseStrictUtf8(verifiedBytes.get("schema.json"));
            Map<String, Object> savedRubric = Json.parseObjectStrictUtf8(verifiedBytes.get("rubric.json"));
            Map<String, Object> contextManifest = Json.parseObjectStrictUtf8(verifiedBytes.get("context-manifest.json"));
            Map<String, Object> assignment = Json.parseObjectStrictUtf8(verifiedBytes.get("assignment.json"));
            Map<String, Object> origin = Files.isRegularFile(roundDir.resolve("origin.json"))
                    ? Json.parseObjectStrictUtf8(Files.readAllBytes(roundDir.resolve("origin.json")))
                    : Map.of();

            // Cross-check saved assignment hashes against the verified file bytes themselves.
            if (!expectedFiles.get("input/plan.md").equals(assignment.get("revisionHash"))
                    || !expectedFiles.get("rubric.json").equals(assignment.get("rubricHash"))
                    || !expectedFiles.get("context-manifest.json").equals(assignment.get("contextHash"))) {
                return new LoadedExport(false, "export_corrupted",
                        "saved assignment hashes disagree with export-ready.json",
                        null, null, null, null, null, 1);
            }

            Set<String> inventory = new LinkedHashSet<>();
            if (assignment.get("evidenceInventory") instanceof List<?> list) {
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
            return new LoadedExport(true, null, null, savedSchema, contextManifest, assignment, origin, expected, maxRounds);
        } catch (Json.JsonException corrupted) {
            return new LoadedExport(false, "export_corrupted",
                    "saved export JSON corrupted: " + corrupted.getMessage(),
                    null, null, null, null, null, 1);
        }
    }

    private static Map<String, Object> buildManualReceiptEnvelope(
            String runId, int round, Map<String, Object> parsedPayload,
            String canonicalSha, String rawSha, String reviewerClaim, Instant timestamp) {
        Map<String, Object> receipt = new LinkedHashMap<>();
        receipt.put("schemaVersion", (long) PlanReviewBundle.SCHEMA_VERSION);
        receipt.put("runId", runId);
        receipt.put("round", (long) round);
        receipt.put("transport", "manual");
        receipt.put("assurance", "unproven");
        receipt.put("importedAt", timestamp.toString());
        if (reviewerClaim != null && !reviewerClaim.isBlank()) {
            receipt.put("reviewerClaim", reviewerClaim.strip());
        }
        receipt.put("canonicalPayloadSha256", canonicalSha);
        receipt.put("rawBytesSha256", rawSha);
        receipt.put("payload", parsedPayload);
        return receipt;
    }

    static List<Map<String, Object>> loadAcceptedReceipts(Path roundDir) throws IOException {
        List<Map<String, Object>> receipts = new ArrayList<>();
        Path primary = roundDir.resolve("receipt.json");
        if (Files.isRegularFile(primary)) {
            receipts.add(Json.parseObjectStrictUtf8(Files.readAllBytes(primary)));
        }
        Path conflictsDir = roundDir.resolve("conflicts");
        if (Files.isDirectory(conflictsDir)) {
            try (Stream<Path> files = Files.list(conflictsDir)) {
                List<Path> sorted = files.filter(Files::isRegularFile)
                        .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                        .toList();
                for (Path conflict : sorted) {
                    receipts.add(Json.parseObjectStrictUtf8(Files.readAllBytes(conflict)));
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
