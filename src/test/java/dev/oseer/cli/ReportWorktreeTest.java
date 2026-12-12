package dev.oseer.cli;

import dev.oseer.process.ProcessRunner;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/** `oseer report <run>` from the project root finds a run that lives in one of its worktrees. */
public final class ReportWorktreeTest implements Suite {
    public String name() { return "report-worktree"; }

    public void run(Check check) throws Exception {
        Path base = Files.createTempDirectory("oseer-report-worktree-");
        Path root = Files.createDirectories(base.resolve("project"));
        ProcessRunner git = new ProcessRunner();
        Duration t = Duration.ofSeconds(30);
        check.that("git init", git.run(List.of("git", "init", "-q"), root, t).ok());
        Files.writeString(root.resolve("a.txt"), "a\n");
        git.run(List.of("git", "add", "a.txt"), root, t);
        check.that("commit", git.run(List.of("git", "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-qm", "a"), root, t).ok());
        Path worktree = base.resolve("checkout");
        check.that("worktree", git.run(List.of("git", "worktree", "add", "-q", "--detach", worktree.toString()), root, t).ok());
        Files.createDirectories(worktree.resolve(".oseer/runs/run-in-worktree"));
        Files.createDirectories(root.resolve(".oseer/runs/run-at-root"));

        check.eq("a run at the root stays at the root", root, InspectionCommands.runHome(root, "run-at-root"));
        check.eq("a run in a worktree is found there",
                worktree.toRealPath(), InspectionCommands.runHome(root, "run-in-worktree").toRealPath());
        check.eq("an unknown run keeps the root, so the error names it", root,
                InspectionCommands.runHome(root, "run-nowhere"));
        check.eq("a path-like id is not searched", root, InspectionCommands.runHome(root, "../checkout"));
    }
}
