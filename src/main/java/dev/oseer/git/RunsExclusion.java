package dev.oseer.git;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

/**
 * Keeps a project's run evidence out of its own tooling (#42).
 *
 * <p>Run evidence lives in {@code .oseer/runs/} inside the product tree, so repository-wide
 * tools — {@code git status}, {@code git ls-files}-driven lint, lint-staged, editors — saw
 * thousands of JSON files that are not the product. The repository's local exclude file
 * ({@code info/exclude} in the common Git directory, shared by every linked worktree) gets
 * one line, {@code /.oseer/runs/}. It is never committed, so the candidate diff a reviewer
 * reads stays the product change and nothing else.</p>
 *
 * <p>Best effort and idempotent: a repository Overseer cannot write to still runs, and the
 * line is added once however many runs start.</p>
 */
public final class RunsExclusion {
    public static final String LINE = "/.oseer/runs/";
    /** Batch reports and logs ({@code oseer batch}) are runtime output too. */
    public static final String BATCHES_LINE = "/.oseer/batches/";

    private RunsExclusion() {}

    /** @return the exclude file now holding the lines, or null when there is no Git directory */
    public static Path ensure(Path checkout) {
        try {
            Path absolute = checkout.toAbsolutePath().normalize();
            Location location = locate(absolute);
            if (location == null) return null;
            Path exclude = location.common().resolve("info").resolve("exclude");
            // Patterns in info/exclude are anchored at the worktree root, so a project
            // living in a subdirectory of its repository needs its own path in them.
            String relative = location.root().relativize(absolute).toString().replace('\\', '/');
            String prefix = relative.isEmpty() ? "" : "/" + relative;
            List<String> wanted = List.of(prefix + LINE, prefix + BATCHES_LINE);
            // Parallel runs in linked worktrees share this one file.
            return dev.oseer.json.JsonFile.underExclusiveLock(exclude, "oseer-exclude.lock", () -> {
                // A symlinked exclude file is somebody's deliberate setup; appending through it
                // would write wherever it points, on every run. Checked under the lock, right
                // before the write.
                if (Files.isSymbolicLink(exclude)) return null;
                String current = Files.isRegularFile(exclude, LinkOption.NOFOLLOW_LINKS)
                        ? Files.readString(exclude, StandardCharsets.UTF_8) : "";
                StringBuilder missing = new StringBuilder();
                for (String line : wanted) {
                    if (!covered(current, line, prefix)) missing.append(line).append(System.lineSeparator());
                }
                if (missing.isEmpty()) return exclude;
                String separator = current.isEmpty() || current.endsWith("\n") ? "" : System.lineSeparator();
                String text = separator + "# AI Overseer run evidence (not product code)"
                        + System.lineSeparator() + missing;
                // NOFOLLOW_LINKS closes the gap between the check above and the open on POSIX
                // (O_NOFOLLOW). Windows is left to the check alone: its open-for-append with
                // that option opens a reparse point itself, which is not what is wanted here.
                if (dev.oseer.core.Platform.isWindows()) {
                    Files.writeString(exclude, text, StandardCharsets.UTF_8,
                            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                } else {
                    Files.writeString(exclude, text, StandardCharsets.UTF_8,
                            StandardOpenOption.CREATE, StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS);
                }
                return exclude;
            });
        } catch (IOException | RuntimeException unwritable) {
            return null;
        }
    }

    /** True when the exclude text already ignores {@code line}'s directory, or all of `.oseer`. */
    private static boolean covered(String current, String line, String prefix) {
        String bare = line.substring(1, line.length() - 1);
        String oseer = prefix.isEmpty() ? ".oseer" : prefix.substring(1) + "/.oseer";
        for (String existing : current.split("\\R")) {
            String trimmed = existing.strip();
            if (trimmed.equals(line) || trimmed.equals(bare + "/") || trimmed.equals("/" + bare)
                    || trimmed.equals(bare) || trimmed.equals(oseer + "/") || trimmed.equals("/" + oseer + "/")) {
                return true;
            }
        }
        return false;
    }

    /** The common Git directory and the root of the worktree that holds {@code checkout}. */
    record Location(Path common, Path root) {}

    /**
     * The common Git directory for a checkout, read from disk rather than asked of Git: a
     * {@code .git} directory is its own; a linked worktree's {@code .git} file points at
     * {@code <common>/worktrees/<name>}, whose {@code commondir} names the shared one.
     */
    static Path commonGitDirectory(Path checkout) throws IOException {
        Location location = locate(checkout);
        return location == null ? null : location.common();
    }

    static Location locate(Path checkout) throws IOException {
        for (Path candidate = checkout; candidate != null; candidate = candidate.getParent()) {
            Path dotGit = candidate.resolve(".git");
            if (Files.isDirectory(dotGit, LinkOption.NOFOLLOW_LINKS)) return new Location(dotGit, candidate);
            if (Files.isRegularFile(dotGit, LinkOption.NOFOLLOW_LINKS)) {
                List<String> lines = Files.readAllLines(dotGit, StandardCharsets.UTF_8);
                String pointer = lines.isEmpty() ? "" : lines.get(0).strip();
                if (!pointer.startsWith("gitdir:")) return null;
                Path gitdir = Path.of(pointer.substring("gitdir:".length()).strip());
                if (!gitdir.isAbsolute()) gitdir = candidate.resolve(gitdir).normalize();
                Path commondir = gitdir.resolve("commondir");
                if (!Files.isRegularFile(commondir, LinkOption.NOFOLLOW_LINKS)) return new Location(gitdir, candidate);
                Path common = Path.of(Files.readString(commondir, StandardCharsets.UTF_8).strip());
                return new Location((common.isAbsolute() ? common : gitdir.resolve(common)).normalize(), candidate);
            }
        }
        return null;
    }
}
