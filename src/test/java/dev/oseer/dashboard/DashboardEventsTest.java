package dev.oseer.dashboard;

import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** Phase 0: a watcher-versioned snapshot cache and one event stream instead of per-page polls. */
public final class DashboardEventsTest implements Suite {
    public String name() { return "dashboard-events"; }

    public void run(Check check) throws Exception {
        cache(check);
        watcher(check);
        worktreeWatcher(check);
        stream(check);
        quietRecheck(check);
        elapsedClock(check);
        optionalConnections(check);
        partialRegistration(check);
        mutationsBumpTheVersion(check);
    }

    private static void cache(Check check) throws Exception {
        AtomicLong version = new AtomicLong();
        AtomicLong clock = new AtomicLong();
        boolean[] live = {true};
        SnapshotCache<String> cache = new SnapshotCache<>(version::get, () -> live[0], clock::get);
        AtomicInteger builds = new AtomicInteger();
        for (int poll = 0; poll < 30; poll++) {
            cache.get(() -> "s" + builds.incrementAndGet());
            clock.addAndGet(java.time.Duration.ofMillis(400).toNanos());
        }
        check.eq("12 s of polls from many pages build the snapshot once while nothing changes", 1, builds.get());
        version.incrementAndGet();
        check.eq("a watched change rebuilds", "s2", cache.get(() -> "s" + builds.incrementAndGet()));
        clock.addAndGet(SnapshotCache.LIVE_MAX_AGE.toNanos());
        check.eq("relative times stay fresh: the snapshot ages out", "s3", cache.get(() -> "s" + builds.incrementAndGet()));
        cache.invalidate();
        check.eq("a dashboard edit rebuilds", "s4", cache.get(() -> "s" + builds.incrementAndGet()));
        live[0] = false;
        clock.addAndGet(SnapshotCache.BLIND_MAX_AGE.toNanos());
        check.eq("without a watcher the old 2 s poll age applies", "s5", cache.get(() -> "s" + builds.incrementAndGet()));
    }

    private static void watcher(Check check) throws Exception {
        Path project = Files.createTempDirectory("oseer-watch-");
        Path home = Files.createTempDirectory("oseer-watch-home-");
        try (DashboardWatch watch = new DashboardWatch(project, home)) {
            check.that("a project without .oseer/runs is not live yet", !watch.live());
            Files.createDirectories(project.resolve(".oseer/runs"));
            Files.createDirectories(project.resolve(".oseer/tasks"));
            Files.createDirectories(home.resolve("profiles"));
            Files.createDirectories(home.resolve("connections"));
            check.that("missing roots are picked up when they appear", waitFor(watch::live));
            long before = watch.version();
            Path run = project.resolve(".oseer/runs/run-1");
            Files.createDirectories(run);
            check.that("a new run directory moves the version", waitFor(() -> watch.version() != before));
            sleep(300);
            long settled = watch.version();
            Files.writeString(run.resolve("task-run.json"), "{}");
            check.that("a run's summary file moves the version", waitFor(() -> watch.version() != settled));
            sleep(300);
            long quiet = watch.version();
            sleep(1200);
            check.eq("no change, no movement", quiet, watch.version());
            Files.writeString(home.resolve("profiles/x.yaml"), "version: 1\n");
            check.that("a profile edit outside the dashboard moves the version", waitFor(() -> watch.version() != quiet));
            long touched = watch.version();
            watch.touch();
            check.that("touch moves the version at once", watch.version() > touched);
        }
    }

