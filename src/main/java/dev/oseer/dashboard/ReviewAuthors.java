package dev.oseer.dashboard;

import dev.oseer.config.Profile;
import dev.oseer.json.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Who wrote the changes a review run is about to read, found instead of asked.
 *
 * <p>A review's {@code prior_writers} keep every reviewer off the authors' vendor. The board
 * asked a person to tick them, and a wrong tick was silent: mark Gemini for code Claude wrote
 * and a Claude reviewer could judge its own work. The record already says who wrote it:
 * Overseer's runs in this checkout name their writers ({@code writer_vendors} in
 * task-run.json), and agents sign their commits ({@code Co-Authored-By: Claude ...}). Nothing
 * found means a person wrote it.
 */
final class ReviewAuthors {
    private ReviewAuthors() {}

    record Found(List<String> authors, List<String> evidence) {}

    static Found detect(Path project, String base) {
        Set<String> authors = new LinkedHashSet<>();
        List<String> evidence = new ArrayList<>();
        fromRuns(project, authors, evidence);
        fromCommits(project, base, authors, evidence);
        if (authors.isEmpty()) {
            authors.add("human");
            evidence.add("no Overseer run or agent commit trailer on this branch");
        }
        return new Found(List.copyOf(authors), List.copyOf(evidence));
    }

    /** An independence vendor, or a name an agent signs with, as one of the board's authors. */
    static String author(String raw) {
        if (raw == null) return null;
        String text = raw.toLowerCase(Locale.ROOT);
        if (text.contains("claude") || text.contains("anthropic")) return "claude";
        if (text.contains("codex") || text.contains("openai") || text.contains("gpt")) return "codex";
        if (text.contains("gemini") || text.contains("google") || text.contains("antigravity")) return "google";
        if (text.contains("grok") || text.contains("x-ai") || text.contains("xai")) return "grok";
        if (text.contains("deepseek")) return "deepseek";
        String canonical = Profile.canonicalVendor(text.strip());
        return canonical == null || canonical.isBlank() ? null : "other";
    }

    private static void fromRuns(Path project, Set<String> authors, List<String> evidence) {
        Path runs = project.resolve(".oseer").resolve("runs");
        if (!Files.isDirectory(runs, LinkOption.NOFOLLOW_LINKS)) return;
        try (var entries = Files.list(runs)) {
            for (Path run : entries.filter(p -> !p.getFileName().toString().contains("--")).toList()) {
                Path summary = run.resolve("task-run.json");
                if (!Files.isRegularFile(summary, LinkOption.NOFOLLOW_LINKS) || Files.size(summary) > 4_000_000) continue;
                Map<String, Object> data = Json.parseObject(Files.readString(summary, StandardCharsets.UTF_8));
                if (!(data.get("writer_vendors") instanceof List<?> vendors)) continue;
                for (Object vendor : vendors) {
                    String name = author(String.valueOf(vendor));
                    if (name != null && authors.add(name)) {
                        evidence.add(name + " wrote in Overseer run " + run.getFileName());
                    }
                }
            }
        } catch (IOException | RuntimeException unreadable) {
            // An unreadable run record is not evidence of a writer.
        }
    }

    private static void fromCommits(Path project, String base, Set<String> authors, List<String> evidence) {
        if (base == null || base.isBlank() || !dev.oseer.config.RepoPath.isSafeRef(base)) return;
        Process process = null;
        try {
            process = new ProcessBuilder("git", "log", "--format=%B", base + "..HEAD", "--")
                    .directory(project.toFile()).redirectErrorStream(true).start();
            process.getOutputStream().close();
            byte[] out = process.getInputStream().readNBytes(2_000_000);
            if (!process.waitFor(15, TimeUnit.SECONDS) || process.exitValue() != 0) return;
            for (String line : new String(out, StandardCharsets.UTF_8).split("\\R")) {
                String trimmed = line.strip();
                if (!trimmed.regionMatches(true, 0, "Co-Authored-By:", 0, "Co-Authored-By:".length())) continue;
                String name = author(trimmed.substring("Co-Authored-By:".length()));
                if (name != null && !"other".equals(name) && authors.add(name)) {
                    evidence.add(name + " signed a commit on this branch");
                }
            }
        } catch (IOException unavailable) {
            // No git, or not a repository: the run records above are all there is.
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
        }
    }
}
