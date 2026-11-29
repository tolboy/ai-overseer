package dev.oseer.planreview;

import dev.oseer.BundledResources;
import dev.oseer.json.Json;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Deterministic manifest, rubric, opaque assignment identity, hashing, and blind Round-1 prompt
 * construction for single-Markdown {@code oseer plan-review}.
 */
public final class PlanReviewBundle {

    public static final int SCHEMA_VERSION = 1;
    public static final int PROTOCOL_VERSION = 1;
    public static final String DECISION_ID = "PLAN-01";
    public static final String DEFAULT_TARGET_SCOPE = "plan";
    public static final String DEFAULT_EVIDENCE_REF = "PLAN-DOC";
    public static final String READY_FILE = "export-ready.json";
    public static final String LOCK_NAME = ".plan-review.lock";
    public static final String INTENT_FILE = "intent.json";
    public static final String AUTHOR_INTENT_FILE = "intent-author.json";
    public static final String AUTHOR_RECEIPT_FILE = "author-response.json";
    public static final String AUTHOR_MODEL_FILE = "author-model.json";
    public static final String AUTHOR_PROMPT_FILE = "author-prompt.md";
    public static final String AUTHOR_ASSIGNMENT_FILE = "author-assignment.json";
    public static final String PLAN_DIFF_FILE = "input/plan.diff";
    public static final String STRUCTURAL_SCHEMA_RESOURCE =
            "/dev/oseer/planreview/plan-review-response.structural.json";
    public static final String RUN_ID_REGEX = "[a-zA-Z0-9][a-zA-Z0-9._-]{0,79}";
    /** Marker on receipts this controller published. A file without it is not an accepted review. */
    public static final String PUBLISHER = "oseer-plan-review";
    /** Side record the controller writes. A receipt is accepted only when this file names its hash and nonce. */
    public static final String PUBLISH_FILE = "controller-publish.json";

    public static String newPublishNonce() {
        byte[] bytes = new byte[16];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private PlanReviewBundle() {}

    public static void requireValidRunId(String runId) {
        if (runId == null || !runId.matches(RUN_ID_REGEX)) {
            throw new IllegalArgumentException("unsafe run id: " + runId);
        }
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** Decode exact UTF-8 bytes, failing closed on malformed or unmappable sequences. */
    public static String decodeStrictUtf8(byte[] bytes, String label) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException invalid) {
            throw new IllegalArgumentException(label + " is not valid UTF-8: " + invalid.getMessage(), invalid);
        }
    }

    public static byte[] bundledStructuralSchemaBytes() {
        return BundledResources.readText(STRUCTURAL_SCHEMA_RESOURCE).getBytes(StandardCharsets.UTF_8);
    }

    public static List<String> normalizeInventory(List<String> extraRefs) {
        Set<String> refs = new LinkedHashSet<>();
        refs.add(DEFAULT_EVIDENCE_REF);
        if (extraRefs != null) {
            for (String ref : extraRefs) {
                if (ref == null || ref.isBlank()) {
                    throw new IllegalArgumentException("evidence ref must be non-blank");
                }
                String trimmed = ref.strip();
                if (trimmed.length() > 180) {
                    throw new IllegalArgumentException("evidence ref exceeds 180 chars: " + trimmed);
                }
                refs.add(trimmed);
            }
        }
        return List.copyOf(refs);
    }

    public static Map<String, Object> buildRubric(String decisionId, String revisionHash,
                                                  String targetScope, int maxRounds) {
        Map<String, Object> rubric = new LinkedHashMap<>();
        rubric.put("schemaVersion", (long) SCHEMA_VERSION);
        rubric.put("protocolVersion", (long) PROTOCOL_VERSION);
        rubric.put("decisionId", decisionId);
        rubric.put("revisionHash", revisionHash);
        rubric.put("targetScope", targetScope);
        rubric.put("requiredSlots", 1L);
        rubric.put("maxRounds", (long) maxRounds);
        Map<String, Object> policy = new LinkedHashMap<>();
        policy.put("rejectAlwaysBlocks", true);
        policy.put("amendBlockingSeverities", List.of("MEDIUM", "HIGH", "CRITICAL"));
        policy.put("needsSpikeStopsForExperiment", true);
        policy.put("abstainYieldsIncomplete", true);
        rubric.put("blockingPolicy", policy);
        return rubric;
    }

