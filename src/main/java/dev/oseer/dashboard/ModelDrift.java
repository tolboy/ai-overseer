package dev.oseer.dashboard;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The board launches exactly what it showed, or not at all.
 *
 * The board sends a model for every stage it shows. The dry run reports the cast it would
 * dispatch; any stage whose model there differs from the one the person saw (a routing rule,
 * a profile that cannot carry the model, an edited profile) is {@code model_drift}, and the
 * preview is refused instead of starting a run on models nobody chose.
 */
final class ModelDrift {
    private ModelDrift() {}

    record Result(List<Map<String, Object>> drift, List<String> unverified, List<Map<String, Object>> cast) {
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
        Map<String, String> expected = strings(params == null ? null : params.get("model"));
        Map<String, String> pins = strings(params == null ? null : params.get("use"));
        for (Map.Entry<String, String> want : expected.entrySet()) {
            Map<String, Object> row = cast.stream()
                    .filter(candidate -> want.getKey().equals(candidate.get("stage"))).findFirst().orElse(null);
            if (row == null) {
                unverified.add(want.getKey());
                continue;
            }
            String actual = row.get("model") == null ? null : String.valueOf(row.get("model"));
            String pinned = pins.get(want.getKey());
            boolean profileMoved = pinned != null && !pinned.equals(row.get("profile"));
            if (!want.getValue().equals(actual) || profileMoved || row.get("refused") != null) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("stage", want.getKey());
                item.put("expected_model", want.getValue());
                item.put("actual_model", actual);
                if (pinned != null) item.put("expected_profile", pinned);
                item.put("actual_profile", row.get("profile"));
                if (row.get("message") != null) item.put("message", row.get("message"));
                drift.add(item);
            }
        }
        return new Result(drift, unverified, cast);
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
            parts.add(item.get("stage") + ": chose " + item.get("expected_model") + ", the run would use "
                    + Objects.requireNonNullElse(item.get("actual_model"), "the CLI default")
                    + (item.get("message") != null ? " (" + item.get("message") + ")" : ""));
        }
        return String.join("; ", parts);
    }
}
