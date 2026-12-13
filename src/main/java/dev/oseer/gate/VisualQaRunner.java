package dev.oseer.gate;

import dev.oseer.config.ConfigLoader;
import dev.oseer.config.TaskSpec;
import dev.oseer.core.OseerLog;
import dev.oseer.core.Platform;
import dev.oseer.git.GitRepository;
import dev.oseer.json.Json;
import dev.oseer.ledger.EvidenceLedger;
import dev.oseer.process.ProcessRunner;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Machine visual QA: start the project's preview if needed, drive a real browser via CDP,
 * assert a control is visible at a viewport, keep the screenshot. A pass without a
 * screenshot is refused. This is not a model looking at a diff.
 */
public final class VisualQaRunner {
    private static final OseerLog LOG = OseerLog.of(VisualQaRunner.class);
    public record Outcome(boolean ok, String code, Path report, Map<String, Object> data) {}

    private final ProcessRunner processes;
    private final Path script;
    private Path home;
    private Duration readyTimeout = DEFAULT_READY_TIMEOUT;

    /** How long a started dev server gets to answer before the stage stops (#38). */
    public static final Duration DEFAULT_READY_TIMEOUT = Duration.ofSeconds(45);

    public VisualQaRunner(ProcessRunner processes) { this(processes, locateScript()); }

    public VisualQaRunner(ProcessRunner processes, Path script) {
        this.processes = processes;
        this.script = script;
    }

    /**
     * The operator home this harness writes measurements into. Must be passed by the caller;
     * this class never reads the environment.
     */
    public VisualQaRunner withHome(Path home) {
        this.home = home;
        return this;
    }

    /** Shorter bounds for tests; a run uses {@link #DEFAULT_READY_TIMEOUT}. */
    public VisualQaRunner withReadyTimeout(Duration limit) {
        if (limit == null || limit.isNegative() || limit.isZero()) {
            throw new IllegalArgumentException("ready timeout must be positive");
        }
        this.readyTimeout = limit;
        return this;
    }

    /**
     * Whether this task's browser scenarios can be run at all, asked before anything is paid.
     *
     * A contract that says nothing checkable used to be discovered by the browser stage, which
     * on the built-in chain is after an implementer and an independent reviewer have both been
     * billed. Run torch-1 lost exactly that to one malformed scenario, and was told
     * `visual_qa_unavailable` — a code that sends an operator to look at their browser.
     *
     * The grammar is not reimplemented here. The adapter is asked, with `--validate-only`, so
     * there is one definition of what a scenario is and no second copy to drift from it. That
     * costs a node start and no browser.
     *
     * A missing adapter or a node that will not start is deliberately *not* a failure here.
     * Those are the browser stage's business and it has its own codes for them; refusing a run
     * at preflight because node is slow to answer would trade one premature stop for another.
     *
     * A task that declared {@code evidence: agent} has no browser stage. Its scenarios are
     * instructions to the visual role (play this level, photograph that hop), not CDP
     * locators. Asking the adapter about them is how bakery-agy-1 stopped as
     * {@code visual_qa_contract_invalid} before any vendor ran: the adapter wanted
     * {@code testid=} on a sentence about a Unity net.
     *
     * @return the problem to stop on, or null when there is nothing to say
     */
    public String contractProblem(ConfigLoader.Loaded loaded) {
        TaskSpec.VisualQa visual = loaded.resolved().visualQa();
        if (!visual.required() || visual.agentEvidence()) return null;
        if (script == null || !Files.isRegularFile(script)) return null;
        if (visual.scenarios().isEmpty()) {
            return "visual_qa.required is true and the task declares no scenarios";
        }
        try {
            String node = nodeExecutable();
            List<String> command = new ArrayList<>(List.of(
                    node, script.toString(), "--validate-only"));
            for (String scenario : visual.scenarios()) {
                command.add("--scenario");
                command.add(ProcessRunner.argument(node, scenario));
            }
            ProcessRunner.Result result = processes.run(command, loaded.root(),
                    Duration.ofSeconds(30), 64 * 1024);
            if (result.ok()) return null;
            Map<String, Object> answer = dev.oseer.json.Json.findLastObject(result.stdout());
            if (answer == null || !(answer.get("message") instanceof String message)) {
                // The adapter could not be asked. Not a reason to stop: see above.
                return null;
            }
            return message;
        } catch (Exception adapterUnavailable) {
            return null;
        }
    }

