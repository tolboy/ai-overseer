package dev.oseer.dashboard;

import com.sun.net.httpserver.HttpExchange;
import dev.oseer.config.ConfigFileStore;
import dev.oseer.config.ConnectionService;
import dev.oseer.config.ModelSettingsService;
import dev.oseer.config.UserConfig;
import dev.oseer.core.OseerLog;
import dev.oseer.json.Json;
import dev.oseer.process.ProcessRunner;
import dev.oseer.role.RoleRunner;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

import static dev.oseer.dashboard.HttpResponses.Response;

/**
 * Routes HTTP requests for {@link Dashboard}, enforcing local origin/host checks,
 * CSRF tokens, body size caps, and safe error responses across API and HTML endpoints.
 */
final class DashboardRouter {

    private static final OseerLog LOG = OseerLog.of(DashboardRouter.class);
    private static final int MAX_SETTINGS_BODY = 16 * 1024;
    private static final int MAX_LAUNCH_BODY = 160 * 1024;
    private static final int MAX_PREVIEW_BODY = 32 * 1024;

    private final Path project;
    private final Path home;
    private final String token;
    private final String renderedIndexHtml;
    private final Dashboard.DecisionOpener decisions;
    private final NextRun nextRun;
    private final SettingsEditor settings;
    private final RunAnalytics analytics;
    private final ConnectionService connections;
    private final ModelSettingsService models;
    private final Function<String, String> environment;
    private final Supplier<RunLauncher> launcherSupplier;
    private final Supplier<Integer> portSupplier;

    private final CredentialWarnings credentialWarnings;
    /** Null for an embedded router: then the snapshot cache ages out like the old poll. */
    private volatile DashboardWatch watch;
    private final SnapshotCache<String> stateCache = new SnapshotCache<>(
            () -> watch == null ? 0 : watch.version(), () -> watch != null && watch.live(), System::nanoTime);
    private volatile DashboardEvents events;
    /** Ordinary requests share the old pool size; event streams are counted separately. */
    private final java.util.concurrent.Semaphore requestSlots = new java.util.concurrent.Semaphore(8);

    DashboardRouter(
            Path project,
            Path home,
            String token,
            String renderedIndexHtml,
            Dashboard.DecisionOpener decisions,
            NextRun nextRun,
            SettingsEditor settings,
            RunAnalytics analytics,
            ConnectionService connections,
            ModelSettingsService models,
            Function<String, String> environment,
            Supplier<RunLauncher> launcherSupplier,
            Supplier<Integer> portSupplier) {
        this(project, home, token, renderedIndexHtml, decisions, nextRun, settings, analytics, connections, models,
                environment, launcherSupplier, portSupplier,
                new CredentialWarnings(new dev.oseer.execution.CredentialResolver(environment)));
    }

    DashboardRouter(
            Path project,
            Path home,
            String token,
            String renderedIndexHtml,
            Dashboard.DecisionOpener decisions,
            NextRun nextRun,
            SettingsEditor settings,
            RunAnalytics analytics,
            ConnectionService connections,
            ModelSettingsService models,
            Function<String, String> environment,
            Supplier<RunLauncher> launcherSupplier,
            Supplier<Integer> portSupplier,
            CredentialWarnings credentialWarnings) {
        this.credentialWarnings = credentialWarnings;
        this.project = project;
        this.home = home;
        this.token = token;
        this.renderedIndexHtml = renderedIndexHtml;
        this.decisions = decisions;
        this.nextRun = nextRun;
        this.settings = settings;
        this.analytics = analytics;
        this.connections = connections;
        this.models = models;
        this.environment = environment;
        this.launcherSupplier = launcherSupplier;
        this.portSupplier = portSupplier;
    }

    /** Turns on the file watcher and GET /api/events. {@code open} goes false when the server stops. */
    DashboardRouter live(DashboardWatch watcher, java.util.function.BooleanSupplier open) {
        this.watch = watcher;
        this.events = new DashboardEvents(this::stateJson, this::jobsJson,
                () -> watcher == null ? 0 : watcher.version(), open);
        return this;
    }

