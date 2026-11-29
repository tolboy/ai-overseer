package dev.oseer;

import dev.oseer.cli.Cli;
import dev.oseer.json.Json;
import dev.oseer.planreview.PlanReviewBundle;
import dev.oseer.planreview.PlanReviewEvaluator;
import dev.oseer.planreview.PlanReviewStore;
import dev.oseer.planreview.ReviewResponseValidator;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Offline verification of manual single-Markdown {@code oseer plan-review}:
 * three-layer raw-JSON validation, atomic immutable export, lock placement, saved-schema pinning,
 * six-state evaluator transitions, conflict retention, and CLI integration.
 */
public final class PlanReviewManualTest implements Suite {

    private static final Instant T0 = Instant.parse("2026-11-28T16:00:00Z");
    private static final String HASH_A = "a".repeat(64);
    private static final String HASH_B = "b".repeat(64);
    private static final String HASH_C = "c".repeat(64);

    @Override public String name() { return "plan-review-manual"; }

    @Override public void run(Check check) throws Exception {
        bundledSchemaUsesOnlySupportedKeywords(check);
        layer1DecodeRejections(check);
        layer2AndLayer3ContractCorpus(check);
        constMaxLengthGapClosed(check);
        evaluatorTransitions(check);

        Path sandbox = Files.createTempDirectory("oseer-plan-review-");
        try {
            exportImmutabilityLockAndBlindPrompt(check, sandbox.resolve("case-export"));
            onePromptRoundTripAndBrief(check, sandbox.resolve("case-roundtrip"));
            importRejectsInterruptedAndCorruptedExport(check, sandbox.resolve("case-corrupt"));
            importUsesSavedSchemaRatherThanBundled(check, sandbox.resolve("case-saved-schema"));
            malformedImportPreservesAcceptedState(check, sandbox.resolve("case-diagnostics"));
            idempotentDuplicateAndStickyConflict(check, sandbox.resolve("case-conflict"));
            cliHelpAndEndToEnd(check, sandbox.resolve("case-cli"));
        } finally {
            deleteTree(sandbox);
        }
    }

    private void bundledSchemaUsesOnlySupportedKeywords(Check check) {
        Object schema = Json.parseStrictUtf8(PlanReviewBundle.bundledStructuralSchemaBytes());
        check.eq("bundled structural schema contains only Schema.java-supported keywords",
                List.of(), ReviewResponseValidator.unsupportedSchemaKeywords(schema));
    }

    private void layer1DecodeRejections(Check check) {
        Object schema = Json.parseStrictUtf8(PlanReviewBundle.bundledStructuralSchemaBytes());
        var expected = new ReviewResponseValidator.ExpectedAssignment(
                "fixture-slot", "FIX-01", HASH_A, HASH_B, HASH_C, Set.of("PLAN-DOC"));

        var badUtf8 = ReviewResponseValidator.validateRawBytes(
                new byte[]{'{', (byte) 0xFF, '}'}, schema, expected);
        check.that("invalid UTF-8 rejected at decode layer",
                !badUtf8.valid() && ReviewResponseValidator.LAYER_DECODE.equals(badUtf8.layer()));

        String validJson = Json.write(validBase("ACCEPT"));
        var twoDocs = ReviewResponseValidator.validateRawBytes(
                (validJson + " " + validJson).getBytes(StandardCharsets.UTF_8), schema, expected);
        check.that("two concatenated JSON objects rejected at decode layer",
                !twoDocs.valid() && ReviewResponseValidator.LAYER_DECODE.equals(twoDocs.layer()));

        String dupKey = "{\"schemaVersion\":1,\"assignmentId\":\"fixture-slot\",\"decisionId\":\"FIX-01\","
                + "\"revisionHash\":\"" + HASH_A + "\",\"rubricHash\":\"" + HASH_B + "\","
                + "\"contextHash\":\"" + HASH_C + "\",\"verdict\":\"ACCEPT\",\"verdict\":\"REJECT\","
                + "\"reason\":\"ok\",\"severity\":\"NONE\",\"evidenceRefs\":[]}";
        var dupRes = ReviewResponseValidator.validateRawBytes(
                dupKey.getBytes(StandardCharsets.UTF_8), schema, expected);
        check.that("duplicate verdict key rejected at decode layer",
                !dupRes.valid() && ReviewResponseValidator.LAYER_DECODE.equals(dupRes.layer()));

        for (String badNumber : List.of("01", "1.", "1e309")) {
            String raw = validJson.replace("\"schemaVersion\":1", "\"schemaVersion\":" + badNumber);
            var numRes = ReviewResponseValidator.validateRawBytes(
                    raw.getBytes(StandardCharsets.UTF_8), schema, expected);
            check.that("non-RFC-8259 number " + badNumber + " rejected at decode layer",
                    !numRes.valid() && ReviewResponseValidator.LAYER_DECODE.equals(numRes.layer()));
        }
    }

