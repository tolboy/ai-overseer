package dev.oseer.run;

import dev.oseer.json.Json;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Which task contracts a planner wrote and nobody has touched since. Only those may be thrown
 * away and planned again without asking: a hand-written contract, or a draft a person edited,
 * carries requirements (a required browser check, preview settings, scenarios that do run) that
 * a redraft could quietly drop.
 */
public final class PlannerDrafts {
    static final String FILE = "planner-draft.json";

    private PlannerDrafts() {}

    /** Notes, in run {@code runId}'s evidence, the exact bytes the planner left in {@code taskFile}. */
    public static void record(Path root, String runId, String taskId, Path taskFile) {
        try {
            Path directory = root.resolve(".oseer/runs").resolve(runId);
            Files.createDirectories(directory);
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("task_id", taskId);
            value.put("sha256", digest(taskFile));
            dev.oseer.execution.ModelCheck.atomicWrite(directory.resolve(FILE), Json.write(value));
        } catch (Exception unwritable) {
            // Unrecorded means "treat as the person's": the safe reading.
        }
    }

    /** Whether the contract of {@code taskId} is byte for byte a draft some planner run recorded. */
    public static boolean unedited(Path root, String taskId) {
        Path file = root.resolve(".oseer/tasks").resolve(taskId + ".yaml");
        Path runs = root.resolve(".oseer/runs");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !Files.isDirectory(runs)) return false;
        String current;
        try {
            current = digest(file);
        } catch (IOException unreadable) {
            return false;
        }
        List<Path> recorded;
        try (var entries = Files.list(runs)) {
            recorded = entries.map(run -> run.resolve(FILE)).filter(Files::isRegularFile).toList();
        } catch (IOException unreadable) {
            return false;
        }
        for (Path draft : recorded) {
            try {
                Map<String, Object> value = Json.parseObject(Files.readString(draft));
                if (taskId.equals(value.get("task_id")) && current.equals(value.get("sha256"))) return true;
            } catch (Exception unreadable) {
                // One unreadable note hides only itself.
            }
        }
        return false;
    }

    private static String digest(Path file) throws IOException {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
