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

    private RunsExclusion() {}

    /** @return the exclude file now holding the line, or null when there is no Git directory */
    public static Path ensure(Path checkout) {
        try {
            Path common = commonGitDirectory(checkout.toAbsolutePath().normalize());
            if (common == null) return null;
            Path exclude = common.resolve("info").resolve("exclude");
            String current = Files.isRegularFile(exclude, LinkOption.NOFOLLOW_LINKS)
                    ? Files.readString(exclude, StandardCharsets.UTF_8) : "";
            for (String line : current.split("\\R")) {
                String trimmed = line.strip();
                if (trimmed.equals(LINE) || trimmed.equals(".oseer/runs/") || trimmed.equals("/.oseer/runs")
                        || trimmed.equals(".oseer/runs") || trimmed.equals(".oseer/") || trimmed.equals("/.oseer/")) {
                    return exclude;
                }
            }
            Files.createDirectories(exclude.getParent());
            String prefix = current.isEmpty() || current.endsWith("\n") ? "" : System.lineSeparator();
            Files.writeString(exclude, prefix + "# AI Overseer run evidence (not product code)"
                            + System.lineSeparator() + LINE + System.lineSeparator(),
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            return exclude;
        } catch (IOException | RuntimeException unwritable) {
            return null;
        }
    }

    /**
     * The common Git directory for a checkout, read from disk rather than asked of Git: a
     * {@code .git} directory is its own; a linked worktree's {@code .git} file points at
     * {@code <common>/worktrees/<name>}, whose {@code commondir} names the shared one.
     */
    static Path commonGitDirectory(Path checkout) throws IOException {
        for (Path candidate = checkout; candidate != null; candidate = candidate.getParent()) {
            Path dotGit = candidate.resolve(".git");
            if (Files.isDirectory(dotGit, LinkOption.NOFOLLOW_LINKS)) return dotGit;
            if (Files.isRegularFile(dotGit, LinkOption.NOFOLLOW_LINKS)) {
                List<String> lines = Files.readAllLines(dotGit, StandardCharsets.UTF_8);
                String pointer = lines.isEmpty() ? "" : lines.get(0).strip();
                if (!pointer.startsWith("gitdir:")) return null;
                Path gitdir = Path.of(pointer.substring("gitdir:".length()).strip());
                if (!gitdir.isAbsolute()) gitdir = candidate.resolve(gitdir).normalize();
                Path commondir = gitdir.resolve("commondir");
                if (!Files.isRegularFile(commondir, LinkOption.NOFOLLOW_LINKS)) return gitdir;
                Path common = Path.of(Files.readString(commondir, StandardCharsets.UTF_8).strip());
                return (common.isAbsolute() ? common : gitdir.resolve(common)).normalize();
            }
        }
        return null;
    }
}