    void handle(HttpExchange exchange) throws IOException {
        String authority = "127.0.0.1:" + portSupplier.get();
        Response response;
        if (!HttpResponses.validLocalRequest(exchange, authority)) {
            response = Response.jsonRaw(403, "{}");
        } else if ("GET".equals(exchange.getRequestMethod()) && "/api/events".equals(exchange.getRequestURI().getPath())) {
            DashboardEvents stream = events;
            if (stream != null && stream.serve(exchange)) return;
            response = Response.json(503, Map.of("error", "events_unavailable"));
        } else {
            requestSlots.acquireUninterruptibly();
            try {
                response = dispatch(exchange);
            } finally {
                requestSlots.release();
            }
        }
        HttpResponses.sendDashboard(exchange, response);
    }

    /** The overview snapshot as JSON, shared by GET /api/state and the event stream; null when unavailable. */
    String stateJson() {
        try {
            return stateCache.get(() -> Json.write(
                    DashboardState.snapshot(project, UserConfig.load(home), credentialWarnings::get)));
        } catch (Exception failed) {
            LOG.debug("Dashboard state snapshot failed", failed);
            return null;
        }
    }

    String jobsJson() {
        RunLauncher runs = launcherSupplier.get();
        try {
            return Json.write(Map.of("enabled", runs != null, "jobs", runs == null ? List.of() : runs.jobs()));
        } catch (RuntimeException failed) {
            LOG.debug("Launch job list failed", failed);
            return null;
        }
    }

    int stateBuilds() { return stateCache.builds(); }

    private void changedHere() {
        stateCache.invalidate();
        DashboardWatch watcher = watch;
        if (watcher != null) watcher.touch();
    }

    /**
     * A write that succeeded. Credential warnings are dropped before the version moves, so a
     * concurrent {@code /api/state} cannot cache the old warnings under the new version.
     * Read-only previews and refused requests do not call this.
     */
    private void noteMutation() {
        credentialWarnings.invalidate();
        changedHere();
    }

    private Response dispatch(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        if ("POST".equals(method)) {
            if (path.startsWith("/api/connections/") || path.startsWith("/api/models/")
                    || path.startsWith("/api/launch/")) {
                return handleProtectedJsonPost(exchange, path);
            }
            if (path.startsWith("/decide/")) {
                return handleDecidePost(exchange, path);
            }
            if ("/api/next-run/preview".equals(path) || "/api/settings/preview".equals(path)
                    || "/api/settings/apply".equals(path)) {
                return handleSettingsPost(exchange, path);
            }
            return Response.jsonRaw(405, "{}");
        }
        if (!"GET".equals(method)) {
            return Response.jsonRaw(405, "{}");
        }
        return handleGet(exchange, path);
    }

    private Response handleProtectedJsonPost(HttpExchange exchange, String path) throws IOException {
        String suppliedToken = exchange.getRequestHeaders().getFirst("X-Overseer-Token");
        if (!HttpResponses.tokensEqual(token, suppliedToken)) {
            return Response.json(403, Map.of("ok", false, "code", "settings_token_invalid"));
        }
        if (!HttpResponses.isJsonContentType(exchange.getRequestHeaders().getFirst("Content-Type"))) {
            return Response.json(415, Map.of("ok", false, "code", "settings_json_required"));
        }
        int bodyLimit = "/api/models/save-jev-policy".equals(path) || path.startsWith("/api/launch/")
                ? MAX_LAUNCH_BODY : MAX_SETTINGS_BODY;
        byte[] input = exchange.getRequestBody().readNBytes(bodyLimit + 1);
        if (input.length > bodyLimit) {
            return Response.json(413, Map.of("ok", false, "code", "settings_body_too_large"));
        }
        Map<String, Object> payload = HttpResponses.parseStrictJsonObject(input);
        if (payload == null) {
            return Response.json(400, Map.of("ok", false, "code", "settings_json_invalid"));
        }
        if (path.startsWith("/api/launch/")) {
            return handleLaunchPost(path, payload);
        }
        if (path.startsWith("/api/models/")) {
            var outcome = models.apply(path.substring("/api/models/".length()), payload);
            if (outcome.status() >= 200 && outcome.status() < 300) noteMutation();
            return Response.json(outcome.status(), outcome.report());
        }
        String operation = path.substring("/api/connections/".length());
        ConnectionService.Outcome outcome = connections.apply(operation, payload);
        // A check reads the connection and does not write it. Other successes do.
        if (outcome.status() >= 200 && outcome.status() < 300 && !"check".equals(operation)) noteMutation();
        return Response.json(outcome.status(), outcome.report());
    }

