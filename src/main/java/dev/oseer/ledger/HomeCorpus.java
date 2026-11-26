package dev.oseer.ledger;

import dev.oseer.core.Maps;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The durable home measurement corpus under {@code <UserConfig.home>/ledger/}.
 *
 * <p>Delegates event-id index caching, compaction, reconciliation, and conflict logging
 * to {@link CorpusIndex}.
 */
public final class HomeCorpus {

    private static final OseerLog LOG = OseerLog.of(HomeCorpus.class);

    public static final String DIRECTORY = "ledger";
    public static final String SEGMENTS = "segments";
    public static final String OUTBOX = "outbox.jsonl";
    public static final String DELIVERED = "outbox-delivered.json";
    public static final String PROVENANCE = "provenance.jsonl";
    public static final String STATUS = "corpus_status.json";
    public static final String CONFLICTS = "conflicts.jsonl";
    public static final String INDEX = "index.json";
    public static final String INDEX_LOG = "index.jsonl";
    public static final String RUN_LOCK = "evidence.lock";
    public static final long SCHEMA_VERSION = 1L;

    public enum Delivery {
        DELIVERED, DUPLICATE, CONFLICT, FAILED
    }

    @SuppressWarnings("serial")
    public static final class UnavailableException extends RuntimeException {
        private final String code;

        public UnavailableException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() { return code; }
    }

    public record Result(Delivery delivery, String reason) {
        public boolean confirmed() {
            return delivery == Delivery.DELIVERED || delivery == Delivery.DUPLICATE
                    || delivery == Delivery.CONFLICT;
        }
    }

    private HomeCorpus() {}

    public static Path directory(Path home) {
        return home.resolve(DIRECTORY);
    }

    public static void requireDispatch(Path home, Path projectRoot) {
        if (home == null) return;
        recoverProject(home, projectRoot);
        probeDeliverable(home);
        int pending = undeliveredCount(projectRoot);
        if (pending > 0) {
            throw new UnavailableException("ledger_unavailable",
                    "ledger_unavailable: home corpus has " + pending
                            + " undelivered measurement(s); the project tree is not safe to delete "
                            + "and no new paid dispatch will start until delivery is replayed");
        }
    }

    public static Result deliver(Path home, String eventId, String contentHash,
                                 Map<String, Object> projected) {
        if (home == null) return new Result(Delivery.FAILED, "no home");
        try {
            probeWritable(home);
            WriterIdentity writer = WriterIdentity.current();
            Path dir = directory(home);
            Files.createDirectories(dir.resolve(SEGMENTS));
            Path index = dir.resolve(INDEX);
            return JsonFile.underExclusiveLock(index, "index.lock", () ->
                    deliverLocked(home, writer, eventId, contentHash, projected));
        } catch (UnavailableException unavailable) {
            return new Result(Delivery.FAILED, unavailable.getMessage());
        } catch (Exception failure) {
            LOG.debug("Home corpus delivery failed for event " + eventId, failure);
            return new Result(Delivery.FAILED, String.valueOf(failure.getMessage()));
        }
    }

    public static void recoverProject(Path home, Path projectRoot) {
        if (home == null || projectRoot == null) return;
        Path runs = projectRoot.resolve(".oseer").resolve("runs");
        if (!Files.isDirectory(runs)) return;
        try (var directories = Files.list(runs)) {
            for (Path run : directories.filter(Files::isDirectory).toList()) {
                recoverRun(home, run);
            }
        } catch (IOException unreadable) {
            LOG.debug("Unable to list run directories for corpus recovery under " + runs, unreadable);
        }
    }

    public static void recoverRun(Path home, Path runDirectory) {
        if (home == null || runDirectory == null) return;
        checkpoint("recover_start");
        try {
            underRunLock(runDirectory, () -> {
                recoverRunLocked(home, runDirectory);
                return null;
            });
        } catch (Exception failure) {
            LOG.debug("Corpus recovery failed for run directory " + runDirectory, failure);
            try {
                refreshStatus(runDirectory, "error", "recovery failed");
            } catch (IOException statusFailure) {
                LOG.debug("Unable to write error corpus status for " + runDirectory, statusFailure);
            }
        }
    }

    public static <T> T underRunLock(Path runDirectory, JsonFile.IoOperation<T> operation) throws IOException {
        return JsonFile.underExclusiveLock(runDirectory.resolve("evidence.jsonl"), RUN_LOCK, operation);
    }

