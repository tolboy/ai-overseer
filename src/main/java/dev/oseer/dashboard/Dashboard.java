package dev.oseer.dashboard;

import com.sun.net.httpserver.HttpServer;
import dev.oseer.BundledResources;
import dev.oseer.config.ConnectionService;
import dev.oseer.config.ModelSettingsService;
import dev.oseer.config.UserConfig;
import dev.oseer.execution.CredentialResolver;
import dev.oseer.execution.OsCredentialStore;
import dev.oseer.execution.OsCredentialStores;
import dev.oseer.process.ProcessRunner;
import dev.oseer.role.RoleRunner;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;

/**
 * Local projection and versioned settings editor. No dispatch, approval or terminal input.
 *
 * <p>HTTP routing, CSRF/origin validation, and error mapping are delegated to
 * {@link DashboardRouter} and {@link HttpResponses}.
 */
public final class Dashboard implements AutoCloseable {

    /** Finds or starts the decision page for one pending run, and returns its URL. */
    @FunctionalInterface
    public interface DecisionOpener {
        String open(String runId) throws Exception;
    }

    private final HttpServer server;
    private volatile RunLauncher launcher;
    private final ExecutorService requests;
    private final DashboardWatch watch;
    private volatile boolean stopped;

    public Dashboard(Path project, int port) throws IOException {
        this(project, port, null);
    }

    /** @param decisions null when the dashboard does not offer decision-page actions */
    public Dashboard(Path project, int port, DecisionOpener decisions) throws IOException {
        this(project, port, decisions, UserConfig.defaultHome(), System::getenv, OsCredentialStores.platform());
    }

    /** Explicit user scope lets tests and embedded callers avoid the operator's configuration. */
    public Dashboard(Path project, int port, DecisionOpener decisions, Path configHome,
                     Function<String, String> environment) throws IOException {
        this(project, port, decisions, configHome, environment, OsCredentialStores.unavailable());
    }

    /** A null vault keeps the environment-reference form and does not probe the OS. */
    public Dashboard(Path project, int port, DecisionOpener decisions, Path configHome,
                     Function<String, String> environment, OsCredentialStore credentials) throws IOException {
        this(project, port, decisions, new NextRun(project, configHome,
                profile -> RoleRunner.executableFound(new ProcessRunner(), profile)), environment, credentials);
    }

    public Dashboard(Path project, int port, DecisionOpener decisions, NextRun nextRun) throws IOException {
        this(project, port, decisions, nextRun, System::getenv, OsCredentialStores.unavailable());
    }

    private Dashboard(Path project, int port, DecisionOpener decisions, NextRun nextRun,
                      Function<String, String> environment, OsCredentialStore credentials) throws IOException {
        Path home = nextRun.home;
        SettingsEditor settings = new SettingsEditor(nextRun);
        RunAnalytics analytics = new RunAnalytics(project);
        OsCredentialStore vault = credentials == null ? OsCredentialStores.unavailable() : credentials;
        ConnectionService connections = new ConnectionService(home, environment, vault);
        ModelSettingsService models = new ModelSettingsService(home, project, environment);

        byte[] secret = new byte[24];
        new SecureRandom().nextBytes(secret);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        String renderedIndex = HTML
                .replace("{{CONNECTION_SETTINGS}}", ConnectionSettingsUi.html(vault.available()))
                .replace("{{MODEL_SETTINGS}}", ModelSettingsUi.html())
                .replace("{{SETTINGS_TOKEN}}", token)
                .replace("{{TOKEN}}", token)
                .replace("{{ACTIONS}}", decisions == null ? "false" : "true");

        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        // Virtual threads: an open page holds one long event stream; ordinary requests are
        // still limited to eight at a time inside the router.
        this.requests = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("oseer-dashboard-request-", 0).factory());
        this.server.setExecutor(requests);

        DashboardRouter router = new DashboardRouter(
                project, home, token, renderedIndex, decisions, nextRun, settings,
                analytics, connections, models, environment,
                () -> this.launcher,
                () -> this.server.getAddress().getPort(),
                new CredentialWarnings(new CredentialResolver(environment, vault)));
        this.watch = new DashboardWatch(project, home);
        router.live(watch, () -> !stopped);
        this.server.createContext("/", router::handle);
    }

    public void start() {
        server.start();
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    }

    /** The watcher's version, so tests can see which requests bump it. */
    long watchedVersion() {
        return watch.version();
    }

    @Override
    public void close() {
        stopped = true;
        watch.close();
        server.stop(0);
        requests.shutdownNow();
        RunLauncher runs = launcher;
        if (runs != null) runs.close();
    }

    /**
     * Lets the browser start, continue and cancel runs. Off unless the caller turns it on:
     * {@code oseer dashboard} does; an embedded dashboard stays read-only.
     */
    public Dashboard enableLauncher(RunLauncher runs) {
        this.launcher = runs;
        return this;
    }

    public static Map<String, Object> snapshot(Path project, UserConfig user) throws IOException {
        return DashboardState.snapshot(project, user);
    }

    public static List<Map<String, Object>> failovers(Object steps) {
        return DashboardState.failovers(steps);
    }

    public static Map<String, Object> publicAttempt(Map<String, Object> source) {
        return DashboardState.attemptView(source);
    }

    private static final String HTML = BundledResources.readText(
            "/dev/oseer/dashboard/dashboard.html")
            .replace("{{PERSONAL_HTML}}", DashboardControls.HTML.substring(
                    0, DashboardControls.HTML.indexOf("<section id=\"analytics\"")))
            .replace("{{ANALYTICS_HTML}}", DashboardControls.HTML.substring(
                    DashboardControls.HTML.indexOf("<section id=\"analytics\"")))
            .replace("{{SHELL_CSS}}", DashboardShell.CSS)
            .replace("{{SHELL_HEADER}}", DashboardShell.HEADER)
            .replace("{{SHELL_OVERVIEW}}", DashboardShell.OVERVIEW)
            .replace("{{SHELL_RUN_DETAIL}}", DashboardShell.RUN_DETAIL)
            .replace("{{SETTINGS_SCRIPT}}", DashboardControls.SCRIPT)
            .replace("{{SHELL_SCRIPT}}", DashboardShell.SCRIPT)
            .replace("{{LAUNCH_CSS}}", RunLauncherUi.CSS)
            .replace("{{LAUNCH_HTML}}", RunLauncherUi.HTML)
            .replace("{{LAUNCH_SCRIPT}}", RunLauncherUi.SCRIPT)
            .replace("{{BOARD_CSS}}", PipelineBoardUi.CSS)
            .replace("{{BOARD_HTML}}", PipelineBoardUi.HTML)
            .replace("{{BOARD_SCRIPT}}", PipelineBoardUi.SCRIPT);
}
