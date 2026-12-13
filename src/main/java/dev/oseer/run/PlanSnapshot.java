package dev.oseer.run;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;

/**
 * The contract exactly as a plan-only run's reviewer passed it, kept in that run's evidence.
 * The task file can be replanned or edited afterwards; the run still shows what it reviewed,
 * and anything built from the file can say that the file is no longer that plan.
 */
public final class PlanSnapshot {
    public static final String FILE = "plan-contract.yaml";

    private PlanSnapshot() {}

    public static void record(Path root, String runId, Path taskFile) throws IOException {
        if (root == null || runId == null || taskFile == null || !Files.isRegularFile(taskFile)) return;
        Path directory = root.resolve(".oseer/runs").resolve(runId);
        Files.createDirectories(directory);
        Files.copy(taskFile, directory.resolve(FILE), StandardCopyOption.REPLACE_EXISTING);
    }

    /** The reviewed copy for {@code runDirectory}, or {@code null} for a run that kept none. */
    public static Path of(Path runDirectory) {
        Path file = runDirectory.resolve(FILE);
        return Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) ? file : null;
    }

    /** Whether {@code current} no longer holds the bytes the run reviewed. */
    public static boolean changed(Path snapshot, Path current) {
        try {
            if (!Files.isRegularFile(current, LinkOption.NOFOLLOW_LINKS)) return true;
            return !Arrays.equals(Files.readAllBytes(snapshot), Files.readAllBytes(current));
        } catch (IOException unreadable) {
            return true;
        }
    }
}
