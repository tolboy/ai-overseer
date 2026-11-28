package dev.oseer.planreview;

import dev.oseer.BundledResources;
import dev.oseer.json.Json;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
    public static final String STRUCTURAL_SCHEMA_RESOURCE =
            "/dev/oseer/planreview/plan-review-response.structural.json";
    public static final String RUN_ID_REGEX = "[a-zA-Z0-9][a-zA-Z0-9._-]{0,79}";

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
        rubric.put("blockingPolicy", Map.of(
                "rejectAlwaysBlocks", true,
                "amendBlockingSeverities", List.of("MEDIUM", "HIGH", "CRITICAL"),
                "needsSpikeStopsForExperiment", true,
                "abstainYieldsIncomplete", true));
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

    /**
     * Render a self-contained blind Round-1 prompt from the saved snapshot and assignment.
     * Embeds a ready-to-fill JSON binding block with exact IDs and hashes so the operator can
     * paste one prompt into a reviewer chat and import the reply without copying hashes by hand.
     */
    public static String renderBlindPrompt(
            String planContent, String goal, String targetScope,
            Map<String, Object> assignment, List<String> evidenceInventory) {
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
        template.put("evidenceRefs", List.of(DEFAULT_EVIDENCE_REF));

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
        out.append("Blocking policy: any `REJECT` (any severity) or `AMEND` with severity `MEDIUM`/`HIGH`/`CRITICAL` blocks; ")
                .append("`NEEDS_SPIKE` stops for an empirical check; `ABSTAIN` marks the review incomplete.\n\n");
        out.append("### Ready-to-Fill Binding Block\n\n");
        out.append("```json\n");
        out.append(Json.writePretty(template)).append('\n');
        out.append("```\n");
        return out.toString();
    }
}
