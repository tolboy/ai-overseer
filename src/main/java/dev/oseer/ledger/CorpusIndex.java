package dev.oseer.ledger;

import dev.oseer.core.OseerLog;
import dev.oseer.json.Json;
import dev.oseer.json.JsonFile;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages the cached event-id index, append-only index log, compaction, segment tail
 * reconciliation, and integrity-conflict recording for {@link HomeCorpus}.
 */
final class CorpusIndex {

    private static final OseerLog LOG = OseerLog.of(CorpusIndex.class);
    private static final long COMPACT_ABOVE_BYTES = 1_000_000L;
    private static final Map<Path, Snapshot> CACHE = new ConcurrentHashMap<>();

    private record Snapshot(Map<String, String> index, long logSize, Map<String, Long> segments) {}

    private CorpusIndex() {}

    static Map<String, String> load(Path home) throws IOException {
        Path dir = HomeCorpus.directory(home);
        Path log = dir.resolve(HomeCorpus.INDEX_LOG);
        long logSize = Files.isRegularFile(log) ? Files.size(log) : 0L;
        Map<String, Long> sizes = segmentSizes(dir);
        Snapshot cached = CACHE.get(dir);
        if (cached != null && sizes != null && logSize >= cached.logSize()
                && !shrank(cached.segments(), sizes)) {
            Map<String, String> index = cached.index();
            for (Map.Entry<String, Long> entry : sizes.entrySet()) {
                long from = cached.segments().getOrDefault(entry.getKey(), 0L);
                if (entry.getValue() > from) {
                    readSegmentTail(home, dir.resolve(HomeCorpus.SEGMENTS).resolve(entry.getKey()), from, index);
                }
            }
            if (logSize > cached.logSize()) readIndexLog(log, cached.logSize(), index);
            CACHE.put(dir, new Snapshot(index, logSize, sizes));
            return index;
        }
        Map<String, String> rebuilt = rebuild(home);
        CACHE.put(dir, new Snapshot(rebuilt, logSize, sizes == null ? Map.of() : sizes));
        return rebuilt;
    }

    static void recordDelivery(Path home, Map<String, String> index, String eventId, String contentHash)
            throws IOException {
        Path dir = HomeCorpus.directory(home);
        index.put(eventId, contentHash);
        appendEntry(home, eventId, contentHash);
        compactIfNeeded(home, index);
        Map<String, Long> sizes = segmentSizes(dir);
        Path log = dir.resolve(HomeCorpus.INDEX_LOG);
        CACHE.put(dir, new Snapshot(index,
                Files.isRegularFile(log) ? Files.size(log) : 0L,
                sizes == null ? Map.of() : sizes));
    }

    static void invalidate(Path home) {
        CACHE.remove(HomeCorpus.directory(home));
    }