    public Outcome run(ConfigLoader.Loaded loaded, String runId) throws IOException, InterruptedException {
        EvidenceLedger ledger = new EvidenceLedger(loaded.root(), runId, home);
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("schema_version", 1L);
        // When the harness began, so finish() can record how long it took: without it every run
        // with a browser stage showed its total time as "(incomplete)".
        report.put("started_nanos_internal", System.nanoTime());
        report.put("task_id", loaded.resolved().id());
        report.put("run_id", runId);
        TaskSpec.VisualQa visual = loaded.resolved().visualQa();
        report.put("scenarios", visual.scenarios());
        Path shots = ledger.runDirectory().resolve("screenshots");
        Files.createDirectories(shots);
        report.put("screenshots_dir", shots.toString());

        if (!visual.required()) {
            return finish(ledger, true, "skipped", report, "visual QA is not required for this task");
        }
        if (visual.scenarios().isEmpty()) {
            return finish(ledger, false, "visual_qa_unavailable", report, "visual_qa.required but no scenarios");
        }
        if (script == null || !Files.isRegularFile(script)) {
            return finish(ledger, false, "visual_qa_unavailable", report,
                    "browser visual-qa adapter not found (expected scripts/visual-qa.mjs next to Overseer)");
        }

        String url = visual.url() != null && !visual.url().isBlank()
                ? visual.url() : "http://127.0.0.1:4173/";
        boolean startDeclared = visual.start() != null && !visual.start().isBlank();
        String start = startDeclared ? visual.start() : defaultStart(loaded.root());
        report.put("url", url);
        report.put("start", start);
        report.put("start_declared_by_task", startDeclared);

        Process server = null;
        try {
            boolean alreadyAnswering = httpOk(url);
            report.put("already_answering", alreadyAnswering);
            if (alreadyAnswering && startDeclared) {
                // Measured, not imagined: a run of this fixture at 127.0.0.1:4173 was answered
                // by an unrelated SvelteKit app left running from another project, and the
                // harness screenshotted that instead. It failed, which was luck — it could as
                // easily have passed. A check that silently measures the wrong application is
                // worse than one that refuses.
                return finish(ledger, false, "visual_qa_port_occupied", report,
                        "something is already answering at " + url + ", and this task declares its own "
                                + "start command. Overseer will not guess whether that server is this "
                                + "project or a stale one from another: stop it, change visual_qa.url to "
                                + "a free port, or drop visual_qa.start to test what is already there.");
            }
            if (!alreadyAnswering) {
                if (start == null) {
                    return finish(ledger, false, "visual_qa_unavailable", report,
                            "nothing is listening at " + url + " and no start command was configured");
                }
                Path previewLog = ledger.runDirectory().resolve("preview.log");
                report.put("preview_log", previewLog.toString());
                server = startServer(loaded.root(), start, previewLog);
                // Bounded, and several answers in a row rather than the first one: a cold dev
                // server accepts a connection before it can serve the page (#38).
                ServerReadiness.Result readiness = ServerReadiness.await(url, readyTimeout);
                report.put("readiness", readiness.toMap());
                if (!readiness.ready()) {
                    // The server's own log is the first thing anybody would want to read here,
                    // and until it was quoted the message sounded like the command had failed
                    // when the log said "ready in 1784 ms".
                    report.put("reason", "server_not_ready");
                    return finish(ledger, false, "visual_qa_unavailable", report,
                            "started `" + start + "` but the dev server never became ready: "
                                    + readiness.describe(url) + ". Its output ended with: "
                                    + logTail(previewLog));
                }
            } else {
                // No start in the contract: pointing at a running app is the operator's choice.
                // Recorded anyway, because "which server answered" belongs in the evidence.
                report.put("used_existing_server", true);
            }

            List<String> command = new ArrayList<>();
            command.add(nodeExecutable());
            command.add(script.toString());
            command.add("--url");
            command.add(url);
            command.add("--out");
            command.add(shots.toString());
            command.add("--ready-seconds");
            command.add(Long.toString(SETTLE_SECONDS));
            for (String scenario : visual.scenarios()) {
                command.add("--scenario");
                command.add(ProcessRunner.argument(command.get(0), scenario));
            }
            Duration budget = adapterBudget(visual.scenarios());
            report.put("adapter_timeout_seconds", budget.toSeconds());
            ProcessRunner.Result result = processes.run(command, loaded.root(), budget, 256 * 1024);
            report.put("exit_code", (long) result.exitCode());
            report.put("timed_out", result.timedOut());
            report.put("stdout", result.stdout());
            report.put("stderr", result.stderr());
            Path adapterReport = shots.resolve("visual-qa.json");
            if (Files.isRegularFile(adapterReport)) {
                Object parsed = Json.parse(Files.readString(adapterReport));
                if (parsed instanceof Map<?, ?> map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> body = (Map<String, Object>) map;
                    report.put("adapter", body);
                    report.put("image_evidence", imageEvidence(body));
                    boolean ok = Boolean.TRUE.equals(body.get("ok"));
                    String code = String.valueOf(body.getOrDefault("code", ok ? "passed" : "visual_qa_failed"));
                    if (ok && !hasScreenshot(body)) {
                        return finish(ledger, false, "visual_qa_no_evidence", report,
                                "adapter claimed pass without a screenshot");
                    }
                    return finish(ledger, ok, code, report, null);
                }
            }
            if (result.timedOut()) {
                return finish(ledger, false, "visual_qa_unavailable", report, "browser visual QA timed out");
            }
            return finish(ledger, false, "visual_qa_unavailable", report,
                    "adapter wrote no visual-qa.json (is node and Edge/Chrome installed?)");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw interrupted;
        } catch (Exception failure) {
            return finish(ledger, false, "visual_qa_unavailable", report,
                    failure.getClass().getSimpleName() + ": " + failure.getMessage());
        } finally {
            if (server != null) {
                server.descendants().forEach(ProcessHandle::destroy);
                server.destroy();
            }
        }
    }