    public static List<Map<String, Object>> records(Path home) throws IOException {
        List<Map<String, Object>> events = new ArrayList<>();
        if (home == null) return events;
        Path segments = directory(home).resolve(SEGMENTS);
        if (!Files.isDirectory(segments)) return events;
        try (var files = Files.list(segments)) {
            List<Path> ordered = files.filter(path -> path.getFileName().toString().endsWith(".jsonl"))
                    .sorted().toList();
            for (Path file : ordered) events.addAll(readJsonl(file));
        }
        return events;
    }

    public static List<Map<String, Object>> exportPortable(Path home) throws IOException {
        List<Map<String, Object>> exported = new ArrayList<>();
        for (Map<String, Object> record : records(home)) {
            exported.add(MeasurementProjector.stripPortable(record));
        }
        return exported;
    }

    public static List<Map<String, Object>> conflicts(Path home) throws IOException {
        if (home == null) return List.of();
        return readJsonl(directory(home).resolve(CONFLICTS));
    }

    public static Map<String, Object> status(Path runDirectory) {
        Path file = runDirectory.resolve(STATUS);
        if (!Files.isRegularFile(file)) {
            int pending = undeliveredIn(runDirectory);
            if (pending == 0) return Map.of("state", "ok");
            Map<String, Object> derived = new LinkedHashMap<>();
            derived.put("state", "pending");
            derived.put("undelivered", (long) pending);
            derived.put("reason", "no status file; the journal still holds undelivered rows");
            return derived;
        }
        try {
            return Json.parseObject(Files.readString(file, StandardCharsets.UTF_8));
        } catch (Exception unreadable) {
            LOG.debug("Unreadable corpus status file " + file, unreadable);
            return Map.of("state", "error", "reason", "status_unreadable");
        }
    }

    public static void writeJournal(Path runDirectory, String eventId, String contentHash,
                                    Map<String, Object> projected) throws IOException {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("event_id", eventId);
        row.put("content_hash", contentHash);
        row.put("at", Instant.now().toString());
        row.put("body", projected);
        appendLine(runDirectory.resolve(OUTBOX), Json.write(row));
    }

    public static void writeProvenance(Path runDirectory, Map<String, Object> provenance) throws IOException {
        if (provenance == null || provenance.isEmpty()) return;
        appendLine(runDirectory.resolve(PROVENANCE), Json.write(provenance));
    }