    private Response handleLaunchPost(String path, Map<String, Object> payload) {
        RunLauncher runs = launcherSupplier.get();
        if (runs == null) {
            return Response.json(404, Map.of("ok", false, "code", "launcher_disabled"));
        }
        try {
            Map<String, Object> result = switch (path) {
                case "/api/launch/inspect" -> runs.inspect(payload);
                case "/api/launch/preview" -> runs.preview(payload);
                case "/api/launch/start" -> runs.start(payload);
                case "/api/launch/answer" -> runs.answer(payload);
                case "/api/launch/land" -> runs.land(payload);
                case "/api/launch/cancel" -> runs.cancel(payload);
                case "/api/launch/attach" -> runs.attach(payload);
                default -> throw new RunLauncher.Refused(404, "launch_unknown", "no such action");
            };
            // inspect and preview only read. attach persists a job, so it moves the version.
            // A refused launch throws before this.
            if ("/api/launch/start".equals(path) || "/api/launch/answer".equals(path)
                    || "/api/launch/land".equals(path) || "/api/launch/cancel".equals(path)
                    || "/api/launch/attach".equals(path)) {
                noteMutation();
            }
            return Response.json(200, result);
        } catch (RunLauncher.Refused refused) {
            return Response.json(refused.status(), refused.toMap());
        }
    }