    /**
     * Versioned canonical context manifest. Excludes author identity, author vendor claims,
     * and host filesystem paths so Round-1 stays blind and portable.
     */
    public static Map<String, Object> buildContextManifest(
            String runId, int round, String decisionId, String targetScope, String goal,
            String planFilename, String revisionHash, String rubricHash, String schemaHash,
            List<String> evidenceInventory) {
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("schemaVersion", (long) SCHEMA_VERSION);
        manifest.put("protocolVersion", (long) PROTOCOL_VERSION);
        manifest.put("purpose", "blind-plan-review-input");
        manifest.put("runId", runId);
        manifest.put("round", (long) round);
        manifest.put("decisionId", decisionId);
        manifest.put("targetScope", targetScope);
        manifest.put("goal", goal == null ? "" : goal);
        manifest.put("planFilename", planFilename);
        manifest.put("revisionHash", revisionHash);
        manifest.put("rubricHash", rubricHash);
        manifest.put("schemaHash", schemaHash);
        manifest.put("evidenceInventory", new ArrayList<>(evidenceInventory));
        return manifest;
    }

    /**
     * Opaque assignment identifier containing no author or vendor hint.
     */
    public static String opaqueAssignmentId(String runId, int round, String contextHash) {
        return "pr-" + runId + "-r" + round + "-" + contextHash.substring(0, 12);
    }

    public static Map<String, Object> buildAssignment(
            String runId, int round, String assignmentId, String decisionId,
            String revisionHash, String rubricHash, String contextHash,
            String targetScope, String expectedTransport, List<String> evidenceInventory) {
        Map<String, Object> assignment = new LinkedHashMap<>();
        assignment.put("schemaVersion", (long) SCHEMA_VERSION);
        assignment.put("protocolVersion", (long) PROTOCOL_VERSION);
        assignment.put("runId", runId);
        assignment.put("round", (long) round);
        assignment.put("assignmentId", assignmentId);
        assignment.put("decisionId", decisionId);
        assignment.put("revisionHash", revisionHash);
        assignment.put("rubricHash", rubricHash);
        assignment.put("contextHash", contextHash);
        assignment.put("targetScope", targetScope);
        assignment.put("expectedTransport", expectedTransport);
        assignment.put("evidenceInventory", new ArrayList<>(evidenceInventory));
        return assignment;
    }

