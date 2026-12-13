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
import java.util.Set;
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
 * its immediate children), the runs directory of each linked git worktree (where the
 * dashboard's Build runs live; found again every few seconds, so a new worktree joins), and
 * the user home with its profiles and connections. Deeper files
 * (attempt logs) are not watched; detail views keep a slow safety refresh for them. When the
 * platform has no watch service, or a root does not exist yet, {@link #live()} is false and
 * callers fall back to a short cache age. Missing roots are retried every few seconds.
 */
final class DashboardWatch implements AutoCloseable {
    private static final OseerLog LOG = OseerLog.of(DashboardWatch.class);
    /** inotify's default per-user limit is 8192 watches; stay far below it. */
    static final int MAX_DIRECTORIES = 1500;
    /** Tests lower this so a tree can be only partly registered. Production leaves it at the cap. */
    static int directoryLimit = MAX_DIRECTORIES;

    private record Root(Path path, int depth) {}

    private final List<Root> roots;
    private final AtomicLong version = new AtomicLong();
    private final Map<WatchKey, Integer> depthLeft = new ConcurrentHashMap<>();
    private final Map<Path, WatchKey> registered = new ConcurrentHashMap<>();
    /** Roots whose whole tree is registered. A partial walk is retried, not treated as done. */
    private final Set<Path> completeRoots = ConcurrentHashMap.newKeySet();
    private final WatchService service;
    private final Thread thread;
    private volatile boolean closed;
    private volatile boolean complete;
    /** The project whose linked worktrees are watched too; null when there is none. */
    private final Path project;
    private long worktreesCheckedAt;
    static final long WORKTREE_RESCAN_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(5);

    DashboardWatch(Path project, Path home) {
        this.project = project == null ? null : project.toAbsolutePath().normalize();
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
        registerWorktrees();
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
                // home/connections is optional: UserSetup does not create it, and a missing
                // one must not keep live() false forever.
                if (!optionalRoot(root.path())) all = false;
                completeRoots.remove(root.path());
                continue;
            }
            if (completeRoots.contains(root.path())) continue;
            if (!registerTree(root.path(), root.depth())) {
                all = false;
                completeRoots.remove(root.path());
            } else {
                completeRoots.add(root.path());
                version.incrementAndGet();
            }
        }
        complete = all;
    }

    /**
     * Watch each linked worktree's runs directory. A worktree, or its runs directory, that does
     * not exist yet is not a gap in coverage the way a missing project root is: it does not hold
     * {@link #live()} false, and the next rescan picks it up.
     */
    private void registerWorktrees() {
        worktreesCheckedAt = System.nanoTime();
        if (project == null) return;
        for (Path root : DashboardState.worktreeRoots(project)) {
            if (root.equals(project)) continue;
            Path runs = root.resolve(".oseer").resolve("runs");
            if (completeRoots.contains(runs) || !Files.isDirectory(runs, LinkOption.NOFOLLOW_LINKS)) continue;
            if (registerTree(runs, 2)) {
                completeRoots.add(runs);
                version.incrementAndGet();
            }
        }
    }

    private static boolean optionalRoot(Path path) {
        Path name = path.getFileName();
        return name != null && "connections".equals(name.toString());
    }

    /**
     * Register {@code directory} and, when {@code depth} allows, its children. Already
     * registered directories are not registered again; missing children are still walked,
     * so a root that only partly fit last time can finish on the retry.
     */
    private boolean registerTree(Path directory, int depth) {
        if (!registered.containsKey(directory)) {
            if (registered.size() >= directoryLimit) return false;
            try {
                WatchKey key = directory.register(service, StandardWatchEventKinds.ENTRY_CREATE,
                        StandardWatchEventKinds.ENTRY_DELETE, StandardWatchEventKinds.ENTRY_MODIFY);
                registered.put(directory, key);
                depthLeft.put(key, depth);
            } catch (IOException | ClosedWatchServiceException failed) {
                return false;
            }
        }
        if (depth <= 0) return true;
        boolean all = true;
        try (Stream<Path> children = Files.list(directory)) {
            for (Path child : (Iterable<Path>) children::iterator) {
                if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)
                        && !registerTree(child, depth - 1)) {
                    all = false;
                }
            }
        } catch (IOException failed) {
            return false;
        }
        return all;
    }

    /** A failed key belongs to a root that must be walked again, including its ancestors. */
    private void forgetComplete(Path directory) {
        Path normalized = directory.toAbsolutePath().normalize();
        completeRoots.removeIf(root -> normalized.startsWith(root));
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
            if (System.nanoTime() - worktreesCheckedAt >= WORKTREE_RESCAN_NANOS) registerWorktrees();
            if (key == null) continue;
            Path directory = (Path) key.watchable();
            int depth = depthLeft.getOrDefault(key, 0);
            boolean overflow = false;
            for (var event : key.pollEvents()) {
                if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
                    overflow = true;
                    continue;
                }
                if (event.kind() == StandardWatchEventKinds.ENTRY_CREATE && depth > 0
                        && event.context() instanceof Path name) {
                    Path child = directory.resolve(name);
                    if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)
                            && !registerTree(child, depth - 1)) {
                        complete = false;
                        forgetComplete(directory);
                    }
                }
            }
            if (overflow) {
                // The queue lost events. Rewalk on the next pass, but keep the keys already held.
                complete = false;
                completeRoots.clear();
            }
            version.incrementAndGet();
            if (!key.reset()) {
                depthLeft.remove(key);
                registered.values().remove(key);
                forgetComplete(directory);
                complete = false;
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