    private Outcome finish(EvidenceLedger ledger, boolean ok, String code, Map<String, Object> report,
                           String message) throws IOException {
        if (message != null) report.put("message", message);
        report.put("ok", ok);
        report.put("code", code);
        report.put("finished_at", Instant.now().toString());
        if (report.remove("started_nanos_internal") instanceof Long started) {
            report.put("duration_ms", Math.max(0, (System.nanoTime() - started) / 1_000_000L));
        }
        Path path = ledger.writeReport("visual-qa", report);
        ledger.append("visual_qa", Map.of("ok", ok, "code", code, "report", path.toString()));
        ledger.recordCorpusVisibility(report);
        return new Outcome(ok, code, path, report);
    }

    /**
     * How long the browser adapter may take.
     *
     * Two minutes covers a browser start, a handful of navigations and their assertions.
     * A scenario may also declare `wait <n>` steps, and those seconds are the operator
     * asking the page for time it needs — charging them against a fixed ceiling turns a
     * legal contract into `visual_qa_unavailable`, which stops the run with no fix round
     * and points the blame at the browser. So declared waits are added on top, with an
     * upper bound of their own: a contract cannot talk the harness into running forever.
     */
    public static Duration adapterBudget(List<String> scenarios) {
        double declared = 0;
        for (String scenario : scenarios) {
            if (scenario == null) continue;
            var held = WAIT_STEP.matcher(scenario);
            while (held.find()) declared += Double.parseDouble(held.group(1));
            var until = WAIT_FOR_STEP.matcher(scenario);
            while (until.find()) declared += WAIT_FOR_SECONDS;
        }
        long waited = Math.min(Math.round(Math.ceil(declared)), MAX_DECLARED_WAIT_SECONDS);
        // Each scenario navigates afresh and may spend up to the settle bound before step 1
        // (#38). A ready page spends well under a second of it; the bound is what is budgeted.
        long settling = Math.min((long) scenarios.size() * SETTLE_SECONDS, MAX_SETTLE_SECONDS);
        return Duration.ofMinutes(2).plusSeconds(waited).plusSeconds(settling);
    }

