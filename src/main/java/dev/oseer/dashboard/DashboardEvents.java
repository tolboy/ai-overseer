package dev.oseer.dashboard;

import com.sun.net.httpserver.HttpExchange;
import dev.oseer.core.OseerLog;
import dev.oseer.json.Json;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * GET /api/events: one server-sent event stream per open page, replacing its poll timers.
 *
 * Every {@link #TICK} the stream compares the watcher version and the cheap in-memory launch
 * job list with what it last sent, and writes only what moved:
 * {@code state} (the overview snapshot, from the shared cache), {@code jobs} (launch jobs) and
 * {@code changed} (a version number; detail views fetch on it). {@code elapsed_ms} is sent but
 * not compared, so a ticking clock is not a change. The first tick does not emit
 * {@code changed}. State is re-read at least every {@link #STATE_RECHECK} even when the
 * watcher version is stuck, because the watcher may not be live. A comment every
 * {@link #KEEPALIVE} keeps proxies and the browser from timing out. Streams end after
 * {@link #MAX_LIFE} and the browser reconnects, so a lost client never holds a thread for
 * long. At most {@link #MAX_STREAMS} at once; beyond that the page keeps polling.
 */
final class DashboardEvents {
    private static final OseerLog LOG = OseerLog.of(DashboardEvents.class);
    static final Duration TICK = Duration.ofSeconds(1);
    static final Duration KEEPALIVE = Duration.ofSeconds(15);
    static final Duration MAX_LIFE = Duration.ofMinutes(10);
    /** Re-read state even when the watcher version did not move. The watcher may not be live. */
    static final Duration STATE_RECHECK = Duration.ofSeconds(5);
    static final int MAX_STREAMS = 12;

    private final Semaphore streams = new Semaphore(MAX_STREAMS);
    private final Supplier<String> state;
    private final Supplier<String> jobs;
    private final LongSupplier version;
    private final BooleanSupplier open;

    DashboardEvents(Supplier<String> state, Supplier<String> jobs, LongSupplier version, BooleanSupplier open) {
        this.state = state;
        this.jobs = jobs;
        this.version = version;
        this.open = open;
    }

    int openStreams() { return MAX_STREAMS - streams.availablePermits(); }

    /** Returns false (nothing written) when the stream limit is reached. */
    boolean serve(HttpExchange exchange) throws IOException {
        if (!streams.tryAcquire()) return false;
        try {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream output = exchange.getResponseBody()) {
                stream(output);
            } catch (IOException gone) {
                LOG.debug("Dashboard event stream closed", gone);
            }
            return true;
        } finally {
            streams.release();
        }
    }

    void stream(OutputStream output) throws IOException {
        long started = System.nanoTime();
        long lastWrite = started;
        long lastStateCheck = 0L;
        long sentVersion = Long.MIN_VALUE;
        String sentState = null;
        String sentJobs = null;
        boolean announced = false;
        write(output, "retry: 3000\n\n");
        while (open.getAsBoolean() && System.nanoTime() - started < MAX_LIFE.toNanos()) {
            long current = version.getAsLong();
            long now = System.nanoTime();
            StringBuilder batch = new StringBuilder();
            String nextJobs = jobs.get();
            String comparable = stableJobs(nextJobs);
            boolean jobsMoved = comparable != null && !comparable.equals(sentJobs);
            boolean versionMoved = sentVersion != Long.MIN_VALUE && current != sentVersion;
            boolean due = sentState == null || now - lastStateCheck >= STATE_RECHECK.toNanos();
            if (versionMoved || jobsMoved || due) {
                String nextState = state.get();
                lastStateCheck = now;
                if (nextState != null && !nextState.equals(sentState)) {
                    batch.append(event("state", nextState));
                    sentState = nextState;
                }
            }
            if (jobsMoved) {
                batch.append(event("jobs", nextJobs));
                sentJobs = comparable;
            }
            // The first tick establishes the snapshot. It is not a change.
            if (announced && (current != sentVersion || jobsMoved)) {
                batch.append(event("changed", "{\"version\":" + current + "}"));
            }
            sentVersion = current;
            announced = true;
            if (batch.isEmpty() && now - lastWrite >= KEEPALIVE.toNanos()) batch.append(": keepalive\n\n");
            if (!batch.isEmpty()) {
                write(output, batch.toString());
                lastWrite = System.nanoTime();
            }
            try {
                Thread.sleep(TICK);
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * Job JSON with {@code elapsed_ms} removed, so two lists that differ only by the clock
     * compare equal. The original JSON is what gets sent. Unparseable text is compared raw.
     */
    static String stableJobs(String json) {
        if (json == null) return null;
        try {
            Object parsed = Json.parse(json);
            if (!(parsed instanceof Map<?, ?> map)) return json;
            Object jobs = map.get("jobs");
            if (!(jobs instanceof List<?> list)) return json;
            List<Object> stable = new ArrayList<>();
            for (Object job : list) {
                if (job instanceof Map<?, ?> row) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    for (Map.Entry<?, ?> entry : row.entrySet()) {
                        if (!"elapsed_ms".equals(String.valueOf(entry.getKey()))) {
                            copy.put(String.valueOf(entry.getKey()), entry.getValue());
                        }
                    }
                    stable.add(copy);
                } else {
                    stable.add(job);
                }
            }
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                out.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            out.put("jobs", stable);
            return Json.write(out);
        } catch (RuntimeException unreadable) {
            return json;
        }
    }

    static String event(String name, String json) {
        // JSON from Json.write never holds a raw newline, but split defensively: SSE ends a field at one.
        StringBuilder text = new StringBuilder("event: ").append(name).append('\n');
        for (String line : json.split("\n", -1)) text.append("data: ").append(line).append('\n');
        return text.append('\n').toString();
    }

    private static void write(OutputStream output, String text) throws IOException {
        output.write(text.getBytes(StandardCharsets.UTF_8));
        output.flush();
    }
}
