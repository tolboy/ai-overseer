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

    /**
     * {@code unknown} names records that say someone wrote part of this tree without proving
     * who: a run on the same base whose tree has moved since, or one whose writer is a wrapper
     * label. The board asks the person instead of calling such a candidate independent.
     */
    record Found(List<String> authors, List<String> evidence, List<String> unknown) {
        Found(List<String> authors, List<String> evidence) {
            this(authors, evidence, List.of());
        }
    }

    static Found detect(Path project, String base) {
        Set<String> authors = new LinkedHashSet<>();
        List<String> evidence = new ArrayList<>();
        List<String> unknown = new ArrayList<>();
        fromRuns(project, base, authors, evidence, unknown);
        fromCommits(project, base, authors, evidence, unknown);
        if (authors.isEmpty() && unknown.isEmpty()) {
            authors.add("human");
            evidence.add("no Overseer run or agent commit trailer on this branch");
        }
        return new Found(List.copyOf(authors), List.copyOf(evidence), List.copyOf(unknown));
    }

    /** The developer a commit trailer names, or {@code null} when it names none this board knows. */
    static String author(String raw) {
        if (raw == null) return null;
        String text = raw.toLowerCase(Locale.ROOT);
        if (text.contains("claude") || text.contains("anthropic")) return "claude";
        if (text.contains("codex") || text.contains("openai") || text.contains("gpt")) return "codex";
        if (text.contains("gemini") || text.contains("google") || text.contains("antigravity")) return "google";
        if (text.contains("grok") || text.contains("x-ai") || text.contains("xai")) return "grok";
        if (text.contains("deepseek")) return "deepseek";
        if (text.contains("qwen")) return "qwen";
        if (text.contains("mistral")) return "mistral";
        if (text.contains("zhipu") || text.contains("glm") || text.contains("z.ai")) return "zhipu";
        if (text.contains("kimi") || text.contains("moonshot")) return "moonshot";
        return null;
    }

    /**
     * The writers Overseer recorded for this very candidate. A run counts only when it worked
     * from the same base and its tree is the one about to be reviewed: a Build on another
     * branch, or on a tree that has moved since, says nothing about who wrote this one. Its
     * vendors are kept as the developer ids the run recorded, so Qwen stays Qwen rather than
     * an "other" no reviewer can be compared with.
     */
    private static void fromRuns(Path project, String base, Set<String> authors, List<String> evidence,
                                 List<String> unknown) {
        Path runs = project.resolve(".oseer").resolve("runs");
        if (!Files.isDirectory(runs, LinkOption.NOFOLLOW_LINKS)) return;
        String mergeBase;
        String current;
        try {
            var git = new dev.oseer.git.GitRepository(project, new dev.oseer.process.ProcessRunner());
            mergeBase = base == null || base.isBlank() ? null : git.mergeBase(base);
            current = mergeBase == null ? null : git.sourceFingerprint(mergeBase);
        } catch (IOException unavailable) {
            mergeBase = null;
            current = null;
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
            return;
        }
        List<Path> records;
        try (var entries = Files.list(runs)) {
            records = entries.filter(p -> !p.getFileName().toString().contains("--")).sorted().toList();
        } catch (IOException unreadable) {
            return;
        }
        for (Path run : records) {
            Map<String, Object> data;
            try {
                Path summary = run.resolve("task-run.json");
                if (!Files.isRegularFile(summary, LinkOption.NOFOLLOW_LINKS) || Files.size(summary) > 4_000_000) continue;
                data = Json.parseObject(Files.readString(summary, StandardCharsets.UTF_8));
            } catch (IOException | RuntimeException unreadable) {
                // One unreadable record hides only itself.
                continue;
            }
            if (Boolean.TRUE.equals(data.get("dry_run"))) continue;
            if (!(data.get("writer_vendors") instanceof List<?> vendors) || vendors.isEmpty()) continue;
            if (mergeBase == null || !mergeBase.equals(data.get("diff_base_commit"))) continue;
            String name = run.getFileName().toString();
            if (current == null || !fingerprints(data).contains(current)) {
                unknown.add("run " + name + " wrote on this base, but the tree has changed since");
                continue;
            }
            for (Object vendor : vendors) {
                String developer = Profile.canonicalVendor(String.valueOf(vendor).strip().toLowerCase(Locale.ROOT));
                if (dev.oseer.config.ModelDeveloper.isUnprovenDeveloper(developer)) {
                    unknown.add("run " + name + " recorded a writer whose developer is not proven (" + vendor + ")");
                } else if (authors.add(developer)) {
                    evidence.add(developer + " wrote in Overseer run " + name);
                }
            }
        }
    }

    private static Set<String> fingerprints(Map<String, Object> summary) {
        Set<String> seen = new LinkedHashSet<>();
        if (summary.get("candidate_fingerprint") instanceof String top) seen.add(top);
        if (summary.get("steps") instanceof List<?> steps) {
            for (Object step : steps) {
                if (step instanceof Map<?, ?> row && row.get("candidate_fingerprint") instanceof String text) seen.add(text);
            }
        }
        return seen;
    }

    /**
     * Agent trailers on the commits since {@code base}. The whole log is read: a buffer that
     * filled used to be parsed as the complete history, and a git error fell through to
     * "a person wrote it". Either now leaves the author unknown, and the board asks.
     */
    private static void fromCommits(Path project, String base, Set<String> authors, List<String> evidence,
                                    List<String> unknown) {
        if (base == null || base.isBlank() || !dev.oseer.config.RepoPath.isSafeRef(base)) return;
        Process process = null;
        try {
            process = new ProcessBuilder("git", "log", "--format=%B", base + "..HEAD", "--")
                    .directory(project.toFile()).redirectErrorStream(true).start();
            process.getOutputStream().close();
            Set<String> signed = new LinkedHashSet<>();
            try (var reader = new java.io.BufferedReader(new java.io.InputStreamReader(
                    process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String trimmed = line.strip();
                    if (!trimmed.regionMatches(true, 0, "Co-Authored-By:", 0, "Co-Authored-By:".length())) continue;
                    String name = author(trimmed.substring("Co-Authored-By:".length()));
                    if (name != null) signed.add(name);
                }
            }
            if (!process.waitFor(15, TimeUnit.SECONDS) || process.exitValue() != 0) {
                unknown.add("git log " + base + "..HEAD failed, so the commits' authors are not known");
                return;
            }
            for (String name : signed) {
                if (authors.add(name)) evidence.add(name + " signed a commit on this branch");
            }
        } catch (IOException unavailable) {
            unknown.add("git could not be run here, so the commits' authors are not known");
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
        }
    }
}