    /**
     * How long the adapter lets a freshly navigated page settle before step 1: load, network
     * idle, and the first step's element on screen (#38). Passed as {@code --ready-seconds}.
     */
    public static final long SETTLE_SECONDS = 15;
    private static final long MAX_SETTLE_SECONDS = 5 * 60;

    /** Deliberately loose: over-counting a `wait` inside a label only buys time. */
    private static final java.util.regex.Pattern WAIT_STEP =
            java.util.regex.Pattern.compile("(?i)\\bwait\\s*=?\\s*(\\d+(?:\\.\\d+)?)\\s*s?\\b");
    /** Matches the adapter's 15 s poll; over-counting only buys time. */
    private static final java.util.regex.Pattern WAIT_FOR_STEP =
            java.util.regex.Pattern.compile("(?i)\\bwait-for\\b");
    private static final long WAIT_FOR_SECONDS = 15;
    private static final long MAX_DECLARED_WAIT_SECONDS = 15 * 60;

    private static boolean hasScreenshot(Map<String, Object> body) {
        Object scenarios = body.get("scenarios");
        if (!(scenarios instanceof List<?> list) || list.isEmpty()) return false;
        for (Object item : list) {
            if (item instanceof Map<?, ?> row && row.get("screenshot") instanceof String path
                    && Files.isRegularFile(Path.of(path))) {
                return true;
            }
        }
        return false;
    }

    /** Durable image paths plus hashes; temporary browser profiles are never evidence. */
    private static List<Map<String, Object>> imageEvidence(Map<String, Object> body) {
        List<Map<String, Object>> evidence = new ArrayList<>();
        Object scenarios = body.get("scenarios");
        if (!(scenarios instanceof List<?> rows)) return evidence;
        for (Object item : rows) {
            if (!(item instanceof Map<?, ?> scenario)) continue;
            addImage(evidence, scenario.get("screenshot"));
            Object steps = scenario.get("steps");
            if (steps instanceof List<?> stepRows) {
                for (Object step : stepRows) {
                    if (step instanceof Map<?, ?> one) addImage(evidence, one.get("screenshot_after"));
                }
            }
        }
        return List.copyOf(evidence);
    }

    /**
     * Screenshots in an {@code image_evidence} list, counted once per file. The narration
     * and {@code oseer report} both count through here, so they cannot disagree (#39): one
     * counted entries and the other distinct paths, and a run said 19 in one place and 12
     * in the other.
     */
    public static int screenshotCount(Object imageEvidence) {
        if (!(imageEvidence instanceof List<?> rows)) return 0;
        java.util.Set<String> paths = new java.util.LinkedHashSet<>();
        for (Object row : rows) {
            if (row instanceof Map<?, ?> image && image.get("path") != null) paths.add(String.valueOf(image.get("path")));
        }
        return paths.size();
    }

    private static void addImage(List<Map<String, Object>> into, Object candidate) {
        if (!(candidate instanceof String text)) return;
        Path file = Path.of(text);
        if (!Files.isRegularFile(file)) return;
        try {
            into.add(Map.of(
                    "path", file.toAbsolutePath().normalize().toString(),
                    "sha256", GitRepository.contentSha256(file),
                    "bytes", Files.size(file)));
        } catch (IOException ignored) {
            // hasScreenshot still fails closed if the adapter produced no readable image.
        }
    }

    public static String defaultStart(Path root) {
        dev.oseer.config.PreviewServer serving = dev.oseer.config.PreviewServer.detect(root);
        return serving == null ? null : serving.command();
    }

