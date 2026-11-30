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
    private Path root;
    private final java.util.function.Supplier<Path> locate;
    private final Map<String, Long> signatures = new HashMap<>();
    private long lastActivity = System.nanoTime();
    private long lastBytes;
    /** The stall loop asks ten times a second; a session tree is walked four times a second at most. */
    static final long POLL_EVERY_NANOS = 250_000_000L;
    private long lastPoll = Long.MIN_VALUE;

    FileTreeActivity(Path root) {
        this(root, null);
    }

    /** {@code locate} finds the root again while it does not exist yet. */
    FileTreeActivity(Path root, java.util.function.Supplier<Path> locate) {
        this.root = root;
        this.locate = locate;
    }

    synchronized Path root() { return root; }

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
        if ((root == null || !Files.isDirectory(root)) && locate != null) {
            try {
                Path found = locate.get();
                if (found != null) root = found;
            } catch (RuntimeException unresolved) {
                // Keep the last answer; the next poll asks again.
            }
        }
        if (root == null || !Files.isDirectory(root)) return;
        long total = 0;
        boolean grew = false;
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path file : (Iterable<Path>) walk.filter(Files::isRegularFile)::iterator) {
                String name = file.getFileName().toString();
                if (name.endsWith(".lock")) continue;
                long size;
                long mtime;
                try {
                    size = Files.size(file);
                    mtime = Files.getLastModifiedTime(file).toMillis();
                } catch (IOException vanished) {
                    // A temp file gone between listing and reading, or one Windows has
                    // locked: skip it, not the growth already seen in the others.
                    continue;
                }
                total += size;
                long signature = size * 1_000_000_003L + mtime;
                Long previous = signatures.put(file.toString(), signature);
                if (previous == null || previous != signature) grew = true;
            }
        } catch (IOException | java.io.UncheckedIOException partial) {
            // A directory vanished mid-walk. What was seen before it still counts.
        }
        lastBytes = total;
        if (grew) lastActivity = System.nanoTime();
    }
}
