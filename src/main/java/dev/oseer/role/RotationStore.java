package dev.oseer.role;

import dev.oseer.core.Maps;
import dev.oseer.core.Preconditions;
import dev.oseer.json.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Resolves and persists per-role rotation counters under {@code .oseer/runs/rotation.json}.
 *
 * <p>A role dispatched by several workflow stages takes its position directly from the stage
 * index (nothing persisted); a single-stage role alternates across runs via the local counter.
 */
final class RotationStore {

    private RotationStore() {}

    static long rotationFor(Path root, String role, int stagePosition, boolean dryRun)
            throws IOException {
        if (stagePosition >= 0) return stagePosition;
        return nextRotation(root, role, dryRun);
    }

    static long nextRotation(Path root, String role, boolean dryRun) throws IOException {
        Preconditions.requireNonNull(root, "root");
        Preconditions.requireNonBlank(role, "role");
        Path file = root.resolve(".oseer/runs/rotation.json");
        Map<String, Object> state = new LinkedHashMap<>();
        if (Files.isRegularFile(file)) {
            Map<String, Object> parsed = Json.findLastObject(Files.readString(file));
            if (parsed != null) state.putAll(parsed);
        }
        long current = Maps.longOf(state.get(role), 0L);
        if (dryRun) return current;
        state.put(role, current + 1);
        Files.createDirectories(file.getParent());
        Files.writeString(file, Json.writePretty(state) + System.lineSeparator(), StandardCharsets.UTF_8);
        return current;
    }
}