    /** The last few lines a started server printed, for a message about it not answering. */
    private static String logTail(Path log) {
        try {
            if (!Files.isRegularFile(log)) return "(no output)";
            List<String> lines = Files.readAllLines(log).stream()
                    .map(String::strip).filter(line -> !line.isEmpty()).toList();
            if (lines.isEmpty()) return "(no output)";
            List<String> tail = lines.subList(Math.max(0, lines.size() - 4), lines.size());
            return String.join(" / ", tail);
        } catch (IOException unreadable) {
            return "(log unreadable: " + unreadable.getMessage() + ")";
        }
    }

    public static Process startServer(Path root, String command, Path log) throws IOException {
        List<String> shell = Platform.shellCommand(command);
        Files.createDirectories(log.getParent());
        return new ProcessBuilder(shell).directory(root.toFile()).redirectErrorStream(true)
                .redirectOutput(log.toFile()).start();
    }

    public static boolean waitForHttp(String url, Duration limit) throws InterruptedException {
        return ServerReadiness.await(url, limit).ready();
    }

    /**
     * Is anything serving this URL?
     *
     * Pinned to HTTP/1.1, and that is the whole point of this method existing rather than
     * being one line inline. Java's HttpClient defaults to HTTP/2, and over cleartext that
     * means every request carries the h2c upgrade headers. A Node dev server with a
     * WebSocket server attached to the same port takes `Connection: Upgrade` for its own,
     * decides it is not a WebSocket, and leaves the socket hanging — so the request times
     * out against a server that is answering everyone else in seven milliseconds.
     *
     * Measured on Vite 8: the default client timed out three times out of three; the same
     * request pinned to HTTP/1.1 returned 200 in 7-23 ms. Both of this method's callers
     * failed the wrong way round because of it. The readiness wait reported
     * `visual_qa_unavailable` — "started `npm run dev` but the URL never answered" — for a
     * server whose own log said it was ready, and that code stops the run with no fix round.
     * Worse, the occupancy check concluded the port was free while a stranger was serving
     * it, which is exactly the case `visual_qa_port_occupied` exists to catch.
     *
     * A liveness probe has no use for HTTP/2 in any case.
     */
    public static boolean httpOk(String url) {
        // Closed after every probe, and not only out of tidiness. An HttpClient keeps a
        // keep-alive pool and a selector thread; `waitForHttp` calls this every 300 ms for
        // up to 45 s, so leaking one per call leaks a hundred and fifty of them per stage.
        // Worse, a pooled connection outlives the socket it was made to: a probe can be
        // handed a dead connection to a port that has since been rebound and answer "no"
        // about a server that is answering. Caught by one test poisoning the next.
        HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(2)).build();
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url)).GET()
                    .timeout(Duration.ofSeconds(5)).build();
            HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
            return response.statusCode() < 500;
        } catch (Exception ignored) {
            return false;
        } finally {
            // Not try-with-resources, and not `close()`. The answer to "is anything serving
            // this URL" is decided by the response; letting the shutdown of the client throw
            // into the same catch turns a server that answered into one that did not, and
            // `close()` waits on a keep-alive connection the other side may never close.
            try {
                client.shutdownNow();
            } catch (Exception alreadyGone) {
                LOG.debug("Ignoring HttpClient shutdown error after liveness probe", alreadyGone);
            }
        }
    }

    private static String nodeExecutable() {
        return Platform.isWindows() ? "node.exe" : "node";
    }

    static Path locateScript() {
        List<Path> candidates = new ArrayList<>();
        String home = System.getenv("OSEER_HOME");
        if (home != null && !home.isBlank()) candidates.add(Path.of(home, "scripts", "visual-qa.mjs"));
        candidates.add(Path.of("scripts", "visual-qa.mjs").toAbsolutePath());
        Path cwd = Path.of("").toAbsolutePath();
        for (Path dir = cwd; dir != null; dir = dir.getParent()) {
            candidates.add(dir.resolve("scripts/visual-qa.mjs"));
        }
        return candidates.stream().filter(Files::isRegularFile).findFirst().orElse(null);
    }
}