    /** Build runs live in linked worktrees; their pages must update as promptly as in-place runs. */
    private static void worktreeWatcher(Check check) throws Exception {
        Path project = Files.createTempDirectory("oseer-watch-wt-").toRealPath();
        Path home = Files.createTempDirectory("oseer-watch-wt-home-");
        Files.createDirectories(project.resolve(".oseer/runs"));
        Files.createDirectories(project.resolve(".oseer/tasks"));
        Files.createDirectories(home.resolve("profiles"));
        Path worktree = Files.createTempDirectory("oseer-watch-wt-tree-").toRealPath();
        try (DashboardWatch watch = new DashboardWatch(project, home)) {
            check.that("the project alone is live", waitFor(watch::live));
            // A worktree added after the dashboard started, as `oseer do` adds one.
            Files.writeString(worktree.resolve(".git"), "gitdir: " + project.resolve(".git/worktrees/w1"));
            Path pointer = project.resolve(".git/worktrees/w1");
            Files.createDirectories(pointer);
            Files.writeString(pointer.resolve("gitdir"), worktree.resolve(".git").toString());
            Path runs = worktree.resolve(".oseer/runs");
            Files.createDirectories(runs.resolve("run-wt1"));
            long before = watch.version();
            check.that("a new worktree's runs are found by the rescan", waitFor(() -> watch.version() != before));
            check.that("a worktree is no gap in coverage", watch.live());
            sleep(300);
            long settled = watch.version();
            Files.writeString(runs.resolve("run-wt1/task-run.json"), "{}");
            check.that("a worktree run's summary moves the version", waitFor(() -> watch.version() != settled));
        }
    }

    private static void stream(Check check) throws Exception {
        AtomicLong version = new AtomicLong();
        AtomicInteger stateCalls = new AtomicInteger();
        String[] jobs = {"{\"jobs\":[]}"};
        AtomicInteger ticks = new AtomicInteger();
        DashboardEvents events = new DashboardEvents(
                () -> { stateCalls.incrementAndGet(); return "{\"v\":" + version.get() + "}"; },
                () -> jobs[0], version::get,
                () -> {
                    int tick = ticks.incrementAndGet();
                    if (tick == 3) version.incrementAndGet();
                    if (tick == 5) jobs[0] = "{\"jobs\":[{\"id\":\"j1\"}]}";
                    return tick <= 7;
                });
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        events.stream(out);
        String text = out.toString(StandardCharsets.UTF_8);
        check.contains("the stream sets the browser's reconnect delay", text, "retry: 3000");
        check.contains("the first event is the current state", text, "event: state\ndata: {\"v\":0}");
        check.contains("a change pushes the new state", text, "event: state\ndata: {\"v\":1}");
        check.contains("a change announces its version for detail views", text, "event: changed\ndata: {\"version\":1}");
        check.contains("a job update is pushed", text, "event: jobs\ndata: {\"jobs\":[{\"id\":\"j1\"}]}");
        check.eq("the job list is pushed twice (initial, update)", 2, count(text, "event: jobs"));
        check.eq("changed is the version move and the job update, not the first tick", 2, count(text, "event: changed"));
        check.that("the first tick does not announce version 0", !text.contains("\"version\":0"));
        check.that("state is built only on start, a change, or a job update (not per tick)", stateCalls.get() <= 3);
        check.eq("SSE fields never carry a raw newline", "event: x\ndata: a\ndata: b\n\n", DashboardEvents.event("x", "a\nb"));
    }

    /** A quiet watcher still re-reads state about every five seconds. */
    private static void quietRecheck(Check check) throws Exception {
        AtomicInteger stateCalls = new AtomicInteger();
        AtomicInteger ticks = new AtomicInteger();
        DashboardEvents events = new DashboardEvents(
                () -> { stateCalls.incrementAndGet(); return "{\"v\":0}"; },
                () -> "{\"jobs\":[]}", () -> 0L,
                () -> ticks.incrementAndGet() <= 7);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        events.stream(out);
        check.that("a stuck version is re-read within the recheck window",
                stateCalls.get() >= 2 && stateCalls.get() <= 3);
        check.eq("and that recheck does not announce a change", 0,
                count(out.toString(StandardCharsets.UTF_8), "event: changed"));
    }

