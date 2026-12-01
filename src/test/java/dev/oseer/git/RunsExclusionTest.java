package dev.oseer.git;

import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** #42: run evidence is excluded from repository-wide tools, once, in every worktree. */
public final class RunsExclusionTest implements Suite {
    @Override public String name() { return "runs-exclusion"; }

    @Override public void run(Check check) throws Exception {
        Path sandbox = Files.createTempDirectory("oseer-runs-exclusion-").toRealPath();
        Path repo = sandbox.resolve("repo");
        Files.createDirectories(repo);
        git(repo, "init", "-q");
        git(repo, "config", "user.email", "t@example.invalid");
        git(repo, "config", "user.name", "t");
        Files.writeString(repo.resolve("README.md"), "hi\n");
        git(repo, "add", "README.md");
        git(repo, "commit", "-q", "-m", "init");

        check.eq("no Git directory, nothing written", null, RunsExclusion.ensure(sandbox));
        Path exclude = RunsExclusion.ensure(repo);
        check.eq("the repository's own exclude file", repo.resolve(".git/info/exclude"), exclude);
        check.contains("holds the runs directory", Files.readString(exclude), RunsExclusion.LINE);
        RunsExclusion.ensure(repo);
        check.eq("added once however many runs start", 1L, Files.readAllLines(exclude).stream()
                .filter(RunsExclusion.LINE::equals).count());
        check.eq("batch reports are excluded once too", 1L, Files.readAllLines(exclude).stream()
                .filter(RunsExclusion.BATCHES_LINE::equals).count());
        Files.createDirectories(repo.resolve(".oseer/batches/b-1"));
        Files.writeString(repo.resolve(".oseer/batches/b-1/batch.json"), "{}");

        Files.createDirectories(repo.resolve(".oseer/runs/run-1"));
        Files.writeString(repo.resolve(".oseer/runs/run-1/task-run.json"), "{}");
        check.eq("git status no longer lists run evidence", "", git(repo, "status", "--porcelain").strip());

        Files.createDirectories(repo.resolve(".oseer"));
        Files.writeString(repo.resolve(".oseer/config.yaml"), "version: 1\n");
        var pinned = dev.oseer.config.OverseerTree.snapshot(repo);
        Files.writeString(repo.resolve(".oseer/batches/b-1/batch.json"), "{\"entries\":[]}");
        Files.writeString(repo.resolve(".oseer/batches/b-1/1.log"), "child stderr\n");
        check.eq("a live batch report is not a contract change (blocker 1)", List.of(),
                dev.oseer.config.OverseerTree.changedSince(repo, pinned));
        Files.delete(repo.resolve(".oseer/config.yaml"));

        Path linked = sandbox.resolve("linked");
        git(repo, "worktree", "add", "-q", "-b", "side", linked.toString());
        check.eq("a linked worktree shares the common exclude file", exclude.normalize(),
                RunsExclusion.ensure(linked).normalize());
        Files.createDirectories(linked.resolve(".oseer/runs/run-2"));
        Files.writeString(linked.resolve(".oseer/runs/run-2/run.json"), "{}");
        check.eq("and its evidence is hidden too", "", git(linked, "status", "--porcelain").strip());

        // A project in a subdirectory of its repository (review minor 11).
        Path mono = sandbox.resolve("mono");
        Files.createDirectories(mono.resolve("apps/web"));
        git(mono, "init", "-q");
        RunsExclusion.ensure(mono.resolve("apps/web"));
        String monoExclude = Files.readString(mono.resolve(".git/info/exclude"));
        check.contains("a nested project gets its own anchored line", monoExclude, "/apps/web/.oseer/runs/");
        Files.createDirectories(mono.resolve("apps/web/.oseer/runs/r1"));
        Files.writeString(mono.resolve("apps/web/.oseer/runs/r1/run.json"), "{}");
        check.eq("and its evidence is hidden", "", git(mono, "status", "--porcelain").strip());

        if (!dev.oseer.core.Platform.isWindows()) {
            Path linkedExclude = sandbox.resolve("linked-exclude");
            Files.createDirectories(linkedExclude.resolve(".git/info"));
            Path target = sandbox.resolve("shared-exclude");
            Files.writeString(target, "# shared\n");
            Files.createSymbolicLink(linkedExclude.resolve(".git/info/exclude"), target);
            check.eq("a symlinked exclude file is left alone", null, RunsExclusion.ensure(linkedExclude));
            check.eq("and nothing is written through it", "# shared\n", Files.readString(target));
        }

        Path other = sandbox.resolve("other");
        Files.createDirectories(other.resolve(".git/info"));
        Files.writeString(other.resolve(".git/info/exclude"), "# mine\n.oseer/\n");
        RunsExclusion.ensure(other);
        check.eq("a broader existing entry is respected", "# mine\n.oseer/\n",
                Files.readString(other.resolve(".git/info/exclude"), StandardCharsets.UTF_8));
    }

    private static String git(Path cwd, String... args) throws Exception {
        List<String> command = new java.util.ArrayList<>(List.of("git", "-c", "safe.directory=*"));
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).directory(cwd.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (process.waitFor() != 0) throw new IllegalStateException("git " + String.join(" ", args) + ": " + output);
        return output;
    }
}