    private void layer2AndLayer3ContractCorpus(Check check) {
        Object schema = Json.parseStrictUtf8(PlanReviewBundle.bundledStructuralSchemaBytes());
        var expected = new ReviewResponseValidator.ExpectedAssignment(
                "fixture-slot", "FIX-01", HASH_A, HASH_B, HASH_C, Set.of("PLAN-DOC"));

        // 5 valid verdict shapes
        checkValid(check, "accept", validBase("ACCEPT"), schema, expected);
        Map<String, Object> amend = validBase("AMEND");
        amend.put("amendment", "Proposed replacement");
        checkValid(check, "amend", amend, schema, expected);

        Map<String, Object> reject = validBase("REJECT");
        reject.put("objection", "Specific objection");
        checkValid(check, "reject", reject, schema, expected);

        Map<String, Object> abstain = validBase("ABSTAIN");
        abstain.put("abstention", "Insufficient context");
        checkValid(check, "abstain", abstain, schema, expected);

        Map<String, Object> spike = validBase("NEEDS_SPIKE");
        spike.put("experiment", Map.of("hypothesis", "H", "procedure", "P", "criterion", "C"));
        checkValid(check, "spike", spike, schema, expected);

        // 7 schema/semantic failures from review-contract-cases.json + 4 added edge cases
        checkInvalid(check, "amend-without-text", validBase("AMEND"),
                schema, expected, ReviewResponseValidator.LAYER_SCHEMA_SEMANTIC);

        Map<String, Object> acceptWithAmend = validBase("ACCEPT");
        acceptWithAmend.put("amendment", "x");
        checkInvalid(check, "accept-with-amendment", acceptWithAmend,
                schema, expected, ReviewResponseValidator.LAYER_SCHEMA_SEMANTIC);

        Map<String, Object> spikeNoCrit = validBase("NEEDS_SPIKE");
        spikeNoCrit.put("experiment", Map.of("hypothesis", "H", "procedure", "P"));
        checkInvalid(check, "spike-without-criterion", spikeNoCrit,
                schema, expected, ReviewResponseValidator.LAYER_SCHEMA_SEMANTIC);

        Map<String, Object> badDigest = validBase("ACCEPT");
        badDigest.put("contextHash", "broken");
        checkInvalid(check, "bad-digest", badDigest,
                schema, expected, ReviewResponseValidator.LAYER_SCHEMA_SEMANTIC);

        Map<String, Object> untrustedPass = validBase("ACCEPT");
        untrustedPass.put("gateStatus", "PASS");
        checkInvalid(check, "untrusted-pass", untrustedPass,
                schema, expected, ReviewResponseValidator.LAYER_SCHEMA_SEMANTIC);

        Map<String, Object> emptyReason = validBase("ACCEPT");
        emptyReason.put("reason", "   ");
        checkInvalid(check, "empty-reason", emptyReason,
                schema, expected, ReviewResponseValidator.LAYER_SCHEMA_SEMANTIC);

        Map<String, Object> duplicateRef = validBase("ACCEPT");
        duplicateRef.put("evidenceRefs", List.of("PLAN-DOC", "PLAN-DOC"));
        checkInvalid(check, "duplicate-ref", duplicateRef,
                schema, expected, ReviewResponseValidator.LAYER_SCHEMA_SEMANTIC);

        Map<String, Object> crossBranch = validBase("AMEND");
        crossBranch.put("amendment", "Replace X");
        crossBranch.put("objection", "Also reject");
        checkInvalid(check, "amend-plus-objection", crossBranch,
                schema, expected, ReviewResponseValidator.LAYER_SCHEMA_SEMANTIC);

        Map<String, Object> blankCriterion = validBase("NEEDS_SPIKE");
        blankCriterion.put("experiment", Map.of("hypothesis", "H", "procedure", "P", "criterion", " \t "));
        checkInvalid(check, "spike-blank-criterion", blankCriterion,
                schema, expected, ReviewResponseValidator.LAYER_SCHEMA_SEMANTIC);

        Map<String, Object> floatVersion = validBase("ACCEPT");
        floatVersion.put("schemaVersion", 1.0);
        checkInvalid(check, "float-schema-version", floatVersion,
                schema, expected, ReviewResponseValidator.LAYER_SCHEMA_SEMANTIC);

        // Layer 3 binding failure (passes Layer 2 shape, fails Layer 3 allowlist / hash match)
        Map<String, Object> foreignRef = validBase("ACCEPT");
        foreignRef.put("evidenceRefs", List.of("FOREIGN"));
        check.eq("foreign-inventory-ref passes Layer 2 structure/semantics",
                List.of(), ReviewResponseValidator.validateStructureAndSemantics(foreignRef, schema));
        checkInvalid(check, "foreign-inventory-ref fails Layer 3 binding", foreignRef,
                schema, expected, ReviewResponseValidator.LAYER_BINDING);

        Map<String, Object> staleRevision = validBase("ACCEPT");
        staleRevision.put("revisionHash", "d".repeat(64));
        checkInvalid(check, "stale revisionHash fails Layer 3 binding", staleRevision,
                schema, expected, ReviewResponseValidator.LAYER_BINDING);

        Map<String, Object> staleContext = validBase("ACCEPT");
        staleContext.put("contextHash", "e".repeat(64));
        checkInvalid(check, "stale contextHash fails Layer 3 binding", staleContext,
                schema, expected, ReviewResponseValidator.LAYER_BINDING);
    }

