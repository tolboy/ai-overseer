package dev.oseer.dashboard;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.oseer.config.PreviewServer;
import dev.oseer.config.RepoPath;
import dev.oseer.config.TaskSpec;
import dev.oseer.core.OseerLog;
import dev.oseer.core.Preconditions;
import dev.oseer.io.SidecarLock;
import dev.oseer.json.Json;
import dev.oseer.json.JsonFile;
import dev.oseer.ledger.Findings;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One pending human decision as a local page with a button per option.
 *
 * <p>Manages the local loopback HTTP server, process-scoped OS lock ({@link Supervision}),
 * and lease file ({@link Lease}), while delegating HTML rendering to
 * {@link DecisionPageRenderer} and HTTP response framing to {@link HttpResponses}.
 */
public final class DecisionPage implements AutoCloseable {

    private static final OseerLog LOG = OseerLog.of(DecisionPage.class);

    /** Records one choice the way {@code oseer approve} does, and reports what happened. */
    @FunctionalInterface
    public interface Decider {
        Map<String, Object> decide(String choice, String note, String expectedUpdatedAt, String finding)
                throws Exception;
    }

    /** Starts the candidate where the operator can use it, and says what happened. */
    @FunctionalInterface
    public interface Previewer {
        String open() throws Exception;
    }

    /** One picture and what it shows, in the order the harness took it. */
    public record Shot(Path file, String caption, String checked) {}

    /** Beside the run's evidence: which process serves the page for this run, and where. */
    public static final String LEASE_FILE = "decision-page.json";

    /** Beside the lease: locked by the one process that supervises the run's decision. */
    public static final String SUPERVISOR_LOCK = "supervisor.lock";

    /** A page some process is keeping up for one run. */
    public record Lease(String url, long pid, String processStartedAt) {}

    /** One process's OS-locked ownership of a run's decision. */
    public static final class Supervision implements AutoCloseable {
        private final SidecarLock lock;

        private Supervision(SidecarLock lock) {
            this.lock = lock;
        }

        @Override
        public void close() {
            try {
                lock.close();
            } catch (IOException alreadyClosed) {
                LOG.debug("Supervisor lock close returned IOException", alreadyClosed);
            }
        }
    }

    private final HttpServer server;
    private final String token;
    private final Path root;
    private final String runId;
    private final Decider decider;
    private final Previewer previewer;
    private final BrowserEvidence browserEvidence;

    public DecisionPage(Path root, String runId, Decider decider) throws IOException {
        this(root, runId, decider, null);
    }

    public DecisionPage(Path root, String runId, Decider decider, Previewer previewer) throws IOException {
        this.root = Preconditions.requireNonNull(root, "root").toAbsolutePath().normalize();
        this.runId = Preconditions.requireNonBlank(runId, "runId");
        this.decider = Preconditions.requireNonNull(decider, "decider");
        this.previewer = previewer;
        this.browserEvidence = new BrowserEvidence(this.root, runId);
        byte[] secret = new byte[24];
        new SecureRandom().nextBytes(secret);
        this.token = Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.server.createContext("/", exchange -> {
            try {
                handle(exchange);
            } catch (Exception failed) {
                LOG.debug("DecisionPage request failed for run " + runId, failed);
                HttpResponses.sendDecisionText(exchange, 500, HttpResponses.HTML_TYPE,
                        DecisionPageRenderer.page("{{t:decision.overseer_decision_page_error}}",
                                "<p class=bad>" + escape(String.valueOf(failed.getMessage())) + "</p>"));
            }
        });
    }