    private Response handleDecidePost(HttpExchange exchange, String path) throws IOException {
        String runId = path.substring("/decide/".length());
        Map<String, String> form = HttpResponses.parseQuery(
                new String(exchange.getRequestBody().readNBytes(4096), StandardCharsets.UTF_8));
        if (decisions == null) {
            return Response.html(404, notice("{{t:dash.this_action_is_not_connected}}"));
        }
        if (!HttpResponses.tokensEqual(token, form.getOrDefault("token", ""))) {
            return Response.html(403, notice("{{t:dash.request_did_not_originate_from}}"));
        }
        if (!runId.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,79}")) {
            return Response.html(404, notice("{{t:dash.no_such_run}}"));
        }
        try {
            String url = decisions.open(runId);
            noteMutation();
            return Response.redirect(url);
        } catch (Exception refused) {
            LOG.debug("Decision page open refused for run " + runId, refused);
            return Response.html(409, notice(
                    "{{t:dash.decision_page_for}} " + runId + " {{t:dash.is_not_open}} " + refused.getMessage()));
        }
    }

    private Response handleSettingsPost(HttpExchange exchange, String path) throws IOException {
        if (!HttpResponses.tokensEqual(token, String.valueOf(exchange.getRequestHeaders().getFirst("X-Overseer-Token")))) {
            return Response.jsonRaw(403, "{}");
        }
        byte[] input = exchange.getRequestBody().readNBytes(MAX_PREVIEW_BODY + 1);
        if (input.length > MAX_PREVIEW_BODY) {
            return Response.json(413, Map.of("error", "preview_too_large"));
        }
        try {
            Map<String, Object> request = Json.parseObject(new String(input, StandardCharsets.UTF_8));
            Object result = switch (path) {
                case "/api/settings/preview" -> settings.preview(request, Messages.language(exchange));
                case "/api/settings/apply" -> settings.apply(request);
                default -> nextRun.preview(request);
            };
            if ("/api/settings/apply".equals(path)) noteMutation();
            return Response.json(200, result);
        } catch (NextRun.Conflict changed) {
            return Response.json(409, Map.of("error", "config_conflict", "message", changed.getMessage()));
        } catch (ConfigFileStore.Refused refused) {
            return Response.json(409, Map.of("error", refused.code(), "message", refused.getMessage()));
        } catch (IllegalArgumentException | Json.JsonException invalid) {
            return Response.json(400, Map.of("error", "invalid_preview", "message", String.valueOf(invalid.getMessage())));
        } catch (Exception unavailable) {
            LOG.debug("Settings POST failed for " + path, unavailable);
            return Response.json(503, Map.of("error", "Settings unavailable; reload configuration"));
        }
    }

    private Response handleGet(HttpExchange exchange, String path) {
        return switch (path) {
            case "/" -> Response.html(200, renderedIndexHtml);
            case "/favicon.ico" -> Response.noContent();
            case "/api/models" -> getModels();
            case "/api/connections" -> getConnections();
            case "/api/next-run" -> getNextRun(exchange);
            case "/api/config" -> getConfig();
            case "/api/pipeline" -> getPipeline();
            case "/api/launch/jobs" -> getLaunchJobs();
            case "/api/state" -> getState();
            case "/api/settings" -> getSettings(exchange);
            case "/api/analytics" -> getAnalytics(exchange);
            default -> handlePrefixGet(exchange, path);
        };
    }

    private Response handlePrefixGet(HttpExchange exchange, String path) {
        if (path.startsWith("/api/launch/jobs/")) {
            RunLauncher runs = launcherSupplier.get();
            try {
                if (runs == null) throw new RunLauncher.Refused(404, "launcher_disabled", "the launcher is off");
                return Response.json(200, runs.job(path.substring("/api/launch/jobs/".length())));
            } catch (RunLauncher.Refused refused) {
                return Response.json(refused.status(), refused.toMap());
            }
        }
        if ("/api/plan-reviews".equals(path)) {
            try {
                return Response.json(200, PlanReviewView.list(project));
            } catch (Exception unavailable) {
                LOG.debug("Plan review list failed", unavailable);
                return Response.json(503, Map.of("error", "plan_review_unavailable"));
            }
        }
        if (path.startsWith("/api/plan-reviews/")) {
            String runId = path.substring("/api/plan-reviews/".length());
            try {
                return Response.json(200, PlanReviewView.detail(project, java.net.URLDecoder.decode(runId, java.nio.charset.StandardCharsets.UTF_8)));
            } catch (PlanReviewView.NotFound missing) {
                return Response.json(404, Map.of("error", "run_not_found"));
            } catch (Exception unavailable) {
                LOG.debug("Plan review detail failed for " + runId, unavailable);
                return Response.json(503, Map.of("error", "plan_review_unavailable"));
            }
        }
        if (path.startsWith("/api/runs/")) {
            String runId = path.substring("/api/runs/".length());
            Path runProject = runProject(exchange, runId);
            try {
                if (runProject == null) throw new RunTimeline.NotFound();
                Map<String, Object> timeline = RunTimeline.read(runProject, runId);
                withJobNarration(exchange, runId, timeline);
                return Response.json(200, timeline);
            } catch (RunTimeline.NotFound missing) {
                Map<String, Object> fallback = jobTimelineFallback(exchange, runId);
                if (fallback != null) return Response.json(200, fallback);
                return Response.json(404, Map.of("error", "run_not_found"));
            } catch (Exception unavailable) {
                LOG.debug("Run timeline unavailable for " + path, unavailable);
                return Response.json(503, Map.of("error", "Run unavailable"));
            }
        }
        if (path.startsWith("/evidence/")) {
            return getEvidence(exchange, path);
        }
        return Response.jsonRaw(404, "{}");
    }

    private Response getModels() {
        try {
            return Response.json(200, models.list());
        } catch (Exception failed) {
            LOG.debug("Model settings listing failed", failed);
            return Response.json(503, Map.of("ok", false, "code", "settings_unavailable"));
        }
    }

    private Response getConnections() {
        try {
            return Response.json(200, connections.list());
        } catch (RuntimeException unavailable) {
            LOG.debug("Connections listing failed", unavailable);
            return Response.json(503, Map.of("ok", false, "code", "connections_unavailable"));
        }
    }

    private Response getNextRun(HttpExchange exchange) {
        try {
            String task = HttpResponses.parseQuery(exchange.getRequestURI().getRawQuery()).get("task");
            return Response.json(200, nextRun.describe(task));
        } catch (NextRun.Conflict changed) {
            return Response.json(409, Map.of("error", "config_conflict", "message", changed.getMessage()));
        } catch (IllegalArgumentException invalid) {
            return Response.json(400, Map.of("error", "invalid_task", "message", String.valueOf(invalid.getMessage())));
        } catch (Exception unavailable) {
            LOG.debug("Next-run describe failed", unavailable);
            return Response.json(503, Map.of("error", "Settings unavailable; reload configuration"));
        }
    }

    private Response getConfig() {
        try {
            ProcessRunner processes = new ProcessRunner();
            return Response.json(200, ConfigView.of(project, UserConfig.load(home),
                    profile -> RoleRunner.executableFound(processes, profile), environment));
        } catch (Exception failed) {
            LOG.debug("Config view failed", failed);
            return Response.json(503, Map.of("error", "Settings unavailable; inspect Overseer configuration"));
        }
    }

    private Response getPipeline() {
        try {
            ProcessRunner processes = new ProcessRunner();
            UserConfig user = UserConfig.load(home);
            Map<String, Object> config = ConfigView.of(project, user,
                    profile -> RoleRunner.executableFound(processes, profile), environment);
            return Response.json(200, PipelineView.of(config, models.list(), user));
        } catch (Exception failed) {
            LOG.debug("Pipeline view failed", failed);
            return Response.json(503, Map.of("error", "pipeline_unavailable"));
        }
    }

    private Response getLaunchJobs() {
        RunLauncher runs = launcherSupplier.get();
        return Response.json(200, Map.of("enabled", runs != null, "jobs", runs == null ? List.of() : runs.jobs()));
    }

    private Response getEvidence(HttpExchange exchange, String path) {
        Map<String, String> query = HttpResponses.parseQuery(exchange.getRequestURI().getRawQuery());
        String[] parts = path.substring("/evidence/".length()).split("/", 3);
        if (!HttpResponses.tokensEqual(token, query.getOrDefault("t", ""))) {
            return Response.jsonRaw(403, "{}");
        }
        if (parts.length != 3) {
            return Response.jsonRaw(404, "{}");
        }
        try {
            Path runProject = runProject(exchange, parts[0]);
            if (runProject == null) throw new RunTimeline.NotFound();
            RunTimeline.Evidence evidence = RunTimeline.evidence(runProject, parts[0], parts[1], parts[2]);
            return Response.binary(200, evidence.contentType(), evidence.bytes());
        } catch (RunTimeline.NotFound missing) {
            return Response.jsonRaw(404, "{}");
        } catch (Exception unavailable) {
            LOG.debug("Evidence fetch failed for " + path, unavailable);
            return Response.jsonRaw(503, "{}");
        }
    }

    private Response getState() {
        String json = stateJson();
        return json == null
                ? Response.json(503, Map.of("error", "State unavailable; inspect Overseer configuration"))
                : Response.jsonRaw(200, json);
    }

    private Response getSettings(HttpExchange exchange) {
        try {
            String task = HttpResponses.parseQuery(exchange.getRequestURI().getRawQuery()).get("task");
            return Response.json(200, settings.describe(task));
        } catch (NextRun.Conflict changed) {
            return Response.json(409, Map.of("error", "config_conflict", "message", changed.getMessage()));
        } catch (IllegalArgumentException invalid) {
            return Response.json(400, Map.of("error", "invalid_settings", "message", String.valueOf(invalid.getMessage())));
        } catch (Exception unavailable) {
            LOG.debug("Personal settings describe failed", unavailable);
            return Response.json(503, Map.of("error", "Personal settings unavailable"));
        }
    }

    private Response getAnalytics(HttpExchange exchange) {
        try {
            Map<String, String> query = HttpResponses.parseQuery(exchange.getRequestURI().getRawQuery());
            return Response.json(200, analytics.read(query.get("task"), query.get("run")));
        } catch (IllegalArgumentException invalid) {
            return Response.json(400, Map.of("error", "invalid_filter"));
        } catch (Exception unavailable) {
            LOG.debug("Analytics read failed", unavailable);
            return Response.json(503, Map.of("error", "Analytics unavailable"));
        }
    }

    private Path runProject(HttpExchange exchange, String runId) {
        String job = HttpResponses.parseQuery(exchange.getRequestURI().getRawQuery()).get("job");
        if (job != null && !job.isBlank()) {
            RunLauncher runs = launcherSupplier.get();
            Path owned = runs == null ? null : runs.projectOf(job);
            // A job the launcher no longer knows (a restart, an old link) still names a run
            // whose files are on disk: read them rather than answer 404.
            if (owned != null) return owned;
        }
        return DashboardState.locateRunRoot(project, runId);
    }

    /**
     * A live run whose files do not say what it is doing yet (model checks, the baseline,
     * worktree setup) borrows the launcher job's last narration lines as its next step, so the
     * page does not fall silent once run.json exists.
     */
    private void withJobNarration(HttpExchange exchange, String runId, Map<String, Object> timeline) {
        Object state = timeline.get("state");
        if (timeline.get("next_step") != null || !("starting".equals(state) || "running".equals(state))) return;
        String jobId = HttpResponses.parseQuery(exchange.getRequestURI().getRawQuery()).get("job");
        RunLauncher runs = launcherSupplier.get();
        if (jobId == null || jobId.isBlank() || runs == null) return;
        try {
            Map<String, Object> job = runs.job(jobId);
            if (!runId.equals(job.get("run_id")) || !(job.get("narration") instanceof List<?> lines) || lines.isEmpty()) return;
            List<String> text = lines.stream().map(String::valueOf).toList();
            timeline.put("next_step", String.join("\n", text.subList(Math.max(0, text.size() - 4), text.size())));
        } catch (RunLauncher.Refused | RuntimeException ignored) {
            // The narration is a courtesy; the timeline stands on its own.
        }
    }

    /**
     * Synthesizes a starting or failed-before-reservation timeline from an active/ended launcher
     * job so opening a freshly started run never stalls on HTTP 404 "Run not found." while
     * pre-run checks execute or when pre-run checks refuse launch before run.json exists.
     */
    private Map<String, Object> jobTimelineFallback(HttpExchange exchange, String runId) {
        String jobId = HttpResponses.parseQuery(exchange.getRequestURI().getRawQuery()).get("job");
        if (jobId == null || jobId.isBlank()) return null;
        RunLauncher runs = launcherSupplier.get();
        if (runs == null) return null;
        Map<String, Object> job;
        try {
            job = runs.job(jobId);
        } catch (RunLauncher.Refused ignored) {
            return null;
        }
        if (!runId.equals(job.get("run_id"))) return null;
        String jobState = String.valueOf(job.getOrDefault("state", ""));
        Map<String, Object> timeline = new java.util.LinkedHashMap<>();
        timeline.put("run_id", runId);
        timeline.put("task_id", job.get("label"));
        timeline.put("observed_at", java.time.Instant.now().toString());
        if (job.get("started_at") != null) timeline.put("started_at", job.get("started_at"));
        timeline.put("steps", List.of());
        timeline.put("workflow", List.of());
        Map<String, Object> totals = new java.util.LinkedHashMap<>();
        if (job.get("elapsed_ms") != null) totals.put("duration_ms", job.get("elapsed_ms"));
        totals.put("duration_complete", !"running".equals(jobState));
        timeline.put("totals", totals);
        List<String> narration = job.get("narration") instanceof List<?> lines
                ? lines.stream().map(String::valueOf).toList() : List.of();
        if ("running".equals(jobState)) {
            timeline.put("state", "starting");
            if (!narration.isEmpty()) {
                int from = Math.max(0, narration.size() - 6);
                timeline.put("next_step", String.join("\n", narration.subList(from, narration.size())));
            } else {
                timeline.put("next_step", "Starting process and running pre-run checks…");
            }
            return timeline;
        }
        timeline.put("state", "finished");
        timeline.put("ok", false);
        Map<?, ?> result = job.get("result") instanceof Map<?, ?> map ? map : Map.of();
        String code = result.get("code") instanceof String text && !text.isBlank() ? text : jobState;
        timeline.put("reason", code);
        List<Map<String, Object>> causes = new java.util.ArrayList<>();
        if (result.get("failed_checks") instanceof List<?> rows) {
            for (Object raw : rows) {
                if (raw instanceof Map<?, ?> row) {
                    Map<String, Object> cause = new java.util.LinkedHashMap<>();
                    cause.put("stage", "pre-run check");
                    if (row.get("profile") != null) cause.put("profile", row.get("profile"));
                    if (row.get("code") != null) cause.put("code", row.get("code"));
                    if (row.get("detail") != null) cause.put("detail", row.get("detail"));
                    causes.add(cause);
                }
            }
        }
        if (!causes.isEmpty()) timeline.put("stop_causes", causes);
        List<String> notes = new java.util.ArrayList<>();
        if (result.get("message") instanceof String msg && !msg.isBlank()) notes.add(msg);
        if (job.get("note") instanceof String note && !note.isBlank()) notes.add(note);
        if (!narration.isEmpty()) {
            int from = Math.max(0, narration.size() - 10);
            notes.add(String.join("\n", narration.subList(from, narration.size())));
        }
        if (!notes.isEmpty()) timeline.put("next_step", String.join("\n", notes));
        return timeline;
    }

    private static String notice(String text) {
        return "<!doctype html><meta charset=utf-8><title>AI Overseer</title><p>"
                + text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                + "</p><p><a href=\"/\">{{t:dash.back_to_dashboard}}</a></p>";
    }
}