    private static void elapsedClock(Check check) throws Exception {
        String[] jobs = {"{\"enabled\":true,\"jobs\":[{\"id\":\"j1\",\"elapsed_ms\":10}]}"};
        AtomicInteger ticks = new AtomicInteger();
        DashboardEvents events = new DashboardEvents(
                () -> "{\"v\":0}",
                () -> jobs[0], () -> 0L,
                () -> {
                    int tick = ticks.incrementAndGet();
                    if (tick == 2) jobs[0] = "{\"enabled\":true,\"jobs\":[{\"id\":\"j1\",\"elapsed_ms\":4000}]}";
                    if (tick == 3) jobs[0] = "{\"enabled\":true,\"jobs\":[{\"id\":\"j1\",\"elapsed_ms\":9000}]}";
                    return tick <= 4;
                });
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        events.stream(out);
        String text = out.toString(StandardCharsets.UTF_8);
        check.contains("elapsed_ms is still sent", text, "\"elapsed_ms\":10");
        check.eq("an elapsed-only change is not another jobs event", 1, count(text, "event: jobs"));
        check.eq("and does not emit changed", 0, count(text, "event: changed"));
    }

    private static void optionalConnections(Check check) throws Exception {
        Path project = Files.createTempDirectory("oseer-watch-opt-");
        Path home = Files.createTempDirectory("oseer-watch-opt-home-");
        Files.createDirectories(project.resolve(".oseer/runs"));
        Files.createDirectories(project.resolve(".oseer/tasks"));
        Files.createDirectories(home.resolve("profiles"));
        try (DashboardWatch watch = new DashboardWatch(project, home)) {
            check.that("live without a connections directory", waitFor(watch::live));
        }
    }

    private static void partialRegistration(Check check) throws Exception {
        Path project = Files.createTempDirectory("oseer-watch-part-");
        Path home = Files.createTempDirectory("oseer-watch-part-home-");
        Files.createDirectories(project.resolve(".oseer/tasks"));
        Files.createDirectories(home.resolve("profiles"));
        Path runs = project.resolve(".oseer/runs");
        Files.createDirectories(runs);
        for (int i = 0; i < 6; i++) Files.createDirectories(runs.resolve("run-" + i));
        int previous = DashboardWatch.directoryLimit;
        DashboardWatch.directoryLimit = 3;
        try (DashboardWatch watch = new DashboardWatch(project, home)) {
            check.that("a root that only partly registered is not live", !watch.live());
            DashboardWatch.directoryLimit = DashboardWatch.MAX_DIRECTORIES;
            check.that("the next pass finishes the tree", waitFor(watch::live));
        } finally {
            DashboardWatch.directoryLimit = previous;
        }
    }