    private void constMaxLengthGapClosed(Check check) {
        Object customSchema = Json.parseStrict("""
                {
                  "type": "object",
                  "required": ["schemaVersion","assignmentId","decisionId","revisionHash","rubricHash","contextHash","verdict","reason","severity","evidenceRefs"],
                  "additionalProperties": false,
                  "properties": {
                    "schemaVersion": {"const": 1},
                    "assignmentId": {"const": "fixture-slot", "maxLength": 4},
                    "decisionId": {"type": "string", "maxLength": 80},
                    "revisionHash": {"type": "string", "maxLength": 64},
                    "rubricHash": {"type": "string", "maxLength": 64},
                    "contextHash": {"type": "string", "maxLength": 64},
                    "verdict": {"enum": ["ACCEPT","AMEND","REJECT","NEEDS_SPIKE","ABSTAIN"]},
                    "reason": {"type": "string", "maxLength": 4000},
                    "severity": {"enum": ["NONE","LOW","MEDIUM","HIGH","CRITICAL"]},
                    "evidenceRefs": {"type": "array", "maxItems": 16, "items": {"type": "string", "maxLength": 180}}
                  }
                }
                """);
        List<String> errors = ReviewResponseValidator.validateStructureAndSemantics(validBase("ACCEPT"), customSchema);
        check.that("maxLength beside matching const is enforced despite Schema early return",
                errors.stream().anyMatch(e -> e.contains(".assignmentId") && e.contains("maxLength")));
    }

    private void evaluatorTransitions(Check check) {
        check.rejects("unsealed export is not a review status",
                "sealed export",
                () -> PlanReviewEvaluator.evaluate(new PlanReviewEvaluator.Input(false, false, List.of(), 0, 1, 1, false)));
        Map<String, Object> unknown = validBase("ACCEPT");
        unknown.put("verdict", "MAYBE");
        check.eq("unrecognized verdict -> INCOMPLETE_REVIEW", PlanReviewEvaluator.Status.INCOMPLETE_REVIEW,
                PlanReviewEvaluator.evaluate(new PlanReviewEvaluator.Input(true, false, List.of(unknown), 0, 1, 1, false)).status());
        check.eq("pending intent -> HOLD", PlanReviewEvaluator.Status.HOLD,
                PlanReviewEvaluator.evaluate(new PlanReviewEvaluator.Input(true, true, List.of(), 0, 1, 1, false)).status());
        check.eq("no receipts -> AWAITING_REVIEW", PlanReviewEvaluator.Status.AWAITING_REVIEW,
                PlanReviewEvaluator.evaluate(new PlanReviewEvaluator.Input(true, false, List.of(), 0, 1, 1, false)).status());
        check.eq("two receipts -> INCOMPLETE_REVIEW (conflict)", true,
                PlanReviewEvaluator.evaluate(new PlanReviewEvaluator.Input(
                        true, false, List.of(validBase("ACCEPT"), validBase("ACCEPT")), 0, 1, 1, false)).conflict());

        Map<String, Object> abstain = validBase("ABSTAIN");
        abstain.put("abstention", "missing code");
        var abstainEval = PlanReviewEvaluator.evaluate(
                new PlanReviewEvaluator.Input(true, false, List.of(abstain), 0, 1, 1, false));
        check.eq("ABSTAIN -> INCOMPLETE_REVIEW", PlanReviewEvaluator.Status.INCOMPLETE_REVIEW, abstainEval.status());
        check.eq("ABSTAIN coverage=1, participation=0", "1/1:0/1",
                abstainEval.coverageNumerator() + "/" + abstainEval.coverageDenominator() + ":"
                        + abstainEval.participationNumerator() + "/" + abstainEval.participationDenominator());

        Map<String, Object> lowSpike = validBase("NEEDS_SPIKE");
        lowSpike.put("severity", "LOW");
        lowSpike.put("experiment", Map.of("hypothesis", "H", "procedure", "P", "criterion", "C"));
        check.eq("NEEDS_SPIKE (even LOW) -> SPIKE_REQUIRED", PlanReviewEvaluator.Status.SPIKE_REQUIRED,
                PlanReviewEvaluator.evaluate(new PlanReviewEvaluator.Input(true, false, List.of(lowSpike), 0, 1, 2, true)).status());

        Map<String, Object> lowReject = validBase("REJECT");
        lowReject.put("severity", "LOW");
        lowReject.put("objection", "Fundamental mismatch");
        check.eq("REJECT + LOW still blocks (DISAGREEMENT_REMAINS when R2 off)",
                PlanReviewEvaluator.Status.DISAGREEMENT_REMAINS,
                PlanReviewEvaluator.evaluate(new PlanReviewEvaluator.Input(true, false, List.of(lowReject), 0, 1, 1, false)).status());
        check.eq("REJECT + LOW routes to RECONCILE_R2 when R2 enabled and round < maxRounds",
                PlanReviewEvaluator.Status.RECONCILE_R2,
                PlanReviewEvaluator.evaluate(new PlanReviewEvaluator.Input(true, false, List.of(lowReject), 0, 1, 2, true)).status());
        check.eq("REJECT + LOW on round 2 of 2 stays terminal DISAGREEMENT_REMAINS (never repeats R2)",
                PlanReviewEvaluator.Status.DISAGREEMENT_REMAINS,
                PlanReviewEvaluator.evaluate(new PlanReviewEvaluator.Input(true, false, List.of(lowReject), 0, 2, 2, true)).status());

        Map<String, Object> medAmend = validBase("AMEND");
        medAmend.put("severity", "MEDIUM");
        medAmend.put("amendment", "Tighten lock boundary");
        check.eq("AMEND + MEDIUM blocks -> DISAGREEMENT_REMAINS when maxRounds=1",
                PlanReviewEvaluator.Status.DISAGREEMENT_REMAINS,
                PlanReviewEvaluator.evaluate(new PlanReviewEvaluator.Input(true, false, List.of(medAmend), 0, 1, 1, false)).status());
        check.eq("AMEND + MEDIUM -> RECONCILE_R2 when funded and round < maxRounds",
                PlanReviewEvaluator.Status.RECONCILE_R2,
                PlanReviewEvaluator.evaluate(new PlanReviewEvaluator.Input(true, false, List.of(medAmend), 0, 1, 2, true)).status());

        Map<String, Object> lowAmend = validBase("AMEND");
        lowAmend.put("severity", "LOW");
        lowAmend.put("amendment", "Minor wording polish");
        var lowAmendEval = PlanReviewEvaluator.evaluate(
                new PlanReviewEvaluator.Input(true, false, List.of(lowAmend), 0, 1, 2, true));
        check.eq("AMEND + LOW -> NO_BLOCKERS", PlanReviewEvaluator.Status.NO_BLOCKERS, lowAmendEval.status());
        check.eq("AMEND + LOW recorded as advisory", 1, lowAmendEval.advisories().size());

        check.eq("ACCEPT -> NO_BLOCKERS", PlanReviewEvaluator.Status.NO_BLOCKERS,
                PlanReviewEvaluator.evaluate(new PlanReviewEvaluator.Input(true, false, List.of(validBase("ACCEPT")), 0, 1, 1, false)).status());
    }