    public static byte[] canonicalJsonBytes(Map<String, Object> object) {
        return (Json.writePretty(object) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    /** Object-key order is not part of the review. Arrays keep their order. */
    public static byte[] canonicalPayloadBytes(Object value) {
        return Json.write(canonicalize(value)).getBytes(StandardCharsets.UTF_8);
    }

    public static String canonicalPayloadSha256(Object value) {
        return sha256Hex(canonicalPayloadBytes(value));
    }

    private static Object canonicalize(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new TreeMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                sorted.put(String.valueOf(entry.getKey()), canonicalize(entry.getValue()));
            }
            return sorted;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object item : list) copy.add(canonicalize(item));
            return copy;
        }
        return value;
    }

    /**
     * Render a self-contained blind Round-1 prompt from the saved snapshot and assignment.
     * Embeds a ready-to-fill JSON binding block with exact IDs and hashes so the operator can
     * paste one prompt into a reviewer chat and import the reply without copying hashes by hand.
     */
    public static String renderBlindPrompt(
            String planContent, String goal, String targetScope,
            Map<String, Object> assignment, List<String> evidenceInventory,
            Map<String, Object> rubric) {
        Map<String, Object> template = new LinkedHashMap<>();
        template.put("schemaVersion", (long) SCHEMA_VERSION);
        template.put("assignmentId", assignment.get("assignmentId"));
        template.put("decisionId", assignment.get("decisionId"));
        template.put("revisionHash", assignment.get("revisionHash"));
        template.put("rubricHash", assignment.get("rubricHash"));
        template.put("contextHash", assignment.get("contextHash"));
        template.put("verdict", "<ACCEPT | AMEND | REJECT | NEEDS_SPIKE | ABSTAIN>");
        template.put("severity", "<NONE | LOW | MEDIUM | HIGH | CRITICAL>");
        template.put("reason", "<concise concrete rationale grounded in the plan>");
        template.put("evidenceRefs", new ArrayList<>(evidenceInventory));

        StringBuilder out = new StringBuilder();
        out.append("# Independent Blind Plan Review (Round ").append(assignment.get("round")).append(")\n\n");
        out.append("Act as an independent software architect reviewing the plan below. ")
                .append("Do not assume the plan is correct. Distinguish verified facts, hypotheses, and unknowns.\n\n");
        out.append("## Review Scope\n\n");
        out.append("- **Decision ID:** `").append(assignment.get("decisionId")).append("`\n");
        out.append("- **Target Scope:** `").append(targetScope).append("`\n");
        if (goal != null && !goal.isBlank()) {
            out.append("- **Goal:** ").append(goal).append('\n');
        }
        out.append("- **Allowed `evidenceRefs`:** `").append(String.join("`, `", evidenceInventory)).append("`\n\n");
        if (rubric != null && !rubric.isEmpty()) {
            out.append("## Frozen rubric\n\n");
            out.append("Apply this saved rubric. Do not invent a stricter or looser blocking policy.\n\n");
            out.append("```json\n");
            out.append(Json.writePretty(rubric)).append('\n');
            out.append("```\n\n");
        }

        out.append("## Plan Under Review (verbatim snapshot)\n\n");
        out.append("````markdown\n");
        out.append(planContent);
        if (!planContent.endsWith("\n")) out.append('\n');
        out.append("````\n\n");

        out.append("## Output Contract\n\n");
        out.append("Return **one single strict JSON object** (no duplicate keys, valid RFC 8259 numbers, ")
                .append("no trailing commentary outside the JSON). Preserve the exact binding fields ")
                .append("(`schemaVersion`, `assignmentId`, `decisionId`, `revisionHash`, `rubricHash`, `contextHash`) ")
                .append("from the template below unchanged.\n\n");
        out.append("Verdict branch rules (mutually exclusive — include ONLY the branch matching `verdict`):\n");
        out.append("- `ACCEPT`: omit `amendment`, `objection`, `abstention`, `experiment`.\n");
        out.append("- `AMEND`: include non-empty `amendment` (concrete replacement/change).\n");
        out.append("- `REJECT`: include non-empty `objection` (verifiable blocking objection; any `REJECT` blocks).\n");
        out.append("- `NEEDS_SPIKE`: include `experiment: {\"hypothesis\": \"...\", \"procedure\": \"...\", \"criterion\": \"...\"}`.\n");
        out.append("- `ABSTAIN`: include non-empty `abstention` (marks review incomplete).\n\n");
        out.append("### Ready-to-Fill Binding Block\n\n");
        out.append("```json\n");
        out.append(Json.writePretty(template)).append('\n');
        out.append("```\n");
        return out.toString();
    }

    /**
     * Round-2 context manifest binding the R1 receipt, author reconciliation response, and
     * (when REVISE) the controller-generated diff. On REBUT, {@code revisionHash} stays
     * identical to R1 while {@code contextHash} and {@code assignmentId} reflect R2 inputs.
     */
    public static Map<String, Object> buildR2ContextManifest(
            String runId, String decisionId, String targetScope, String goal,
            String planFilename, String revisionHash, String rubricHash, String schemaHash,
            List<String> evidenceInventory, String priorReceiptSha256, String authorResponseSha256,
            String authorAction, String planDiffSha256) {
        Map<String, Object> manifest = buildContextManifest(
                runId, 2, decisionId, targetScope, goal, planFilename, revisionHash,
                rubricHash, schemaHash, evidenceInventory);
        manifest.put("purpose", "reconciliation-plan-review-input");
        manifest.put("priorRoundReceiptSha256", priorReceiptSha256);
        manifest.put("authorResponseSha256", authorResponseSha256);
        manifest.put("authorAction", authorAction);
        if (planDiffSha256 != null) {
            manifest.put("planDiffSha256", planDiffSha256);
        }
        return manifest;
    }

    /** Render the Round-2 author reconciliation prompt for a single blocking PLAN-01 finding. */
    public static String renderAuthorReconciliationPrompt(
            String planContent, String goal, String targetScope,
            String authorAssignmentId, String baseRevisionHash,
            Map<String, Object> r1Payload) {
        Map<String, Object> template = new LinkedHashMap<>();
        template.put("schemaVersion", (long) SCHEMA_VERSION);
        template.put("assignmentId", authorAssignmentId);
        template.put("decisionId", DECISION_ID);
        template.put("baseRevisionHash", baseRevisionHash);
        template.put("action", "<REVISE | REBUT>");
        template.put("responses", List.of(Map.of(
                "findingId", DECISION_ID,
                "disposition", "<ACCEPTED | REBUTTED | PARTIALLY_ADDRESSED>",
                "rationale", "<concrete response to the Round-1 blocking finding>")));
        template.put("revisedPlanMarkdown", "<full revised Markdown plan; REQUIRED for REVISE, OMIT for REBUT>");

        StringBuilder out = new StringBuilder();
        out.append("# Plan Reconciliation — Author Response (Round 2)\n\n");
        out.append("An independent reviewer raised a blocking finding on your plan for `")
                .append(DECISION_ID).append("` (scope `").append(targetScope).append("`). ")
                .append("Respond with either `REVISE` (supplying the full updated Markdown plan) or ")
                .append("`REBUT` (explaining concretely why the current revision should stand unchanged).\n\n");
        if (goal != null && !goal.isBlank()) {
            out.append("- **Goal:** ").append(goal).append('\n');
        }
        out.append("- **Base Revision SHA-256:** `").append(baseRevisionHash).append("`\n\n");

        out.append("## Round-1 Blocking Finding (`").append(DECISION_ID).append("`)\n\n");
        out.append("- **Verdict / Severity:** `").append(r1Payload.get("verdict"))
                .append("` / `").append(r1Payload.get("severity")).append("`\n");
        out.append("- **Reason:** ").append(r1Payload.get("reason")).append('\n');
        if (r1Payload.get("objection") != null) {
            out.append("- **Objection:** ").append(r1Payload.get("objection")).append('\n');
        }
        if (r1Payload.get("amendment") != null) {
            out.append("- **Amendment:** ").append(r1Payload.get("amendment")).append('\n');
        }
        out.append('\n');

        out.append("## Current Plan Snapshot\n\n````markdown\n");
        out.append(planContent);
        if (!planContent.endsWith("\n")) out.append('\n');
        out.append("````\n\n");

        out.append("## Output Contract\n\n");
        out.append("Return **one single strict JSON object** matching the template below. ")
                .append("For `action: \"REVISE\"`, include non-empty `revisedPlanMarkdown` containing the full ")
                .append("updated Markdown plan (changed from the snapshot). For `action: \"REBUT\"`, ")
                .append("omit `revisedPlanMarkdown`.\n\n```json\n");
        out.append(Json.writePretty(template)).append("\n```\n");
        return out.toString();
    }

    /** Render the Round-2 reviewer prompt with R1 finding, author response, optional diff, and R2 binding. */
    public static String renderR2ReviewerPrompt(
            String planContent, String goal, String targetScope,
            Map<String, Object> assignment, List<String> evidenceInventory,
            Map<String, Object> r1Payload, Map<String, Object> authorResponse, String unifiedDiff) {
        Map<String, Object> template = new LinkedHashMap<>();
        template.put("schemaVersion", (long) SCHEMA_VERSION);
        template.put("assignmentId", assignment.get("assignmentId"));
        template.put("decisionId", assignment.get("decisionId"));
        template.put("revisionHash", assignment.get("revisionHash"));
        template.put("rubricHash", assignment.get("rubricHash"));
        template.put("contextHash", assignment.get("contextHash"));
        template.put("verdict", "<ACCEPT | AMEND | REJECT | NEEDS_SPIKE | ABSTAIN>");
        template.put("severity", "<NONE | LOW | MEDIUM | HIGH | CRITICAL>");
        template.put("reason", "<concise final Round-2 rationale>");
        template.put("evidenceRefs", List.of(DEFAULT_EVIDENCE_REF));

        StringBuilder out = new StringBuilder();
        out.append("# Independent Plan Review — Final Reconciliation (Round 2 of 2)\n\n");
        out.append("This is the final round. Review the author's response")
                .append(unifiedDiff != null ? " and the controller-generated diff" : " (rebuttal, plan unchanged)")
                .append(" and issue a final verdict on `").append(DECISION_ID).append("`.\n\n");
        out.append("- **Decision ID:** `").append(assignment.get("decisionId")).append("`\n");
        out.append("- **Target Scope:** `").append(targetScope).append("`\n");
        if (goal != null && !goal.isBlank()) {
            out.append("- **Goal:** ").append(goal).append('\n');
        }
        out.append("- **Allowed `evidenceRefs`:** `").append(String.join("`, `", evidenceInventory)).append("`\n\n");

        out.append("## Prior Round-1 Blocking Finding\n\n```json\n");
        out.append(Json.writePretty(r1Payload)).append("\n```\n\n");

        Map<String, Object> authorSummary = new LinkedHashMap<>();
        authorSummary.put("action", authorResponse.get("action"));
        authorSummary.put("responses", authorResponse.get("responses"));
        out.append("## Author Round-2 Response\n\n```json\n");
        out.append(Json.writePretty(authorSummary)).append("\n```\n\n");

        if (unifiedDiff != null && !unifiedDiff.isBlank()) {
            out.append("## Controller-Generated Plan Diff (R1 -> R2)\n\n```diff\n");
            out.append(unifiedDiff);
            if (!unifiedDiff.endsWith("\n")) out.append('\n');
            out.append("```\n\n");
        }

        out.append("## Plan Snapshot Under Final Review\n\n````markdown\n");
        out.append(planContent);
        if (!planContent.endsWith("\n")) out.append('\n');
        out.append("````\n\n");

        out.append("## Output Contract\n\n");
        out.append("Return **one single strict JSON object** preserving all Round-2 binding fields below unchanged.\n\n");
        out.append("### Ready-to-Fill Binding Block\n\n```json\n");
        out.append(Json.writePretty(template)).append("\n```\n");
        return out.toString();
    }

    /** Deterministic line-level unified diff between R1 and R2 plan snapshots (no external tools). */
    public static String unifiedLineDiff(String before, String after, String beforeLabel, String afterLabel) {
        List<String> a = splitLines(before);
        List<String> b = splitLines(after);
        int m = a.size();
        int n = b.size();
        int[][] lcs = new int[m + 1][n + 1];
        for (int i = m - 1; i >= 0; i--) {
            for (int j = n - 1; j >= 0; j--) {
                if (a.get(i).equals(b.get(j))) {
                    lcs[i][j] = lcs[i + 1][j + 1] + 1;
                } else {
                    lcs[i][j] = Math.max(lcs[i + 1][j], lcs[i][j + 1]);
                }
            }
        }
        StringBuilder diff = new StringBuilder();
        diff.append("--- ").append(beforeLabel).append('\n');
        diff.append("+++ ").append(afterLabel).append('\n');
        int i = 0;
        int j = 0;
        while (i < m && j < n) {
            if (a.get(i).equals(b.get(j))) {
                diff.append(' ').append(a.get(i)).append('\n');
                i++;
                j++;
            } else if (lcs[i + 1][j] >= lcs[i][j + 1]) {
                diff.append('-').append(a.get(i)).append('\n');
                i++;
            } else {
                diff.append('+').append(b.get(j)).append('\n');
                j++;
            }
        }
        while (i < m) diff.append('-').append(a.get(i++)).append('\n');
        while (j < n) diff.append('+').append(b.get(j++)).append('\n');
        return diff.toString();
    }

    private static List<String> splitLines(String text) {
        if (text == null || text.isEmpty()) return List.of();
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        if (normalized.endsWith("\n")) normalized = normalized.substring(0, normalized.length() - 1);
        return List.of(normalized.split("\n", -1));
    }
}