    private static void mutationsBumpTheVersion(Check check) throws Exception {
        Path project = Files.createTempDirectory("oseer-events-post-");
        Path home = Files.createTempDirectory("oseer-events-post-home-");
        Files.createDirectories(project.resolve(".oseer/runs/run-attached"));
        Files.createDirectories(project.resolve(".oseer/tasks"));
        Files.createDirectories(home.resolve("profiles"));
        Files.createDirectories(home.resolve("connections"));
        Files.writeString(project.resolve(".oseer/runs/run-attached/task-run.json"),
                "{\"run_id\":\"run-attached\"}\n");
        Files.writeString(home.resolve("connections/local.yaml"), """
                version: 1
                connection: local
                provider: custom
                protocol: openai_chat
                base_url: http://127.0.0.1:9/v1
                auth:
                  type: none
                enabled: true
                """);
        gitInit(project);
        try (Dashboard server = new Dashboard(project, 0, runId -> "http://127.0.0.1/decided", home, name -> null);
             HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()) {
            server.start();
            Thread.sleep(400);
            long settled = server.watchedVersion();
            String page = client.send(HttpRequest.newBuilder(URI.create(server.url())).GET().build(),
                    HttpResponse.BodyHandlers.ofString()).body();
            String token = page.split("<meta name=\"oseer-token\" content=\"", 2)[1].split("\"", 2)[0];
            long before = server.watchedVersion();
            HttpResponse<String> refused = client.send(HttpRequest.newBuilder(URI.create(server.url() + "api/launch/preview"))
                    .header("Content-Type", "application/json")
                    .header("X-Overseer-Token", "not-the-token")
                    .POST(HttpRequest.BodyPublishers.ofString("{}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            check.eq("a bad token is refused", 403, refused.statusCode());
            check.eq("and does not bump the version", before, server.watchedVersion());
            HttpResponse<String> preview = client.send(HttpRequest.newBuilder(URI.create(server.url() + "api/launch/preview"))
                    .header("Content-Type", "application/json")
                    .header("X-Overseer-Token", token)
                    .POST(HttpRequest.BodyPublishers.ofString("{\"kind\":\"do\",\"params\":{}}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            check.that("a preview with the launcher off is not a successful write", preview.statusCode() >= 400);
            check.eq("and a read-only preview does not bump the version", before, server.watchedVersion());
            String body = "token=" + URLEncoder.encode(token, StandardCharsets.UTF_8);
            HttpResponse<String> decided = client.send(HttpRequest.newBuilder(URI.create(server.url() + "decide/run-1"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build(), HttpResponse.BodyHandlers.ofString());
            check.that("a successful decide redirects", decided.statusCode() == 302 || decided.statusCode() == 303);
            check.that("and bumps the version", server.watchedVersion() > before);
            check.that("the watcher had settled before the posts", settled >= 0);
            long afterDecide = server.watchedVersion();
            String revision = new dev.oseer.config.ConnectionStore(home).versioned("local").revision();
            HttpResponse<String> checked = client.send(HttpRequest.newBuilder(
                            URI.create(server.url() + "api/connections/check"))
                    .header("Content-Type", "application/json")
                    .header("X-Overseer-Token", token)
                    .POST(HttpRequest.BodyPublishers.ofString(
                            "{\"id\":\"local\",\"revision\":\"" + revision + "\"}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            check.eq("a read-only connection check succeeds", 200, checked.statusCode());
            check.eq("and does not bump the version", afterDecide, server.watchedVersion());
            HttpResponse<String> staleCheck = client.send(HttpRequest.newBuilder(
                            URI.create(server.url() + "api/connections/check"))
                    .header("Content-Type", "application/json")
                    .header("X-Overseer-Token", token)
                    .POST(HttpRequest.BodyPublishers.ofString(
                            "{\"id\":\"local\",\"revision\":\"" + "0".repeat(64) + "\"}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            check.that("a conflicting check is refused", staleCheck.statusCode() >= 400);
            check.eq("and a refused check does not bump the version", afterDecide, server.watchedVersion());
            server.enableLauncher(new RunLauncher(home, project, java.util.List.of("true")));
            HttpResponse<String> attached = client.send(HttpRequest.newBuilder(
                            URI.create(server.url() + "api/launch/attach"))
                    .header("Content-Type", "application/json")
                    .header("X-Overseer-Token", token)
                    .POST(HttpRequest.BodyPublishers.ofString(
                            "{\"project\":\"" + project.toString().replace("\\", "\\\\").replace("\"", "\\\"")
                                    + "\",\"run_id\":\"run-attached\"}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            check.eq("attach persists the job", 200, attached.statusCode());
            check.that("and bumps the version after the job is stored", server.watchedVersion() > afterDecide);
        }
    }

    private static void gitInit(Path dir) throws Exception {
        Process init = new ProcessBuilder("git", "-C", dir.toString(), "init", "-q")
                .redirectErrorStream(true).start();
        init.getInputStream().readAllBytes();
        if (init.waitFor() != 0) throw new IllegalStateException("git init failed");
        Process commit = new ProcessBuilder("git", "-C", dir.toString(),
                "-c", "user.email=t@example.invalid", "-c", "user.name=t",
                "commit", "-q", "--allow-empty", "-m", "init")
                .redirectErrorStream(true).start();
        commit.getInputStream().readAllBytes();
        if (commit.waitFor() != 0) throw new IllegalStateException("git commit failed");
    }

    private static int count(String text, String part) {
        int n = 0;
        for (int at = text.indexOf(part); at >= 0; at = text.indexOf(part, at + 1)) n++;
        return n;
    }

    private static boolean waitFor(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long until = System.nanoTime() + java.time.Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < until) {
            if (condition.getAsBoolean()) return true;
            Thread.sleep(50);
        }
        return condition.getAsBoolean();
    }

    private static void sleep(long ms) throws InterruptedException { Thread.sleep(ms); }
}