    public void start() { server.start(); }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/" + token + "/";
    }

    @Override
    public void close() { server.stop(2); }

    // ------------------------------------------------------------------ lease & supervision

    public static Supervision supervise(Path root, String runId) throws IOException {
        Path file = runFile(root, runId, SUPERVISOR_LOCK);
        Files.createDirectories(file.getParent());
        SidecarLock lock = SidecarLock.tryAcquire(file);
        return lock == null ? null : new Supervision(lock);
    }

    public static void lease(Path root, String runId, String url) throws IOException {
        Path file = leaseFile(root, runId);
        Map<String, Object> lease = new LinkedHashMap<>();
        lease.put("run_id", runId);
        lease.put("url", url);
        lease.put("pid", ProcessHandle.current().pid());
        lease.put("process_started_at", startOf(ProcessHandle.current()));
        JsonFile.writeAtomically(file, lease);
    }

    public static Lease liveLease(Path root, String runId) {
        try {
            Path file = leaseFile(root, runId);
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return null;
            Map<String, Object> lease = Json.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            if (!(lease.get("url") instanceof String url) || !(lease.get("pid") instanceof Number pid)) {
                return null;
            }
            Object started = lease.get("process_started_at");
            boolean alive = ProcessHandle.of(pid.longValue())
                    .filter(ProcessHandle::isAlive)
                    .filter(process -> started == null || String.valueOf(started).equals(startOf(process)))
                    .isPresent();
            return alive ? new Lease(url, pid.longValue(), started == null ? null : String.valueOf(started))
                    : null;
        } catch (Exception unreadable) {
            LOG.debug("Ignoring unreadable decision-page lease for " + runId, unreadable);
            return null;
        }
    }

    public static void release(Path root, String runId, String url) {
        try {
            Path file = leaseFile(root, runId);
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return;
            Map<String, Object> lease = Json.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            if (url.equals(lease.get("url"))) Files.deleteIfExists(file);
        } catch (Exception notOurs) {
            LOG.debug("Skipping lease release for " + runId, notOurs);
        }
    }

    static Path runFile(Path root, String runId, String name) {
        if (runId == null || !runId.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,79}")) {
            throw new IllegalArgumentException("unsafe run id: " + runId);
        }
        return root.toAbsolutePath().normalize().resolve(".oseer/runs").resolve(runId).resolve(name);
    }

    private static Path leaseFile(Path root, String runId) {
        return runFile(root, runId, LEASE_FILE);
    }

    private static String startOf(ProcessHandle process) {
        return process.info().startInstant().map(Object::toString).orElse(null);
    }

    // ------------------------------------------------------------------ HTTP handling

    private void handle(HttpExchange exchange) throws Exception {
        String authority = "127.0.0.1:" + server.getAddress().getPort();
        String prefix = "/" + token + "/";
        String path = exchange.getRequestURI().getPath();
        if (!authority.equals(exchange.getRequestHeaders().getFirst("Host")) || !path.startsWith(prefix)) {
            HttpResponses.sendDecisionText(exchange, 404, HttpResponses.PLAIN_TYPE, "not found");
            return;
        }
        String rest = path.substring(prefix.length());
        String method = exchange.getRequestMethod();
        if (rest.isEmpty() && "GET".equals(method)) {
            HttpResponses.sendDecisionText(exchange, 200, HttpResponses.HTML_TYPE, render(null, null));
        } else if (rest.startsWith("shot/") && "GET".equals(method)) {
            serveShot(exchange, rest.substring("shot/".length()));
        } else if ("try".equals(rest) && "POST".equals(method) && previewer != null) {
            handleTryPost(exchange, authority);
        } else if ("decide".equals(rest) && "POST".equals(method)) {
            handleDecidePost(exchange, authority);
        } else {
            HttpResponses.sendDecisionText(exchange, 404, HttpResponses.PLAIN_TYPE, "not found");
        }
    }

    private void serveShot(HttpExchange exchange, String indexText) throws IOException {
        List<Shot> shots = browserEvidence.shots();
        int index;
        try {
            index = Integer.parseInt(indexText);
        } catch (NumberFormatException notANumber) {
            index = -1;
        }
        if (index < 0 || index >= shots.size()) {
            HttpResponses.sendDecisionText(exchange, 404, HttpResponses.PLAIN_TYPE, "not found");
            return;
        }
        HttpResponses.sendDecisionBytes(exchange, 200, "image/png", Files.readAllBytes(shots.get(index).file()));
    }

    private void handleTryPost(HttpExchange exchange, String authority) throws IOException {
        if (!HttpResponses.sameOrigin(exchange, authority)) {
            HttpResponses.sendDecisionText(exchange, 403, HttpResponses.PLAIN_TYPE, "forbidden");
            return;
        }
        String notice;
        try {
            notice = previewer.open();
        } catch (Exception failed) {
            LOG.debug("Previewer failed for run " + runId, failed);
            notice = "{{t:decision.could_not_start_candidate}} " + failed.getMessage();
        }
        HttpResponses.sendDecisionText(exchange, 200, HttpResponses.HTML_TYPE, render(null, notice));
    }

    private void handleDecidePost(HttpExchange exchange, String authority) throws Exception {
        if (!HttpResponses.sameOrigin(exchange, authority)) {
            HttpResponses.sendDecisionText(exchange, 403, HttpResponses.PLAIN_TYPE, "forbidden");
            return;
        }
        byte[] body = exchange.getRequestBody().readNBytes(64 * 1024);
        Map<String, String> form = HttpResponses.parseForm(new String(body, StandardCharsets.UTF_8));
        Map<String, Object> result = decider.decide(
                form.getOrDefault("choice", ""),
                form.getOrDefault("note", ""),
                form.getOrDefault("expected", ""),
                form.getOrDefault("finding", ""));
        HttpResponses.sendDecisionText(exchange, 200, HttpResponses.HTML_TYPE, render(result, null));
    }

    String render(Map<String, Object> result, String notice) {
        return DecisionPageRenderer.render(root, runId, browserEvidence, previewer != null, result, notice);
    }

    // ------------------------------------------------------------------ public & package-private facades

    public static List<Map<String, Object>> openFindings(Map<String, Object> summary) {
        return Findings.openByStage(summary);
    }

    public static boolean offersPreview(Path root, Object taskId) {
        if (!(taskId instanceof String id) || !RepoPath.isSlug(id)) return false;
        Path file = root.resolve(".oseer/tasks").resolve(id + ".yaml");
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return false;
            TaskSpec.VisualQa visual = TaskSpec.parse(Files.readString(file), file.toString()).visualQa();
            if (visual == null) return false;
            if (visual.start() != null && !visual.start().isBlank()) return true;
            if (visual.url() != null && !visual.url().isBlank()) return true;
            return PreviewServer.detect(root) != null;
        } catch (Exception unreadable) {
            LOG.debug("Unable to inspect preview availability for task " + id, unreadable);
            return false;
        }
    }

    static String findings(Map<String, Object> summary) {
        return DecisionPageRenderer.findings(summary);
    }

    static String goalSection(String goal, String operatorGoal) {
        return DecisionPageRenderer.goalSection(goal, operatorGoal);
    }

    static String outcomeLine(String reason) {
        return DecisionPageRenderer.outcomeLine(reason);
    }

    static String label(String option) {
        return DecisionPageRenderer.label(option);
    }

    static String hint(String option) {
        return DecisionPageRenderer.hint(option);
    }

    static String escape(String text) {
        return DecisionPageRenderer.escape(text);
    }
}