    private void exportImmutabilityLockAndBlindPrompt(Check check, Path project) throws Exception {
        Path plan = writePlan(project, "my-plan.md", "# Plan\n\nStep 1: validate.\n");
        var res = PlanReviewStore.exportManual(new PlanReviewStore.ExportRequest(
                project, "rev-01", plan, "Review architecture", "core",
                "SecretAuthorVendor-GPT5", List.of("E-CODE"), 1, T0));
        check.that("export succeeds", res.ok());
        check.eq("initial status is AWAITING_REVIEW", "AWAITING_REVIEW", res.report().get("status"));

        Path runsDir = project.resolve(".oseer").resolve("runs");
        Path planReviewDir = runsDir.resolve("rev-01").resolve("plan-review");
        check.that("lock file created INSIDE plan-review dir",
                Files.isRegularFile(planReviewDir.resolve(PlanReviewBundle.LOCK_NAME)));
        check.that("no shared lock file leaked into .oseer/runs",
                !Files.exists(runsDir.resolve(PlanReviewBundle.LOCK_NAME)));

        Path roundDir = planReviewDir.resolve("round-1");
        check.that("export-ready.json published", Files.isRegularFile(roundDir.resolve(PlanReviewBundle.READY_FILE)));

        String prompt = Files.readString(roundDir.resolve("prompt.md"), StandardCharsets.UTF_8);
        String assignmentText = Files.readString(roundDir.resolve("assignment.json"), StandardCharsets.UTF_8);
        String manifestText = Files.readString(roundDir.resolve("context-manifest.json"), StandardCharsets.UTF_8);
        String originText = Files.readString(roundDir.resolve("origin.json"), StandardCharsets.UTF_8);

        check.that("blind prompt does NOT contain declared author", !prompt.contains("SecretAuthorVendor"));
        check.that("assignmentId is opaque (no author name)", !assignmentText.contains("SecretAuthorVendor"));
        check.that("context-manifest does NOT contain declared author", !manifestText.contains("SecretAuthorVendor"));
        check.contains("origin.json retains declared author metadata", originText, "SecretAuthorVendor-GPT5");

        check.contains("prompt embeds exact assignmentId", prompt, String.valueOf(res.report().get("assignment_id")));
        check.contains("prompt embeds exact revisionHash", prompt, String.valueOf(res.report().get("revision_hash")));
        check.contains("prompt embeds exact rubricHash", prompt, String.valueOf(res.report().get("rubric_hash")));
        check.contains("prompt embeds exact contextHash", prompt, String.valueOf(res.report().get("context_hash")));

        // Duplicate export with the same run-id MUST fail without overwriting
        Path plan2 = writePlan(project, "other.md", "# Different plan\n");
        var dupExport = PlanReviewStore.exportManual(new PlanReviewStore.ExportRequest(
                project, "rev-01", plan2, "Other", "core", null, List.of(), 1, T0.plusSeconds(10)));
        check.that("second export on same run-id is refused", !dupExport.ok());
        check.eq("refusal code is run_id_exists", "run_id_exists", dupExport.code());
        check.eq("original snapshot preserved untouched",
                "# Plan\n\nStep 1: validate.\n",
                Files.readString(roundDir.resolve("input").resolve("plan.md"), StandardCharsets.UTF_8));

        check.rejects("unsafe run-id rejected", "unsafe run id", () -> PlanReviewStore.exportManual(
                new PlanReviewStore.ExportRequest(project, "../escape", plan, "", "core", null, List.of(), 1, T0)));
    }

