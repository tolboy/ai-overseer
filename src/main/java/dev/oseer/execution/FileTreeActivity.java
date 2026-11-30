package dev.oseer.execution;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Last time a tree of files grew or appeared. A Grok session can be silent on stdout for the
 * whole call and still be writing {@code updates.jsonl}; stall detection has to see that.
 */
final class FileTreeActivity {
    private final Path root;
    private final Map<String, Long> signatures = new HashMap<>();
    private long lastActivity = System.nanoTime();
    private long lastBytes;
    /** The stall loop asks ten times a second; a session tree is walked four times a second at most. */
    static final long POLL_EVERY_NANOS = 250_000_000L;
    private long lastPoll = Long.MIN_VALUE;

    FileTreeActivity(Path root) {
        this.root = root;
    }

    Path root() { return root; }

    synchronized long lastBytes() { return lastBytes; }

    /** Nanoseconds of the last observed growth, or of construction if nothing has grown yet. */
    synchronized long activityNanos() {
        long now = System.nanoTime();
        if (lastPoll == Long.MIN_VALUE || now - lastPoll >= POLL_EVERY_NANOS) {
            lastPoll = now;
            poll();
        }
        return lastActivity;
    }

    private void poll() {
        if (root == null || !Files.isDirectory(root)) return;
        long total = 0;
        boolean grew = false;
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path file : (Iterable<Path>) walk.filter(Files::isRegularFile)::iterator) {
                String name = file.getFileName().toString();
                if (name.endsWith(".lock")) continue;
                long size = Files.size(file);
                long mtime = Files.getLastModifiedTime(file).toMillis();
                total += size;
                long signature = size * 1_000_000_003L + mtime;
                Long previous = signatures.put(file.toString(), signature);
                if (previous == null || previous != signature) grew = true;
            }
        } catch (IOException ignored) {
            return;
        }
        lastBytes = total;
        if (grew) lastActivity = System.nanoTime();
    }
}
