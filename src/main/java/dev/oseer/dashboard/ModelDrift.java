package dev.oseer.dashboard;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The board launches exactly what it showed, or not at all.
 *
 * The dry run reports the cast it would dispatch. Any stage the person changed — a profile
 * pin, a model, or an effort — that the cast does not honour, and any cast row the dry run
 * refused, is {@code model_drift}. The preview is refused instead of starting a run on a
 * cast nobody chose. A missing row is drift, including prepare and plan-review: those stages
 * emit a cast row or a skipped reason, and a silent absence is not a pass. A stage the
 * workflow will skip is reported in {@code skipped}, not as drift.
 */
final class ModelDrift {
    private ModelDrift() {}

    record Result(List<Map<String, Object>> drift, List<String> unverified, List<Map<String, Object>> cast,
                  List<String> skipped) {
        boolean refused() { return !drift.isEmpty(); }
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> cast(Map<String, Object> result) {
        if (result == null) return List.of();
        Object cast = result.get("cast");
        if (cast == null && result.get("summary") instanceof Map<?, ?> summary) cast = summary.get("cast");
        if (!(cast instanceof List<?> rows)) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object row : rows) if (row instanceof Map<?, ?> map) out.add((Map<String, Object>) map);
        return out;
    }

    static Result check(Map<String, Object> params, Map<String, Object> result) {
        List<Map<String, Object>> cast = cast(result);
        List<Map<String, Object>> drift = new ArrayList<>();
        List<String> unverified = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        Set<String> skippedNames = skippedStages(result);
        Map<String, String> models = strings(params == null ? null : params.get("model"));
        Map<String, String> pins = strings(params == null ? null : params.get("use"));
        Map<String, String> efforts = strings(params == null ? null : params.get("effort"));
        Set<String> stages = new LinkedHashSet<>();
        stages.addAll(pins.keySet());
        stages.addAll(models.keySet());
        stages.addAll(efforts.keySet());
        Set<String> drifted = new LinkedHashSet<>();
        for (String stage : stages) {
            Map<String, Object> row = rowFor(cast, stage);
            String expectedModel = models.get(stage);
            String pinned = pins.get(stage);
            String expectedEffort = efforts.get(stage);
            if (row == null) {
                if (skippedNames.contains(stage)) {
                    skipped.add(stage);
                    continue;
                }
                drift.add(item(stage, expectedModel, null, pinned, null, expectedEffort, null,
                        "the dry run has no cast row for this stage"));
                drifted.add(stage);
                continue;
            }
            if (skippedNames.contains(stage) || skippedRow(row)) {
                skipped.add(stage);
                continue;
            }
            String actualModel = text(row.get("model"));
            String actualEffort = text(row.get("effort"));
            boolean profileMoved = pinned != null && !pinned.equals(text(row.get("profile")));
            boolean modelMismatch = expectedModel != null && !expectedModel.equals(actualModel == null ? "" : actualModel);
            boolean effortDropped = expectedEffort != null && !expectedEffort.equals(actualEffort == null ? "" : actualEffort);
            if (modelMismatch || profileMoved || effortDropped || row.get("refused") != null) {
                drift.add(item(stage, expectedModel, actualModel, pinned, row.get("profile"),
                        expectedEffort, actualEffort, text(row.get("message"))));
                drifted.add(stage);
            }
        }
        for (Map<String, Object> row : cast) {
            if (row.get("refused") == null) continue;
            String stage = String.valueOf(row.get("stage"));
            if (drifted.contains(stage) || skipped.contains(stage)) continue;
            drift.add(item(stage, models.get(stage), text(row.get("model")), pins.get(stage), row.get("profile"),
                    efforts.get(stage), text(row.get("effort")), text(row.get("message"))));
        }
        return new Result(drift, unverified, cast, List.copyOf(skipped));
    }

    /** Stages the person named with a non-blank profile, model, or effort. */
    static Set<String> selectedStages(Map<String, Object> params) {
        Set<String> selected = new LinkedHashSet<>();
        if (params == null) return selected;
        for (String key : List.of("use", "model", "effort")) {
            selected.addAll(strings(params.get(key)).keySet());
        }
        return selected;
    }

    /** Stages the dry run says it will not dispatch, from the result or its summary map. */
    static Set<String> skippedStages(Map<String, Object> result) {
        Set<String> names = new LinkedHashSet<>();
        if (result == null) return names;
        collectSkipped(names, result.get("skipped_stages"));
        if (result.get("summary") instanceof Map<?, ?> summary) {
            collectSkipped(names, summary.get("skipped_stages"));
        }
        return names;
    }

    private static void collectSkipped(Set<String> names, Object raw) {
        if (!(raw instanceof List<?> rows)) return;
        for (Object row : rows) {
            if (row instanceof String name && !name.isBlank()) names.add(name);
            else if (row instanceof Map<?, ?> map && map.get("stage") != null) {
                names.add(String.valueOf(map.get("stage")));
            }
        }
    }

    private static boolean skippedRow(Map<String, Object> row) {
        Object flag = row.get("skipped");
        if (flag instanceof Boolean skipped) return skipped;
        if (flag == null) return false;
        String text = String.valueOf(flag).trim();
        return !text.isEmpty() && !"false".equalsIgnoreCase(text);
    }

    private static Map<String, Object> rowFor(List<Map<String, Object>> cast, String stage) {
        for (Map<String, Object> candidate : cast) {
            if (stage.equals(candidate.get("stage"))) return candidate;
        }
        return null;
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static Map<String, Object> item(String stage, String expectedModel, String actualModel,
                                            String expectedProfile, Object actualProfile,
                                            String expectedEffort, String actualEffort, String message) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("stage", stage);
        if (expectedModel != null) item.put("expected_model", expectedModel);
        if (actualModel != null) item.put("actual_model", actualModel);
        if (expectedProfile != null) item.put("expected_profile", expectedProfile);
        if (actualProfile != null) item.put("actual_profile", actualProfile);
        if (expectedEffort != null) item.put("expected_effort", expectedEffort);
        if (actualEffort != null) item.put("actual_effort", actualEffort);
        if (message != null && !message.isBlank()) item.put("message", message);
        return item;
    }

    private static Map<String, String> strings(Object raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> map) {
            map.forEach((key, value) -> {
                String text = value == null ? "" : String.valueOf(value).trim();
                if (!text.isEmpty()) out.put(String.valueOf(key), text);
            });
        }
        return out;
    }

    static String describe(List<Map<String, Object>> drift) {
        List<String> parts = new ArrayList<>();
        for (Map<String, Object> item : drift) {
            String stage = String.valueOf(item.get("stage"));
            String message = item.get("message") == null ? "" : " (" + item.get("message") + ")";
            if (item.get("expected_model") != null) {
                parts.add(stage + ": chose " + item.get("expected_model") + ", the run would use "
                        + Objects.requireNonNullElse(item.get("actual_model"), "the CLI default") + message);
            } else if (item.get("expected_profile") != null) {
                parts.add(stage + ": chose profile " + item.get("expected_profile") + ", the run would use "
                        + Objects.requireNonNullElse(item.get("actual_profile"), "another profile") + message);
            } else if (item.get("expected_effort") != null) {
                parts.add(stage + ": chose effort " + item.get("expected_effort") + ", the run would use "
                        + Objects.requireNonNullElse(item.get("actual_effort"), "none") + message);
            } else {
                parts.add(stage + ": the dry run refused this stage" + message);
            }
        }
        return String.join("; ", parts);
    }
}