    private void onePromptRoundTripAndBrief(Check check, Path project) throws Exception {
        Path plan = writePlan(project, "arch.md", "# Architecture\n\nKeep Java 21.\n");
        var exported = PlanReviewStore.exportManual(new PlanReviewStore.ExportRequest(
                project, "rt-01", plan, "Check minimalism", "architecture", "gemini", List.of(), 1, T0));
        check.that("export ok", exported.ok());

        // Operator takes ONLY prompt.md, extracts the embedded ready-to-fill JSON block, and fills verdict/reason.
        String prompt = Files.readString(Path.of(String.valueOf(exported.report().get("prompt_file"))), StandardCharsets.UTF_8);
        check.contains("prompt includes the frozen rubric", prompt, "Frozen rubric");
        int jsonStart = prompt.lastIndexOf("```json\n") + "```json\n".length();
        int jsonEnd = prompt.indexOf("\n```", jsonStart);
        String templateJson = prompt.substring(jsonStart, jsonEnd);
        Map<String, Object> filled = Json.parseObjectStrict(templateJson);
        filled.put("verdict", "ACCEPT");
        filled.put("severity", "NONE");
        filled.put("reason", "Clean minimal plan.");

        Path replyFile = project.resolve("reply.json");
        Files.writeString(replyFile, Json.writePretty(filled), StandardCharsets.UTF_8);

        var imported = PlanReviewStore.importManual(new PlanReviewStore.ImportRequest(
                project, "rt-01", replyFile, "gpt-5", T0.plusSeconds(60)));
        check.that("import from embedded binding block succeeds without manual hash copying", imported.ok());
        check.eq("status becomes NO_BLOCKERS", "NO_BLOCKERS", imported.report().get("status"));

        String briefMd = Files.readString(Path.of(String.valueOf(imported.report().get("brief_markdown"))), StandardCharsets.UTF_8);
        check.contains("brief shows NO_BLOCKERS", briefMd, "`NO_BLOCKERS`");
        check.contains("brief records unproven manual assurance", briefMd, "`manual` / `unproven`");
        check.contains("brief includes reviewer claim", briefMd, "gpt-5");

        Path roundDir = Path.of(String.valueOf(imported.report().get("brief_markdown"))).getParent();
        Path receiptPath = roundDir.resolve("receipt.json");
        Path publishPath = roundDir.resolve(PlanReviewBundle.PUBLISH_FILE);
        String receiptText = Files.readString(receiptPath);
        Map<String, Object> envelope = Json.parseObjectStrict(receiptText);
        Map<String, Object> publication = Json.parseObjectStrict(Files.readString(publishPath));
        Map<?, ?> entry = (Map<?, ?>) ((List<?>) publication.get("entries")).getFirst();
        check.eq("published receipt hash covers the full envelope",
                PlanReviewBundle.canonicalPayloadSha256(envelope), entry.get("receiptSha256"));
        envelope.put("assurance", "independent");
        Files.writeString(receiptPath, Json.write(envelope));
        check.eq("changed assurance invalidates the published receipt", 0L,
                PlanReviewStore.status(project, "rt-01").report().get("receipt_count"));
        check.that("status preserves rejected receipts for inspection", Files.isRegularFile(receiptPath));

        publication.put("entries", List.of(Map.of("canonicalPayloadSha256", entry.get("canonicalPayloadSha256"),
                "publishNonce", entry.get("publishNonce"))));
        Files.writeString(publishPath, Json.write(publication));
        Files.writeString(receiptPath, receiptText);
        check.eq("legacy payload-only publication remains readable", 1L,
                PlanReviewStore.status(project, "rt-01").report().get("receipt_count"));
    }