    public static void markDelivered(Path runDirectory, String eventId) throws IOException {
        Set<String> ids = readDelivered(runDirectory);
        ids.add(eventId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("schema_version", SCHEMA_VERSION);
        body.put("event_ids", List.copyOf(ids));
        JsonFile.writeAtomically(runDirectory.resolve(DELIVERED), body);
    }

    public static void refreshStatus(Path runDirectory, String state, String reason) throws IOException {
        refreshStatus(runDirectory, state, reason, undeliveredIn(runDirectory));
    }

    public static void refreshStatusFromJournal(Path runDirectory, String reason) throws IOException {
        int pending = undeliveredIn(runDirectory);
        refreshStatus(runDirectory, pending == 0 ? "ok" : "pending", reason, pending);
    }

    public static int undeliveredCount(Path projectRoot) {
        Path runs = projectRoot.resolve(".oseer").resolve("runs");
        if (!Files.isDirectory(runs)) return 0;
        int total = 0;
        try (var directories = Files.list(runs)) {
            for (Path run : directories.filter(Files::isDirectory).toList()) {
                total += undeliveredIn(run) + unjournaledIn(run);
            }
        } catch (IOException unreadable) {
            LOG.debug("Unable to count undelivered runs under " + runs, unreadable);
            return total;
        }
        return total;
    }

    static void checkpoint(String name) {
        String trace = System.getProperty("oseer.ledger.trace");
        if (trace != null && !trace.isBlank()) {
            try {
                Files.writeString(Path.of(trace), name, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                long wait = Long.parseLong(System.getProperty("oseer.ledger.trace.wait_ms", "50"));
                if (wait > 0) Thread.sleep(wait);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Exception ignored) {
                LOG.debug("Ignoring ledger trace hook failure for checkpoint " + name, ignored);
            }
        }
        String crash = System.getProperty("oseer.ledger.crash");
        if (name.equals(crash)) Runtime.getRuntime().halt(64);
    }

    static void appendLine(Path file, String line) throws IOException {
        Files.createDirectories(file.getParent());
        isolateIncompleteTail(file);
        Files.writeString(file, line + System.lineSeparator(), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
    }

    static List<Map<String, Object>> readJsonl(Path path) throws IOException {
        return readJsonl(path, 0L);
    }

    static List<Map<String, Object>> readJsonl(Path path, long from) throws IOException {
        List<Map<String, Object>> rows = new ArrayList<>();
        if (!Files.isRegularFile(path)) return rows;
        List<String> lines = from <= 0 ? Files.readAllLines(path, StandardCharsets.UTF_8)
                : List.of(CorpusIndex.readFrom(path, from).split("\\R"));
        for (int index = 0; index < lines.size(); index++) {
            String line = lines.get(index);
            if (line.isBlank()) continue;
            try {
                rows.add(Json.parseObject(line));
            } catch (Json.JsonException malformed) {
                LOG.debug("Skipping malformed JSONL line " + index + " in " + path, malformed);
                if (index == lines.size() - 1) break;
            }
        }
        return rows;
    }

    private static void refreshStatus(Path runDirectory, String state, String reason, int undelivered)
            throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("schema_version", SCHEMA_VERSION);
        body.put("state", state);
        body.put("undelivered", (long) undelivered);
        if (reason != null) body.put("reason", reason);
        body.put("updated_at", Instant.now().toString());
        Files.writeString(runDirectory.resolve(STATUS),
                Json.writePretty(body) + System.lineSeparator(), StandardCharsets.UTF_8);
    }

    private static Result deliverLocked(Path home, WriterIdentity writer, String eventId,
                                        String contentHash, Map<String, Object> projected) throws IOException {
        Map<String, String> index = CorpusIndex.load(home);
        String existing = index.get(eventId);
        if (existing != null) {
            if (existing.equals(contentHash)) {
                return new Result(Delivery.DUPLICATE, "same event_id and content hash");
            }
            CorpusIndex.writeConflict(home, eventId, existing, contentHash, projected);
            return new Result(Delivery.CONFLICT, "same event_id with different content");
        }
        Path dir = directory(home);
        Path segment = dir.resolve(SEGMENTS).resolve(writer.id() + ".jsonl");
        Map<String, Object> line = new LinkedHashMap<>(projected);
        line.put("content_hash", contentHash);
        line.put("writer_id", writer.id());
        long before = Files.isRegularFile(segment) ? Files.size(segment) : 0L;
        boolean completed = false;
        try {
            appendLine(segment, Json.write(line));
            if (!containsReadableEvent(segment, before, eventId)) {
                return new Result(Delivery.FAILED, "appended measurement is not independently readable");
            }
            CorpusIndex.recordDelivery(home, index, eventId, contentHash);
            completed = true;
        } finally {
            if (!completed) CorpusIndex.invalidate(home);
        }
        Path writerFile = dir.resolve("writers").resolve(writer.id() + ".json");
        if (!Files.isRegularFile(writerFile)) {
            Files.createDirectories(writerFile.getParent());
            JsonFile.writeAtomically(writerFile, writer.toMap());
        }
        return new Result(Delivery.DELIVERED, null);
    }

    private static void probeWritable(Path home) {
        try {
            Path dir = directory(home);
            Files.createDirectories(dir.resolve(SEGMENTS));
            Path probe = dir.resolve(".writable");
            Files.writeString(probe, Instant.now().toString(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            try (FileChannel channel = FileChannel.open(probe, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
        } catch (Exception failure) {
            throw new UnavailableException("ledger_unavailable",
                    "ledger_unavailable: home corpus cannot be written at " + directory(home)
                            + ": " + failure.getMessage());
        }
    }

    private static void probeDeliverable(Path home) {
        probeWritable(home);
        try {
            WriterIdentity writer = WriterIdentity.current();
            Path dir = directory(home);
            Path index = dir.resolve(INDEX);
            JsonFile.underExclusiveLock(index, "index.lock", () -> {
                Path segment = dir.resolve(SEGMENTS).resolve(writer.id() + ".jsonl");
                Files.createDirectories(segment.getParent());
                try (FileChannel channel = FileChannel.open(segment,
                        StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
                    channel.force(true);
                }
                try (FileChannel channel = FileChannel.open(dir.resolve(INDEX_LOG),
                        StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
                    channel.force(true);
                }
                CorpusIndex.persist(home, CorpusIndex.readIndexFile(home));
                return null;
            });
        } catch (UnavailableException unavailable) {
            throw unavailable;
        } catch (Exception failure) {
            throw new UnavailableException("ledger_unavailable",
                    "ledger_unavailable: home corpus cannot accept a measurement at "
                            + directory(home) + ": " + failure.getMessage());
        }
    }

    private static void recoverRunLocked(Path home, Path runDirectory) throws IOException {
        journalMissingLocalEvents(runDirectory);
        Set<String> delivered = readDelivered(runDirectory);
        for (Map<String, Object> row : readJsonl(runDirectory.resolve(OUTBOX))) {
            String eventId = text(row.get("event_id"));
            String hash = text(row.get("content_hash"));
            if (eventId == null || delivered.contains(eventId)) continue;
            Map<String, Object> body = Maps.copyMap(row.get("body"));
            Result result = deliver(home, eventId, hash, body);
            checkpoint("recover_after_shared");
            if (result.confirmed()) markDelivered(runDirectory, eventId);
        }
        refreshStatusFromJournal(runDirectory, null);
    }

    private static void isolateIncompleteTail(Path file) throws IOException {
        if (!Files.isRegularFile(file)) return;
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            long size = channel.size();
            if (size == 0) return;
            ByteBuffer buf = ByteBuffer.allocate(1);
            int read = channel.read(buf, size - 1);
            if (read == 1 && buf.get(0) != (byte) '\n') {
                channel.position(size);
                channel.write(ByteBuffer.wrap(new byte[] {'\n'}));
                channel.force(true);
            }
        }
    }

    private static boolean containsReadableEvent(Path segment, long from, String eventId) throws IOException {
        for (Map<String, Object> row : readJsonl(segment, from)) {
            if (eventId.equals(text(row.get("event_id")))) return true;
        }
        return false;
    }

    private static void journalMissingLocalEvents(Path runDirectory) throws IOException {
        Set<String> journaled = new LinkedHashSet<>();
        for (Map<String, Object> row : readJsonl(runDirectory.resolve(OUTBOX))) {
            String eventId = text(row.get("event_id"));
            if (eventId != null) journaled.add(eventId);
        }
        for (Map<String, Object> event : readJsonl(runDirectory.resolve("evidence.jsonl"))) {
            String eventId = text(event.get("event_id"));
            if (eventId == null || journaled.contains(eventId)) continue;
            MeasurementProjector.Projection projection = MeasurementProjector.project(event);
            writeJournal(runDirectory, eventId, projection.contentHash(), projection.body());
            writeProvenance(runDirectory, projection.provenance());
            journaled.add(eventId);
        }
    }

    private static int unjournaledIn(Path runDirectory) {
        try {
            Set<String> journaled = new LinkedHashSet<>();
            for (Map<String, Object> row : readJsonl(runDirectory.resolve(OUTBOX))) {
                String eventId = text(row.get("event_id"));
                if (eventId != null) journaled.add(eventId);
            }
            int count = 0;
            for (Map<String, Object> event : readJsonl(runDirectory.resolve("evidence.jsonl"))) {
                String eventId = text(event.get("event_id"));
                if (eventId != null && !journaled.contains(eventId)) count++;
            }
            return count;
        } catch (IOException unreadable) {
            LOG.debug("Unable to read run directory for unjournaled event check " + runDirectory, unreadable);
            return 1;
        }
    }

    private static int undeliveredIn(Path runDirectory) {
        try {
            Set<String> delivered = readDelivered(runDirectory);
            int count = 0;
            for (Map<String, Object> row : readJsonl(runDirectory.resolve(OUTBOX))) {
                String eventId = text(row.get("event_id"));
                if (eventId != null && !delivered.contains(eventId)) count++;
            }
            return count;
        } catch (IOException unreadable) {
            LOG.debug("Unable to count undelivered outbox rows in " + runDirectory, unreadable);
            return 0;
        }
    }

    private static Set<String> readDelivered(Path runDirectory) {
        Set<String> ids = new LinkedHashSet<>();
        Path file = runDirectory.resolve(DELIVERED);
        if (!Files.isRegularFile(file)) return ids;
        try {
            Map<String, Object> body = Json.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            ids.addAll(Maps.stringListOf(body.get("event_ids")));
        } catch (Exception unreadable) {
            LOG.debug("Unable to read delivered event ids from " + file, unreadable);
        }
        return ids;
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
