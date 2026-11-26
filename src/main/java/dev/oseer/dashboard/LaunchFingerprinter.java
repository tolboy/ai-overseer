package dev.oseer.dashboard;

import dev.oseer.core.OseerLog;
import dev.oseer.core.Preconditions;
import dev.oseer.process.ProcessRunner;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Validates git repository roots, inspects task contracts, and hashes preview inputs
 * (HEAD, argv, rotation state, continuation files, and YAML config) for {@link RunLauncher}.
 */
final class LaunchFingerprinter {

    private static final OseerLog LOG = OseerLog.of(LaunchFingerprinter.class);

    private LaunchFingerprinter() {}

    static Map<String, Object> inspect(Path project, Path defaultProject, boolean busy) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("ok", true);
        view.put("project", project.toString());
        view.put("branch", git(project, "rev-parse", "--abbrev-ref", "HEAD"));
        view.put("head", git(project, "rev-parse", "--short", "HEAD"));
        String status = git(project, "status", "--porcelain", "--untracked-files=no");
        view.put("dirty_files", status == null || status.isBlank() ? 0 : status.split("\n").length);
        view.put("project_config", Files.isRegularFile(project.resolve(".oseer/project.yaml")));
        view.put("tasks", tasks(project));
        view.put("busy", busy);
        view.put("default", project.equals(defaultProject));
        return view;
    }

    static List<String> tasks(Path project) {
        Path dir = project.resolve(".oseer/tasks");
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(Files::isRegularFile)
                    .map(p -> p.getFileName().toString())
                    .filter(n -> n.endsWith(".yaml"))
                    .map(n -> n.substring(0, n.length() - 5))
                    .filter(n -> RunLauncher.NAME.matcher(n).matches())
                    .sorted()
                    .toList();
        } catch (IOException unreadable) {
            LOG.debug("Failed to list task files in " + dir, unreadable);
            return List.of();
        }
    }

    static Path project(Object raw, Path defaultProject) throws RunLauncher.Refused {
        String text = raw instanceof String s ? s.trim() : "";
        if (text.isEmpty() && defaultProject != null) text = defaultProject.toString();
        if (text.isEmpty() || text.length() > 1000 || text.contains("\0")) {
            throw new RunLauncher.Refused(400, "project_invalid", "name the project directory");
        }
        Path path;
        try {
            path = Path.of(text);
        } catch (InvalidPathException invalid) {
            throw new RunLauncher.Refused(400, "project_invalid", "name a valid project directory");
        }
        if (!path.isAbsolute()) {
            throw new RunLauncher.Refused(400, "project_not_absolute", "the project directory must be an absolute path");
        }
        if (!Files.isDirectory(path)) {
            throw new RunLauncher.Refused(400, "project_missing", "no such directory: " + path);
        }
        Path real;
        try {
            real = path.toRealPath();
        } catch (IOException e) {
            throw new RunLauncher.Refused(400, "project_missing", "no such directory: " + path);
        }
        String top = git(real, "rev-parse", "--show-toplevel");
        if (top == null) {
            for (Path parent = real.getParent(); parent != null; parent = parent.getParent()) {
                if (!Files.exists(parent.resolve(".git"))) continue;
                String enclosing = git(parent, "rev-parse", "--show-toplevel");
                if (enclosing == null) break;
                try {
                    Path topPath = Path.of(enclosing).toRealPath();
                    if (real.startsWith(topPath)) {
                        throw new RunLauncher.Refused(400, "project_not_repo_root", topPath.toString());
                    }
                } catch (IOException ignored) {
                    LOG.debug("Unable to resolve enclosing repo root " + enclosing, ignored);
                }
                break;
            }
            throw new RunLauncher.Refused(400, "project_not_git", "not a git repository: " + real);
        }
        try {
            Path topPath = Path.of(top).toRealPath();
            if (!topPath.equals(real)) {
                boolean internal = false;
                for (Path part : topPath.relativize(real)) {
                    if (".oseer".equals(part.toString())) internal = true;
                }
                throw new RunLauncher.Refused(400,
                        internal ? "project_inside_oseer" : "project_not_repo_root",
                        topPath.toString());
            }
        } catch (IOException e) {
            throw new RunLauncher.Refused(400, "project_not_git", "not a git repository: " + real);
        }
        return real;
    }

    static Map<Path, RunLauncher.PreviewInputs> previewInputs(Path home, Path project, List<String> argv,
                                                              Path goal, String task, boolean isolated) {
        Set<Path> candidates = new LinkedHashSet<>(List.of(project));
        if (isolated) {
            String listed = git(project, "worktree", "list", "--porcelain", "-z");
            if (listed != null) {
                for (String field : listed.split("\0")) {
                    if (!field.startsWith("worktree ")) continue;
                    Path candidate = LaunchJobStore.reportedWorktree(field.substring("worktree ".length()));
                    if (candidate != null) candidates.add(candidate);
                }
            }
        }
        Map<Path, RunLauncher.PreviewInputs> inputs = new LinkedHashMap<>();
        for (Path candidate : candidates) {
            Set<Path> draft = new LinkedHashSet<>();
            if (task != null) {
                for (Path root : List.of(project, candidate)) {
                    for (Path file : List.of(root.resolve(".oseer/project.yaml"),
                            root.resolve(".oseer/tasks").resolve(task + ".yaml"))) {
                        if (!Files.exists(file)) draft.add(file);
                    }
                }
            }
            inputs.put(candidate, new RunLauncher.PreviewInputs(
                    fingerprint(home, project, candidate, argv, goal, draft), draft));
        }
        return inputs;
    }

    static boolean inputsChanged(Path home, Map<Path, RunLauncher.PreviewInputs> before,
                                 Path project, Path worktree, List<String> argv, Path goal) {
        RunLauncher.PreviewInputs inputs = before.get(worktree);
        return inputs != null && !inputs.fingerprint().equals(
                fingerprint(home, project, worktree, argv, goal, inputs.draftFiles()));
    }

    static String fingerprint(Path home, Path project, Path worktree, List<String> argv,
                              Path goal, Set<Path> ignored) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(String.join("\0", argv).getBytes(StandardCharsets.UTF_8));
            List<Path> files = new ArrayList<>();
            List<Path> roots = project.equals(worktree) ? List.of(project) : List.of(project, worktree);
            if (goal != null) files.add(goal);
            for (Path root : roots) {
                digest.update(String.valueOf(git(root, "rev-parse", "HEAD")).getBytes(StandardCharsets.UTF_8));
                Path rotation = root.resolve(".oseer/runs/rotation.json");
                if (Files.isRegularFile(rotation)) files.add(rotation);
                int from = argv.indexOf("--continue");
                if (from != -1) {
                    Path prior = root.resolve(".oseer/runs").resolve(argv.get(from + 1));
                    for (String name : List.of("decision.json", "task-run.json")) {
                        if (Files.isRegularFile(prior.resolve(name))) files.add(prior.resolve(name));
                    }
                }
            }
            List<Path> configRoots = new ArrayList<>(List.of(home));
            for (Path root : roots) configRoots.add(root.resolve(".oseer"));
            for (Path root : configRoots) {
                if (!Files.isDirectory(root)) continue;
                try (Stream<Path> walk = Files.walk(root, 2)) {
                    walk.filter(Files::isRegularFile)
                            .filter(p -> p.toString().endsWith(".yaml") && !ignored.contains(p))
                            .sorted()
                            .forEach(files::add);
                }
            }
            for (Path file : files) {
                digest.update(file.toString().getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                try (var input = new DigestInputStream(Files.newInputStream(file), digest)) {
                    input.transferTo(OutputStream.nullOutputStream());
                }
                digest.update((byte) 0);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (Exception unreadable) {
            LOG.debug("Preview fingerprint computation failed", unreadable);
            return "unreadable-" + System.nanoTime();
        }
    }

    static String git(Path dir, String... args) {
        List<String> argv = new ArrayList<>(List.of("git", "-C", dir.toString()));
        argv.addAll(List.of(args));
        try {
            ProcessRunner.Result result = new ProcessRunner().run(argv, dir, Duration.ofSeconds(20));
            return result.ok() ? result.stdout().strip() : null;
        } catch (IOException | InterruptedException failure) {
            Preconditions.restoreInterrupt(failure);
            LOG.debug("git invocation failed in " + dir, failure);
            return null;
        }
    }
}