    private void importRejectsInterruptedAndCorruptedExport(Check check, Path project) throws Exception {
        Path plan = writePlan(project, "plan.md", "# Plan\n\nInitial text.\n");
        var exported = PlanReviewStore.exportManual(new PlanReviewStore.ExportRequest(
                project, "inc-01", plan, "", "plan", null, List.of(), 1, T0));
        check.that("export ok", exported.ok());

        Path roundDir = project.resolve(".oseer/runs/inc-01/plan-review/round-1");
        Path ready = roundDir.resolve(PlanReviewBundle.READY_FILE);
        byte[] savedReady = Files.readAllBytes(ready);
        Files.delete(ready);

        Path reply = writeResponse(project, "ok.json", exported.report(), "ACCEPT", "NONE", "Looks good", null, null);
        var interrupted = PlanReviewStore.importManual(new PlanReviewStore.ImportRequest(
                project, "inc-01", reply, null, T0.plusSeconds(5)));
        check.that("interrupted export (missing export-ready.json) refused on import", !interrupted.ok());
        check.eq("error code is export_incomplete", "export_incomplete", interrupted.code());

        // Restore ready marker, then tamper with saved plan bytes
        Files.write(ready, savedReady);
        Files.writeString(roundDir.resolve("input/plan.md"), "# Tampered!\n", StandardCharsets.UTF_8);
        var tampered = PlanReviewStore.importManual(new PlanReviewStore.ImportRequest(
                project, "inc-01", reply, null, T0.plusSeconds(10)));
        check.that("tampered snapshot refused on import", !tampered.ok());
        check.eq("error code is export_corrupted", "export_corrupted", tampered.code());

        Path originPlan = writePlan(project, "origin-plan.md", "# Plan\n\nOrigin seal.\n");
        var originExport = PlanReviewStore.exportManual(new PlanReviewStore.ExportRequest(
                project, "origin-01", originPlan, "", "plan", "grok", List.of(), 1, T0));
        Path originRound = project.resolve(".oseer/runs/origin-01/plan-review/round-1");
        Files.writeString(originRound.resolve("origin.json"), "{\"schemaVersion\":1,\"declaredAuthor\":\"swapped\"}\n",
                StandardCharsets.UTF_8);
        Path originReply = writeResponse(project, "origin-reply.json", originExport.report(),
                "ACCEPT", "NONE", "ok", null, null);
        var originBroken = PlanReviewStore.importManual(new PlanReviewStore.ImportRequest(
                project, "origin-01", originReply, null, T0.plusSeconds(3)));
        check.eq("rewritten origin.json is export_corrupted", "export_corrupted", originBroken.code());

        Path schemaPlan = writePlan(project, "schema-plan.md", "# Plan\n\nSchema seal.\n");
        var schemaExport = PlanReviewStore.exportManual(new PlanReviewStore.ExportRequest(
                project, "schema-01", schemaPlan, "", "plan", null, List.of(), 1, T0));
        Path schemaRound = project.resolve(".oseer/runs/schema-01/plan-review/round-1");
        byte[] swappedSchema = "{\"type\":\"object\",\"additionalProperties\":true}".getBytes(StandardCharsets.UTF_8);
        Files.write(schemaRound.resolve("schema.json"), swappedSchema);
        Map<String, Object> readyMap = Json.parseObjectStrictUtf8(
                Files.readAllBytes(schemaRound.resolve(PlanReviewBundle.READY_FILE)));
        @SuppressWarnings("unchecked")
        Map<String, Object> sealedFiles = (Map<String, Object>) readyMap.get("files");
        sealedFiles.put("schema.json", PlanReviewBundle.sha256Hex(swappedSchema));
        Files.writeString(schemaRound.resolve(PlanReviewBundle.READY_FILE),
                Json.writePretty(readyMap) + "\n", StandardCharsets.UTF_8);
        Path schemaReply = writeResponse(project, "schema-reply.json", schemaExport.report(),
                "ACCEPT", "NONE", "ok", null, null);
        var schemaBroken = PlanReviewStore.importManual(new PlanReviewStore.ImportRequest(
                project, "schema-01", schemaReply, null, T0.plusSeconds(4)));
        check.eq("schema bytes that drift from schemaHash are export_corrupted",
                "export_corrupted", schemaBroken.code());
    }

    private void importUsesSavedSchemaRatherThanBundled(Check check, Path project) throws Exception {
        Path plan = writePlan(project, "plan.md", "# Plan\n\nBody.\n");
        // Simulate an older run exported under a schema with reason.maxLength = 15 (tighter than current 4000).
        String olderSchema = new String(PlanReviewBundle.bundledStructuralSchemaBytes(), StandardCharsets.UTF_8)
                .replace("\"maxLength\": 4000", "\"maxLength\": 15");
        var exported = PlanReviewStore.exportManual(
                new PlanReviewStore.ExportRequest(project, "pin-01", plan, "", "plan", null, List.of(), 1, T0),
                olderSchema.getBytes(StandardCharsets.UTF_8));
        check.that("export with pinned older schema ok", exported.ok());

        Path longReasonReply = writeResponse(project, "long-reason.json", exported.report(),
                "ACCEPT", "NONE", "This reason exceeds 15 characters easily", null, null);
        var rejected = PlanReviewStore.importManual(new PlanReviewStore.ImportRequest(
                project, "pin-01", longReasonReply, null, T0.plusSeconds(5)));
        check.that("import enforces saved schema.json instead of bundled schema", !rejected.ok());
        check.eq("fails at schema_semantic layer", "import_invalid_schema_semantic", rejected.code());

        Path shortReasonReply = writeResponse(project, "short-reason.json", exported.report(),
                "ACCEPT", "NONE", "Short ok", null, null);
        var accepted = PlanReviewStore.importManual(new PlanReviewStore.ImportRequest(
                project, "pin-01", shortReasonReply, null, T0.plusSeconds(10)));
        check.that("response satisfying saved schema passes", accepted.ok());
    }

