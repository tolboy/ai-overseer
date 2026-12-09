package dev.oseer.dashboard;

import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.io.ByteArrayOutputStream;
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
        stream(check);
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
        check.that("state is built only on start, a change, or a job update (not per tick)", stateCalls.get() <= 3);
        check.eq("SSE fields never carry a raw newline", "event: x\ndata: a\ndata: b\n\n", DashboardEvents.event("x", "a\nb"));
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
