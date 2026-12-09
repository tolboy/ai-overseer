package dev.oseer.dashboard;

import dev.oseer.core.OseerLog;

import java.io.IOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * A version number that moves when anything the dashboard shows may have changed on disk.
 *
 * Before this, every open page rebuilt the run list from every run directory every two
 * seconds. Now the snapshot is rebuilt when this number moves (or a cache ages out), and the
 * event stream tells the page when to fetch details.
 *
 * Watched: the project's runs and tasks directories, two levels deep (a run's own files and
 * its immediate children), and the user home with its profiles and connections. Deeper files
 * (attempt logs) are not watched; detail views keep a slow safety refresh for them. When the
 * platform has no watch service, or a root does not exist yet, {@link #live()} is false and
 * callers fall back to a short cache age. Missing roots are retried every few seconds.
 */
final class DashboardWatch implements AutoCloseable {
    private static final OseerLog LOG = OseerLog.of(DashboardWatch.class);
    /** inotify's default per-user limit is 8192 watches; stay far below it. */
    static final int MAX_DIRECTORIES = 1500;

    private record Root(Path path, int depth) {}

    private final List<Root> roots;
    private final AtomicLong version = new AtomicLong();
    private final Map<WatchKey, Integer> depthLeft = new ConcurrentHashMap<>();
    private final Map<Path, WatchKey> registered = new ConcurrentHashMap<>();
    private final WatchService service;
    private final Thread thread;
    private volatile boolean closed;
    private volatile boolean complete;

    DashboardWatch(Path project, Path home) {
        List<Root> wanted = new ArrayList<>();
        if (project != null) {
            Path base = project.toAbsolutePath().normalize().resolve(".oseer");
            wanted.add(new Root(base.resolve("runs"), 2));
            wanted.add(new Root(base.resolve("tasks"), 1));
        }
        if (home != null) {
            Path user = home.toAbsolutePath().normalize();
            wanted.add(new Root(user, 0));
            wanted.add(new Root(user.resolve("profiles"), 0));
            wanted.add(new Root(user.resolve("connections"), 0));
        }
        this.roots = List.copyOf(wanted);
        WatchService made;
        try {
            made = FileSystems.getDefault().newWatchService();
        } catch (IOException | UnsupportedOperationException unavailable) {
            LOG.debug("Dashboard file watcher unavailable", unavailable);
            made = null;
        }
        this.service = made;
        if (service == null) {
            this.thread = null;
            return;
        }
        registerRoots();
        this.thread = Thread.ofPlatform().daemon().name("oseer-dashboard-watch").unstarted(this::loop);
        this.thread.start();
    }

    /** Moves whenever a watched directory saw a change (or a root appeared). */
    long version() { return version.get(); }

    /** True when every root is watched, so an unchanged {@link #version()} means unchanged files. */
    boolean live() { return service != null && complete && !closed; }

    /** For changes this process made itself, so a page sees them without waiting on the OS. */
    void touch() { version.incrementAndGet(); }

    private void registerRoots() {
        boolean all = true;
        for (Root root : roots) {
            if (!Files.isDirectory(root.path(), LinkOption.NOFOLLOW_LINKS)) {
                all = false;
                continue;
            }
            if (!registered.containsKey(root.path())) {
                if (!registerTree(root.path(), root.depth())) all = false;
                version.incrementAndGet();
            }
        }
        complete = all;
    }

    private boolean registerTree(Path directory, int depth) {
        if (registered.size() >= MAX_DIRECTORIES) return false;
        try {
            WatchKey key = directory.register(service, StandardWatchEventKinds.ENTRY_CREATE,
                    StandardWatchEventKinds.ENTRY_DELETE, StandardWatchEventKinds.ENTRY_MODIFY);
            registered.put(directory, key);
            depthLeft.put(key, depth);
        } catch (IOException | ClosedWatchServiceException failed) {
            return false;
        }
        if (depth <= 0) return true;
        boolean all = true;
        try (Stream<Path> children = Files.list(directory)) {
            for (Path child : (Iterable<Path>) children::iterator) {
                if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS) && !registered.containsKey(child)) {
                    if (!registerTree(child, depth - 1)) all = false;
                }
            }
        } catch (IOException failed) {
            return false;
        }
        return all;
    }

    private void loop() {
        while (!closed) {
            WatchKey key;
            try {
                key = service.poll(3, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException | ClosedWatchServiceException stop) {
                return;
            }
            if (!complete) registerRoots();
            if (key == null) continue;
            Path directory = (Path) key.watchable();
            int depth = depthLeft.getOrDefault(key, 0);
            for (var event : key.pollEvents()) {
                if (event.kind() == StandardWatchEventKinds.ENTRY_CREATE && depth > 0
                        && event.context() instanceof Path name) {
                    Path child = directory.resolve(name);
                    if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) registerTree(child, depth - 1);
                }
            }
            version.incrementAndGet();
            if (!key.reset()) {
                depthLeft.remove(key);
                registered.values().remove(key);
                if (roots.stream().anyMatch(root -> root.path().equals(directory))) complete = false;
            }
        }
    }

    @Override
    public void close() {
        closed = true;
        if (service != null) {
            try {
                service.close();
            } catch (IOException ignored) {
                // Closing a watch service only releases OS handles.
            }
        }
        if (thread != null) thread.interrupt();
    }
}