    private void malformedImportPreservesAcceptedState(Check check, Path project) throws Exception {
        Path plan = writePlan(project, "plan.md", "# Plan\n\nKeep simple.\n");
        var exported = PlanReviewStore.exportManual(new PlanReviewStore.ExportRequest(
                project, "diag-01", plan, "", "plan", null, List.of(), 1, T0));
        Path validReply = writeResponse(project, "valid.json", exported.report(),
                "ACCEPT", "NONE", "Solid", null, null);
        var first = PlanReviewStore.importManual(new PlanReviewStore.ImportRequest(
                project, "diag-01", validReply, null, T0.plusSeconds(5)));
        check.eq("initial accepted status is NO_BLOCKERS", "NO_BLOCKERS", first.report().get("status"));

        // Now import a broken duplicate-key JSON; accepted status MUST stay NO_BLOCKERS and diagnostic recorded.
        Path broken = project.resolve("broken.json");
        Files.writeString(broken, "{\"verdict\":\"ACCEPT\",\"verdict\":\"REJECT\"}", StandardCharsets.UTF_8);
        var bad = PlanReviewStore.importManual(new PlanReviewStore.ImportRequest(
                project, "diag-01", broken, null, T0.plusSeconds(10)));
        check.that("malformed import returns ok=false", !bad.ok());
        check.eq("layer is decode", "decode", bad.report().get("layer"));
        check.eq("last accepted status NO_BLOCKERS preserved", "NO_BLOCKERS", bad.report().get("status"));

        var st = PlanReviewStore.status(project, "diag-01");
        check.eq("status remains NO_BLOCKERS after bad import", "NO_BLOCKERS", st.report().get("status"));
        check.eq("receipt_count remains 1", 1L, st.report().get("receipt_count"));
    }

    private void idempotentDuplicateAndStickyConflict(Check check, Path project) throws Exception {
        Path plan = writePlan(project, "plan.md", "# Plan\n\nContent.\n");
        var exported = PlanReviewStore.exportManual(new PlanReviewStore.ExportRequest(
                project, "conf-01", plan, "", "plan", null, List.of(), 1, T0));

        Path replyA = writeResponse(project, "reply-a.json", exported.report(),
                "ACCEPT", "NONE", "Approved cleanly", null, null);
        Path replyAReformatted = project.resolve("reply-a-compact.json");
        Files.writeString(replyAReformatted,
                Json.write(Json.parseObjectStrict(Files.readString(replyA, StandardCharsets.UTF_8))),
                StandardCharsets.UTF_8);

        var first = PlanReviewStore.importManual(new PlanReviewStore.ImportRequest(
                project, "conf-01", replyA, "reviewer-1", T0.plusSeconds(5)));
        check.that("first import accepted", first.ok());
        check.eq("first import_action=accepted", "accepted", first.report().get("import_action"));

        var dup = PlanReviewStore.importManual(new PlanReviewStore.ImportRequest(
                project, "conf-01", replyAReformatted, "reviewer-1", T0.plusSeconds(10)));
        check.that("identical re-import is idempotent", dup.ok());
        check.eq("import_action=idempotent_duplicate", "idempotent_duplicate", dup.report().get("import_action"));
        check.eq("receipt_count stays 1", 1L, dup.report().get("receipt_count"));

        Map<String, Object> reordered = new java.util.TreeMap<>(Json.parseObjectStrict(
                Files.readString(replyA, StandardCharsets.UTF_8)));
        Path replyReordered = project.resolve("reply-a-reordered.json");
        Files.writeString(replyReordered, Json.write(reordered), StandardCharsets.UTF_8);
        var sameKeys = PlanReviewStore.importManual(new PlanReviewStore.ImportRequest(
                project, "conf-01", replyReordered, "reviewer-1", T0.plusSeconds(12)));
        check.eq("reordered keys stay one receipt", "idempotent_duplicate", sameKeys.report().get("import_action"));

        Path replyB = writeResponse(project, "reply-b.json", exported.report(),
                "REJECT", "HIGH", "Found flaw", "objection", "Missing rollback guard");
        var conflict = PlanReviewStore.importManual(new PlanReviewStore.ImportRequest(
                project, "conf-01", replyB, "reviewer-1", T0.plusSeconds(15)));
        check.that("different valid response triggers conflict (ok=false)", !conflict.ok());
        check.eq("code is receipt_conflict", "receipt_conflict", conflict.code());
        check.eq("status is INCOMPLETE_REVIEW", "INCOMPLETE_REVIEW", conflict.report().get("status"));
        check.eq("both receipts preserved", 2L, conflict.report().get("receipt_count"));

        // Re-importing EITHER A or B MUST keep CONFLICT (sticky conflict).
        var reimportA = PlanReviewStore.importManual(new PlanReviewStore.ImportRequest(
                project, "conf-01", replyA, "reviewer-1", T0.plusSeconds(20)));
        check.that("re-importing first receipt keeps CONFLICT", !reimportA.ok());
        check.eq("re-importing A -> conflict_retained", "conflict_retained", reimportA.report().get("import_action"));
        check.eq("status stays INCOMPLETE_REVIEW on A", "INCOMPLETE_REVIEW", reimportA.report().get("status"));

        var reimportB = PlanReviewStore.importManual(new PlanReviewStore.ImportRequest(
                project, "conf-01", replyB, "reviewer-1", T0.plusSeconds(25)));
        check.that("re-importing second receipt keeps CONFLICT", !reimportB.ok());
        check.eq("re-importing B -> conflict_retained", "conflict_retained", reimportB.report().get("import_action"));
        check.eq("status stays INCOMPLETE_REVIEW on B", "INCOMPLETE_REVIEW", reimportB.report().get("status"));
    }

