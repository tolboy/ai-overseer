package dev.oseer.gate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Bounded wait for a started dev server to answer, before the browser is pointed at it (#38).
 *
 * <p>A cold dev server is not ready the first time its port accepts a connection. Vite, for
 * one, answers the first request while it is still optimising dependencies, then restarts the
 * page; a harness that drove step 1 at that moment failed with {@code no element matched}
 * on the first scenario only, and the same step passed in every later scenario. Two things
 * close that window: this poll, which wants several answers in a row rather than one, and the
 * adapter's own settle before step 1 (load, network idle, the first matcher on screen).</p>
 *
 * <p>The poll is bounded and says how it ended: how long it waited, how many times it asked,
 * and what the last answer was ({@code connection refused}, {@code HTTP 503}), so a timeout
 * reads as "the server never came up" instead of as a failing assertion.</p>
 */
public final class ServerReadiness {
    /** How the wait ended. {@code lastAnswer} is what the final probe saw. */
    public record Result(boolean ready, long waitedMillis, int attempts, String lastAnswer, Duration limit) {
        public Map<String, Object> toMap() {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("ready", ready);
            row.put("waited_ms", waitedMillis);
            row.put("attempts", (long) attempts);
            row.put("last_answer", lastAnswer);
            row.put("timeout_seconds", limit.toSeconds());
            return row;
        }

        /** One sentence for a report, naming the URL, the bound and the last answer. */
        public String describe(String url) {
            if (ready) return url + " answered after " + waitedMillis + " ms (" + attempts + " probe(s))";
            return url + " did not answer within " + limit.toSeconds() + "s (" + attempts
                    + " probe(s); last answer: " + lastAnswer + ")";
        }
    }

    /** Consecutive good answers that count as ready: one can be a server mid-restart. */
    public static final int SETTLE_ANSWERS = 2;
    public static final Duration DEFAULT_INTERVAL = Duration.ofMillis(300);

    static final Duration PROBE_CONNECT_TIMEOUT = Duration.ofSeconds(2);
    static final Duration PROBE_READ_TIMEOUT = Duration.ofSeconds(5);

    private ServerReadiness() {}

    private static Duration clamp(Duration wanted, Duration left, Duration floor) {
        Duration bounded = wanted.compareTo(left) > 0 ? left : wanted;
        return bounded.compareTo(floor) < 0 ? floor : bounded;
    }

    public static Result await(String url, Duration limit) throws InterruptedException {
        return await(url, limit, DEFAULT_INTERVAL, SETTLE_ANSWERS);
    }

    public static Result await(String url, Duration limit, Duration interval, int settle)
            throws InterruptedException {
        long started = System.nanoTime();
        long deadline = started + limit.toNanos();
        int attempts = 0;
        int streak = 0;
        String last = "not probed";
        while (true) {
            attempts++;
            last = answer(url, Duration.ofNanos(Math.max(0, deadline - System.nanoTime())));
            streak = last.startsWith("HTTP ") && status(last) < 500 ? streak + 1 : 0;
            long now = System.nanoTime();
            long waited = Duration.ofNanos(now - started).toMillis();
            if (streak >= Math.max(1, settle)) return new Result(true, waited, attempts, last, limit);
            if (now >= deadline) return new Result(false, waited, attempts, last, limit);
            long left = Duration.ofNanos(deadline - now).toMillis();
            Thread.sleep(Math.max(1, Math.min(interval.toMillis(), left)));
        }
    }

    private static int status(String answer) {
        try {
            return Integer.parseInt(answer.substring("HTTP ".length()).trim());
        } catch (RuntimeException unreadable) {
            return 599;
        }
    }

    /**
     * One probe: {@code HTTP <status>} when the server answered, otherwise a short reason.
     * HTTP/1.1 for the reason {@link VisualQaRunner#httpOk} gives. The connect and read
     * timeouts are clamped to {@code left}, the time before the caller's deadline, so a
     * stalled server cannot carry the wait past its bound. An interrupt is a cancellation,
     * not an answer, so it propagates.
     */
    static String answer(String url, Duration left) throws InterruptedException {
        Duration floor = Duration.ofMillis(100);
        Duration read = clamp(PROBE_READ_TIMEOUT, left, floor);
        HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(clamp(PROBE_CONNECT_TIMEOUT, left, floor)).build();
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url)).GET()
                    .timeout(read).build();
            HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
            return "HTTP " + response.statusCode();
        } catch (InterruptedException cancelled) {
            throw cancelled;
        } catch (java.net.ConnectException refused) {
            return "connection refused";
        } catch (java.net.http.HttpTimeoutException slow) {
            return "no answer within " + read.toMillis() + " ms";
        } catch (Exception failed) {
            String message = failed.getMessage();
            return failed.getClass().getSimpleName() + (message == null || message.isBlank() ? "" : ": " + message);
        } finally {
            try {
                client.shutdownNow();
            } catch (Exception alreadyGone) {
                // see VisualQaRunner.httpOk
            }
        }
    }
}
