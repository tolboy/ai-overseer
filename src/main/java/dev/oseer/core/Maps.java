package dev.oseer.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Null-safe, type-safe accessors over JSON/YAML boundary maps and lists.
 *
 * <p>JSON reports and append-only ledgers remain {@code Map<String, Object>} compatibility
 * boundaries. Centralizing safe extraction eliminates scattered {@code @SuppressWarnings("unchecked")}
 * casts and prevents {@link ClassCastException} and {@link NullPointerException} bugs when reading
 * older or partial records.
 */
public final class Maps {

    private Maps() {}

    public static Optional<String> optionalString(Map<?, ?> map, String key) {
        if (map == null || key == null) return Optional.empty();
        Object value = map.get(key);
        return value instanceof String text && !text.isBlank() ? Optional.of(text) : Optional.empty();
    }

    public static String nonBlankString(Object value) {
        return value instanceof String text && !text.isBlank() ? text : null;
    }

    public static String stringOrNull(Object value) {
        if (value == null) return null;
        String text = String.valueOf(value).strip();
        return text.isEmpty() ? null : text;
    }

    public static String stringOrDefault(Object value, String fallback) {
        return value instanceof String text ? text : fallback;
    }

    public static long longOf(Object value, long fallback) {
        return value instanceof Number number ? number.longValue() : fallback;
    }

    public static int intOf(Object value, int fallback) {
        return value instanceof Number number ? number.intValue() : fallback;
    }

    public static double doubleOf(Object value, double fallback) {
        if (value instanceof Number number && Double.isFinite(number.doubleValue())) {
            return number.doubleValue();
        }
        return fallback;
    }

    public static boolean boolOf(Object value) {
        return Boolean.TRUE.equals(value);
    }

    /** Creates a mutable {@code LinkedHashMap<String, Object>} copy of any map, or an empty map. */
    public static Map<String, Object> copyMap(Object raw) {
        Map<String, Object> copy = new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                copy.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return copy;
    }

    /** Returns a mutable copy if {@code raw} is a map, or {@code null} otherwise. */
    public static Map<String, Object> copyMapOrNull(Object raw) {
        return raw instanceof Map<?, ?> ? copyMap(raw) : null;
    }

    /** Returns an immutable snapshot of a list value, or an empty list if absent/non-list. */
    public static List<Object> listOf(Object raw) {
        if (!(raw instanceof List<?> items) || items.isEmpty()) return List.of();
        List<Object> copy = new ArrayList<>(items.size());
        copy.addAll(items);
        return copy;
    }

    /** Extracts string representations of non-null elements from a list value. */
    public static List<String> stringListOf(Object raw) {
        if (!(raw instanceof List<?> items) || items.isEmpty()) return List.of();
        List<String> result = new ArrayList<>(items.size());
        for (Object item : items) {
            if (item != null) result.add(String.valueOf(item));
        }
        return List.copyOf(result);
    }

    /** Extracts safe {@code Map<String, Object>} copies for each map element in a list value. */
    public static List<Map<String, Object>> mapListOf(Object raw) {
        if (!(raw instanceof List<?> items) || items.isEmpty()) return List.of();
        List<Map<String, Object>> result = new ArrayList<>(items.size());
        for (Object item : items) {
            if (item instanceof Map<?, ?> map) {
                result.add(copyMap(map));
            }
        }
        return result;
    }

    public static void putIfNonNull(Map<String, Object> target, String key, Object value) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(key, "key");
        if (value != null) target.put(key, value);
    }

    public static Object firstNonNull(Map<?, ?> map, String... keys) {
        if (map == null || keys == null) return null;
        for (String key : keys) {
            Object value = map.get(key);
            if (value != null) return value;
        }
        return null;
    }
}