    private void cliHelpAndEndToEnd(Check check, Path project) throws Exception {
        Cli cli = new Cli();
        String helpOut = captureStdout(() -> {
            int code = cli.run(new String[]{"plan-review", "--help"});
            check.eq("plan-review --help exits 0", 0, code);
        });
        check.contains("plan-review --help prints usage", helpOut, "usage: oseer plan-review");
        check.that("help creates no runs directory", !Files.exists(project.resolve(".oseer")));

        Path plan = writePlan(project, "cli-plan.md", "# CLI Plan\n\nExport and import.\n");
        String exportJson = captureStdout(() -> {
            int code = cli.run(new String[]{
                    "plan-review", "export",
                    "--project", project.toString(),
                    "--plan", plan.toString(),
                    "--run-id", "cli-01",
                    "--scope", "architecture",
                    "--goal", "Verify CLI flow"
            });
            check.eq("CLI export exits 0", 0, code);
        });
        Map<String, Object> exported = Json.parseObjectStrict(exportJson.strip());
        check.eq("CLI export status=AWAITING_REVIEW", "AWAITING_REVIEW", exported.get("status"));

        Path reply = writeResponse(project, "cli-reply.json", exported,
                "AMEND", "MEDIUM", "Clarify rollback", "amendment", "Add explicit rollback step");
        String importJson = captureStdout(() -> {
            int code = cli.run(new String[]{
                    "plan-review", "import",
                    "--project", project.toString(),
                    "--run-id", "cli-01",
                    "--response", reply.toString(),
                    "--reviewer-claim", "independent-gpt"
            });
            check.eq("CLI import of valid AMEND exits 0", 0, code);
        });
        Map<String, Object> imported = Json.parseObjectStrict(importJson.strip());
        check.eq("CLI import AMEND+MEDIUM -> DISAGREEMENT_REMAINS", "DISAGREEMENT_REMAINS", imported.get("status"));

        String statusJson = captureStdout(() -> {
            int code = cli.run(new String[]{
                    "plan-review", "status",
                    "--project", project.toString(),
                    "--run-id", "cli-01"
            });
            check.eq("CLI status exits 0", 0, code);
        });
        Map<String, Object> status = Json.parseObjectStrict(statusJson.strip());
        check.eq("CLI status matches DISAGREEMENT_REMAINS", "DISAGREEMENT_REMAINS", status.get("status"));
    }

    private static void checkValid(Check check, String label, Map<String, Object> payload,
                                   Object schema, ReviewResponseValidator.ExpectedAssignment expected) {
        byte[] bytes = Json.write(payload).getBytes(StandardCharsets.UTF_8);
        var res = ReviewResponseValidator.validateRawBytes(bytes, schema, expected);
        check.that(label + " is valid (errors=" + res.errors() + ")", res.valid());
    }

    private static void checkInvalid(Check check, String label, Map<String, Object> payload,
                                     Object schema, ReviewResponseValidator.ExpectedAssignment expected,
                                     String expectedLayer) {
        byte[] bytes = Json.write(payload).getBytes(StandardCharsets.UTF_8);
        var res = ReviewResponseValidator.validateRawBytes(bytes, schema, expected);
        check.that(label + " is rejected at " + expectedLayer + " (got valid=" + res.valid() + " layer=" + res.layer() + ")",
                !res.valid() && expectedLayer.equals(res.layer()));
    }

    private static Map<String, Object> validBase(String verdict) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("schemaVersion", 1L);
        m.put("assignmentId", "fixture-slot");
        m.put("decisionId", "FIX-01");
        m.put("revisionHash", HASH_A);
        m.put("rubricHash", HASH_B);
        m.put("contextHash", HASH_C);
        m.put("verdict", verdict);
        m.put("reason", "Fixture reason");
        m.put("severity", "NONE");
        m.put("evidenceRefs", List.of());
        return m;
    }

    private static Path writePlan(Path dir, String name, String content) throws IOException {
        Files.createDirectories(dir);
        Path file = dir.resolve(name);
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }

    private static Path writeResponse(Path dir, String filename, Map<String, Object> exportReport,
                                      String verdict, String severity, String reason,
                                      String branchKey, Object branchVal) throws IOException {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("schemaVersion", 1L);
        payload.put("assignmentId", exportReport.get("assignment_id"));
        payload.put("decisionId", exportReport.get("decision_id"));
        payload.put("revisionHash", exportReport.get("revision_hash"));
        payload.put("rubricHash", exportReport.get("rubric_hash"));
        payload.put("contextHash", exportReport.get("context_hash"));
        payload.put("verdict", verdict);
        payload.put("severity", severity);
        payload.put("reason", reason);
        payload.put("evidenceRefs", List.of("PLAN-DOC"));
        if (branchKey != null) payload.put(branchKey, branchVal);
        Path file = dir.resolve(filename);
        Files.writeString(file, Json.writePretty(payload), StandardCharsets.UTF_8);
        return file;
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static String captureStdout(ThrowingRunnable action) throws Exception {
        PrintStream original = System.out;
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        System.setOut(new PrintStream(buffer, true, StandardCharsets.UTF_8));
        try {
            action.run();
        } finally {
            System.setOut(original);
        }
        return buffer.toString(StandardCharsets.UTF_8);
    }

    private static void deleteTree(Path root) {
        if (!Files.exists(root)) return;
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try { Files.deleteIfExists(path); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }
}