    static Map<String, String> readIndexFile(Path home) throws IOException {
        Map<String, String> index = new LinkedHashMap<>();
        Path file = HomeCorpus.directory(home).resolve(HomeCorpus.INDEX);
        if (!Files.isRegularFile(file)) return index;
        try {
            Map<String, Object> body = Json.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            Object events = body.get("events");
            if (events instanceof Map<?, ?> map) {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (entry.getValue() instanceof Map<?, ?> row) {
                        Object hash = row.get("hash");
                        if (hash != null) index.put(String.valueOf(entry.getKey()), String.valueOf(hash));
                    } else if (entry.getValue() != null) {
                        index.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
                    }
                }
            }
        } catch (RuntimeException corrupt) {
            LOG.warn("Corrupt corpus index file; rebuilding from segments: " + file, corrupt);
            index.clear();
        }
        return index;
    }

    static void persist(Path home, Map<String, String> index) throws IOException {
        Path target = HomeCorpus.directory(home).resolve(HomeCorpus.INDEX);
        if (Files.exists(target) && !Files.isRegularFile(target)) {
            throw new IOException("index.json is not a regular file: " + target);
        }
        Map<String, Object> events = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : index.entrySet()) {
            events.put(entry.getKey(), Map.of("hash", entry.getValue()));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("schema_version", HomeCorpus.SCHEMA_VERSION);
        body.put("events", events);
        JsonFile.writeAtomically(target, body);
        if (!Files.isRegularFile(target)) {
            throw new IOException("index.json could not be persisted as a regular file: " + target);
        }
    }

    static void writeConflict(Path home, String eventId, String existingHash,
                              String incomingHash, Map<String, Object> incoming) throws IOException {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("event_id", eventId);
        row.put("existing_hash", existingHash);
        row.put("incoming_hash", incomingHash);
        row.put("at", Instant.now().toString());
        row.put("incoming", incoming);
        HomeCorpus.appendLine(HomeCorpus.directory(home).resolve(HomeCorpus.CONFLICTS), Json.write(row));
    }

    static String readFrom(Path path, long from) throws IOException {
        long size = Files.size(path);
        if (from >= size) return "";
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            channel.position(from);
            ByteBuffer buffer = ByteBuffer.allocate((int) Math.min(size - from, Integer.MAX_VALUE));
            while (buffer.hasRemaining() && channel.read(buffer) > 0) { /* fill */ }
            byte[] bytes = new byte[buffer.position()];
            buffer.flip();
            buffer.get(bytes);
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private static Map<String, Long> segmentSizes(Path dir) {
        Path segments = dir.resolve(HomeCorpus.SEGMENTS);
        Map<String, Long> sizes = new LinkedHashMap<>();
        if (!Files.isDirectory(segments)) return sizes;
        try (var files = Files.list(segments)) {
            for (Path segment : files.filter(path -> path.getFileName().toString().endsWith(".jsonl")).toList()) {
                sizes.put(segment.getFileName().toString(), Files.size(segment));
            }
        } catch (IOException unreadable) {
            LOG.debug("Unable to stat corpus segments under " + segments, unreadable);
            return null;
        }
        return sizes;
    }

    private static boolean shrank(Map<String, Long> before, Map<String, Long> now) {
        for (Map.Entry<String, Long> entry : before.entrySet()) {
            Long current = now.get(entry.getKey());
            if (current == null || current < entry.getValue()) return true;
        }
        return false;
    }

    private static Map<String, String> rebuild(Path home) throws IOException {
        Map<String, String> index = readIndexFile(home);
        readIndexLog(HomeCorpus.directory(home).resolve(HomeCorpus.INDEX_LOG), 0L, index);
        Path segments = HomeCorpus.directory(home).resolve(HomeCorpus.SEGMENTS);
        if (Files.isDirectory(segments)) {
            try (var files = Files.list(segments)) {
                for (Path segment : files.filter(path -> path.getFileName().toString().endsWith(".jsonl")).toList()) {
                    readSegmentTail(home, segment, 0L, index);
                }
            }
        }
        return index;
    }

    private static void readSegmentTail(Path home, Path segment, long from, Map<String, String> index)
            throws IOException {
        for (Map<String, Object> row : HomeCorpus.readJsonl(segment, from)) {
            String eventId = text(row.get("event_id"));
            if (eventId == null) continue;
            String hash = text(row.get("content_hash"));
            if (hash == null) hash = ProjectIdentity.sha256(Json.write(withoutWriter(row)));
            String existing = index.get(eventId);
            if (existing == null) index.put(eventId, hash);
            else if (!existing.equals(hash)) {
                writeConflict(home, eventId, existing, hash, withoutWriter(row));
            }
        }
    }

    private static Map<String, Object> withoutWriter(Map<String, Object> row) {
        Map<String, Object> copy = new LinkedHashMap<>(row);
        copy.remove("writer_id");
        copy.remove("content_hash");
        return copy;
    }

    private static void readIndexLog(Path log, long from, Map<String, String> into) throws IOException {
        if (!Files.isRegularFile(log)) return;
        String text = readFrom(log, from);
        if (text.isEmpty()) return;
        for (String line : text.split("\\R")) {
            if (line.isBlank()) continue;
            try {
                Map<String, Object> row = Json.parseObject(line);
                String eventId = text(row.get("event_id"));
                String hash = text(row.get("content_hash"));
                if (eventId != null && hash != null) into.put(eventId, hash);
            } catch (Json.JsonException tornTail) {
                LOG.debug("Ignoring torn index log line in " + log, tornTail);
            }
        }
    }

    private static void appendEntry(Path home, String eventId, String contentHash) throws IOException {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("event_id", eventId);
        row.put("content_hash", contentHash);
        HomeCorpus.appendLine(HomeCorpus.directory(home).resolve(HomeCorpus.INDEX_LOG), Json.write(row));
    }

    private static void compactIfNeeded(Path home, Map<String, String> index) throws IOException {
        Path dir = HomeCorpus.directory(home);
        Path log = dir.resolve(HomeCorpus.INDEX_LOG);
        long logSize = Files.isRegularFile(log) ? Files.size(log) : 0L;
        boolean missingSnapshot = !Files.isRegularFile(dir.resolve(HomeCorpus.INDEX));
        if (!missingSnapshot && logSize <= COMPACT_ABOVE_BYTES) return;
        persist(home, index);
        if (logSize > COMPACT_ABOVE_BYTES) Files.deleteIfExists(log);
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
