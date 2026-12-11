package dev.oseer;

import dev.oseer.config.ConfigLoader;
import dev.oseer.gate.CheckDiagnostics;
import dev.oseer.gate.GateRunner;
import dev.oseer.git.GitRepository;
import dev.oseer.json.Json;
import dev.oseer.ledger.RunReport;
import dev.oseer.process.ProcessRunner;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class RuntimeTest implements Suite {
    @Override public String name() { return "runtime"; }

    private static void checkWindowsBlockedWrite(Check check, GateRunner.Outcome outcome,
                                                 Path source, String originalSource) throws Exception {
        // Without unix:ctime the guard holds source read-only. The shell fails
        // before it can change the bytes, so there is no post-write drift to report.
        check.that("a blocked source write cannot pass the gate", !outcome.ok());
        check.eq("a blocked Windows source write reports command failure", "command_failed", outcome.code());
        check.eq("the Windows gate protected the source bytes", originalSource, Files.readString(source));
        check.eq("the Windows gate restored the DOS read-only attribute", false,
                Files.getAttribute(source, "dos:readonly"));
    }

    @Override public void run(Check check) throws Exception {
        ProcessRunner runner = new ProcessRunner();
        ProcessRunner.Result captured = runner.run(shell("echo hello"), Path.of("."), Duration.ofSeconds(10), 1024);
        check.that("process succeeds", captured.ok());
        check.contains("stdout captured", captured.stdout(), "hello");

        ProcessRunner.Result truncated = runner.run(shell(longOutput()), Path.of("."), Duration.ofSeconds(10), 32);
        check.that("output is capped", truncated.stdoutTruncated());
        check.that("capture limit is respected", truncated.stdout().getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 32);
        ProcessRunner.Result timedOut = runner.run(shell(slowCommand()), Path.of("."), Duration.ofMillis(100), 1024);
        check.that("timeout settles", timedOut.timedOut());
        check.that("timed-out process is no longer successful", !timedOut.ok());
        stdinChecks(check, runner);
        checkDiagnostics(check, runner);

        Path repository = fixture();
        try {
            GitRepository git = new GitRepository(repository, runner);
            check.eq("merge-base resolves", 40, git.mergeBase("HEAD").length());
            String originalBase = git.mergeBase("HEAD");
            Files.writeString(repository.resolve("committed-outside.txt"), "committed outside\n");
            command(repository, "git", "add", "committed-outside.txt");
            command(repository, "git", "-c", "user.name=Overseer Tests", "-c", "user.email=oseer@example.invalid",
                    "commit", "-m", "outside change");
            check.that("committed diff since merge-base is visible",
                    git.changedPaths(originalBase).contains("committed-outside.txt"));
            Files.writeString(repository.resolve("src/value.txt"), "changed\n");
            check.eq("changed path found", Set.of("src/value.txt"), git.changedPaths());
            Files.writeString(repository.resolve("notes-keep.md"), "keep\n");
            GitRepository.WorkingTreeSnapshot snap = git.snapshotWorkingTree();
            check.that("a snapshot matches the tree it was taken from", git.matchesSnapshot(snap));
            Files.writeString(repository.resolve("src/value.txt"), "planner-clobber\n");
            check.that("and does not match after a later write", !git.matchesSnapshot(snap));
            Files.writeString(repository.resolve("src/planner-new.txt"), "new\n");
            Files.delete(repository.resolve("notes-keep.md"));
            git.restoreWorkingTree(snap);
            check.eq("a surgical restore keeps the operator's uncommitted edit",
                    "changed\n", Files.readString(repository.resolve("src/value.txt")));
            check.eq("and the untracked file that predates the snapshot",
                    "keep\n", Files.readString(repository.resolve("notes-keep.md")));
            check.that("and drops the file the later writer created",
                    !Files.exists(repository.resolve("src/planner-new.txt")));
            String headBeforeCommit = git.mergeBase("HEAD");
            GitRepository.WorkingTreeSnapshot beforePlannerCommit = git.snapshotWorkingTree();
            Files.writeString(repository.resolve("src/planner-committed.txt"), "from a commit\n");
            command(repository, "git", "add", "--", "src/planner-committed.txt");
            command(repository, "git", "-c", "user.name=Overseer Tests", "-c", "user.email=oseer@example.invalid",
                    "commit", "-m", "wip");
            git.restoreWorkingTree(beforePlannerCommit);
            check.eq("a surgical restore undoes a commit the later writer made",
                    headBeforeCommit, git.mergeBase("HEAD"));
            check.that("and drops the file that commit added",
                    !Files.exists(repository.resolve("src/planner-committed.txt")));
            check.eq("without losing the operator's uncommitted edit",
                    "changed\n", Files.readString(repository.resolve("src/value.txt")));
            GitRepository.WorkingTreeSnapshot beforeStaged = git.snapshotWorkingTree();
            Files.writeString(repository.resolve("src/planner-staged.txt"), "staged only\n");
            command(repository, "git", "add", "--", "src/planner-staged.txt");
            git.restoreWorkingTree(beforeStaged);
            check.that("a surgical restore drops a staged-but-uncommitted addition",
                    !Files.exists(repository.resolve("src/planner-staged.txt")));
            ProcessRunner.Result stillStaged = runner.run(
                    List.of("git", "diff", "--cached", "--name-only", "--", "src/planner-staged.txt"),
                    repository, Duration.ofSeconds(30));
            check.that("and clears it from the index", stillStaged.stdout().isBlank());
            check.eq("still without losing the operator's uncommitted edit",
                    "changed\n", Files.readString(repository.resolve("src/value.txt")));
            Files.delete(repository.resolve("notes-keep.md"));

            // Round-2 review M4: past the cap, untracked files are no longer read at all.
            GitRepository.WorkingTreeSnapshot beforeFlood = git.snapshotWorkingTree();
            String kilobyte = "x".repeat(1023) + "\n";
            for (int i = 0; i < 40; i++) {
                Files.writeString(repository.resolve("src/flood-" + i + ".txt"), kilobyte);
            }
            Path floodPatch = Files.createTempFile("oseer-flood-", ".diff");
            git.writeWorkingTreePatch(floodPatch, beforeFlood, 4_000);
            String flood = Files.readString(floodPatch);
            long filesRead = flood.lines().filter(line -> line.startsWith("+++ b/src/flood-")).count();
            check.that("a capped patch stops reading untracked files: " + filesRead + " read",
                    filesRead > 0 && filesRead < 10);
            check.contains("and says how many changed paths it did not read", flood, "not read");
            check.that("and keeps no more than the cap, plus its note", flood.length() < 4_000 + 200);
            Files.deleteIfExists(floodPatch);
            git.restoreWorkingTree(beforeFlood);
            check.that("the flood is cleaned up for the checks that follow",
                    !Files.exists(repository.resolve("src/flood-0.txt")));
            check.eq("scope accepts real child", List.of(), git.outsideScope(git.changedPaths(), List.of("src")));
            check.eq("scope rejects prefix collision", List.of("src/value.txt"),
                    git.outsideScope(git.changedPaths(), List.of("sr")));

            ConfigLoader.Loaded loaded = new ConfigLoader().load(repository, "smoke");
            GateRunner.Outcome baseline = new GateRunner(runner)
                    .runBaseline(loaded, "test-baseline", null, null);
            check.that("the pre-agent baseline runs through the real gate process", baseline.ok());
            check.eq("baseline reports its distinct phase", "baseline", baseline.data().get("phase"));
            check.eq("baseline runs only its project-health command", "echo baseline-ok",
                    ((java.util.Map<?, ?>) ((java.util.List<?>) baseline.data().get("commands")).get(0))
                            .get("command"));
            check.eq("baseline does not run the task command", 1,
                    ((java.util.List<?>) baseline.data().get("commands")).size());
            check.eq("baseline evidence has its own report name", "baseline-gate.json",
                    baseline.report().getFileName().toString());
            check.contains("and its own append-only ledger event",
                    Files.readString(repository.resolve(".oseer/runs/test-baseline/evidence.jsonl")),
                    "\"type\":\"baseline_gate\"");

            Path projectContract = repository.resolve(".oseer/project.yaml");
            Path source = repository.resolve("src/value.txt");
            String originalContract = Files.readString(projectContract);
            String originalSource = Files.readString(source);
            try {
                Files.writeString(projectContract, originalContract.replace(
                        "\"echo baseline-ok\"",
                        "\"echo baseline-mutated >> src/value.txt\""));
                GateRunner.Outcome mutatingBaseline = new GateRunner(runner).runBaseline(
                        new ConfigLoader().load(repository, "smoke"),
                        "test-mutating-baseline", null, null);
                if (dev.oseer.core.Platform.isWindows()) {
                    checkWindowsBlockedWrite(check, mutatingBaseline, source, originalSource);
                } else {
                    check.eq("a baseline command may not alter even in-scope project source",
                            "baseline_mutated_source", mutatingBaseline.code());
                }
                check.that("the mutating baseline still leaves a failure report",
                        Files.isRegularFile(mutatingBaseline.report()));
            } finally {
                Files.writeString(source, originalSource);
                Files.writeString(projectContract, originalContract);
            }
            try {
                Files.writeString(projectContract, originalContract.replace(
                        "\"echo gate-ok\"",
                        "\"echo gate-mutated >> src/value.txt\""));
                GateRunner.Outcome mutatingAcceptance = new GateRunner(runner).run(
                        new ConfigLoader().load(repository, "smoke"),
                        "test-mutating-acceptance", null, null);
                if (dev.oseer.core.Platform.isWindows()) {
                    checkWindowsBlockedWrite(check, mutatingAcceptance, source, originalSource);
                } else {
                    check.eq("an acceptance command that rewrites source is not a receipt",
                            "acceptance_mutated_source", mutatingAcceptance.code());
                    check.that("the receipt names both source fingerprints",
                            mutatingAcceptance.data().get("source_fingerprint_before") != null
                                    && mutatingAcceptance.data().get("source_fingerprint_after") != null
                                    && !mutatingAcceptance.data().get("source_fingerprint_before")
                                            .equals(mutatingAcceptance.data().get("source_fingerprint_after")));
                }
            } finally {
                Files.writeString(source, originalSource);
                Files.writeString(projectContract, originalContract);
            }
            try {
                Files.writeString(projectContract, originalContract.replace(
                        "\"echo gate-ok\"",
                        "\"echo rewritten > src/value.txt && git checkout -- src/value.txt\""));
                GateRunner.Outcome restored = new GateRunner(runner).run(
                        new ConfigLoader().load(repository, "smoke"),
                        "test-restored-acceptance", null, null);
                if (dev.oseer.core.Platform.isWindows()) {
                    checkWindowsBlockedWrite(check, restored, source, originalSource);
                } else {
                    check.eq("a check that rewrites source and restores it earns no receipt",
                            "acceptance_mutated_source", restored.code());
                    check.that("the restored bytes are still named as drift",
                            restored.data().get("source_stamp_drift") != null);
                }
            } finally {
                Files.writeString(source, originalSource);
                Files.writeString(projectContract, originalContract);
            }
            if (!dev.oseer.core.Platform.isWindows()) {
                Path backup = Files.createTempFile("oseer-mtime-ref-", ".txt");
                try {
                    // Rewrite in-place, restore original bytes, and preserve mtime via touch -r.
                    String cmd = "cp -p src/value.txt '" + backup + "' && "
                            + "echo rewritten > src/value.txt && "
                            + "cat '" + backup + "' > src/value.txt && "
                            + "touch -r '" + backup + "' src/value.txt";
                    Files.writeString(projectContract, originalContract.replace(
                            "\"echo gate-ok\"",
                            "\"" + cmd + "\""));
                    GateRunner.Outcome mtimePreserved = new GateRunner(runner).run(
                            new ConfigLoader().load(repository, "smoke"),
                            "test-restored-mtime-preserved", null, null);
                    check.that("a rewrite-and-restore preserving mtime earns no receipt",
                            !mtimePreserved.ok());
                    check.eq("mtime-preserving rewrite-and-restore fails as mutated source",
                            "acceptance_mutated_source", mtimePreserved.code());
                    check.eq("mtime-preserving restore names the drifted source file",
                            "src/value.txt", mtimePreserved.data().get("source_stamp_drift"));
                } finally {
                    Files.deleteIfExists(backup);
                    Files.writeString(source, originalSource);
                    Files.writeString(projectContract, originalContract);
                }
                // Simulate filesystems without unix:ctime (Windows): tracked source files must
                // be held read-only during gate commands and restored writable afterward.
                GateRunner.Outcome noCtimePass = new GateRunner(runner, null, file -> null)
                        .run(loaded, "test-no-ctime-pass", null, null);
                check.that("ordinary gate passes when unix:ctime is unavailable", noCtimePass.ok());
                check.that("tracked source is restored writable after read-only gate",
                        Files.isWritable(source));
                Path backupNoCtime = Files.createTempFile("oseer-no-ctime-ref-", ".txt");
                try {
                    String directCmd = "cp -p src/value.txt '" + backupNoCtime + "' && "
                            + "echo rewritten > src/value.txt && "
                            + "cat '" + backupNoCtime + "' > src/value.txt && "
                            + "touch -r '" + backupNoCtime + "' src/value.txt";
                    Files.writeString(projectContract, originalContract.replace(
                            "\"echo gate-ok\"",
                            "\"" + directCmd + "\""));
                    GateRunner.Outcome blockedRewrite = new GateRunner(runner, null, file -> null).run(
                            new ConfigLoader().load(repository, "smoke"),
                            "test-no-ctime-rewrite", null, null);
                    check.that("in-place rewrite without unix:ctime earns no receipt",
                            !blockedRewrite.ok());
                    check.that("tracked source is restored writable after blocked rewrite",
                            Files.isWritable(source));

                    // Even if the command strips read-only to rewrite and restore bytes + mtime,
                    // read-only drift catches it before attributes are restored.
                    Files.deleteIfExists(backupNoCtime);
                    String stripCmd = "cp -p src/value.txt '" + backupNoCtime + "' && "
                            + "chmod u+w src/value.txt && "
                            + "echo rewritten > src/value.txt && "
                            + "cat '" + backupNoCtime + "' > src/value.txt && "
                            + "touch -r '" + backupNoCtime + "' src/value.txt";
                    Files.writeString(projectContract, originalContract.replace(
                            "\"echo gate-ok\"",
                            "\"" + stripCmd + "\""));
                    GateRunner.Outcome strippedRewrite = new GateRunner(runner, null, file -> null).run(
                            new ConfigLoader().load(repository, "smoke"),
                            "test-no-ctime-strip-rewrite", null, null);
                    check.that("chmod + rewrite-and-restore without unix:ctime earns no receipt",
                            !strippedRewrite.ok());
                    check.eq("chmod + rewrite-and-restore fails as mutated source",
                            "acceptance_mutated_source", strippedRewrite.code());
                    check.that("tracked source is writable again after stripped rewrite",
                            Files.isWritable(source));
                } finally {
                    Files.deleteIfExists(backupNoCtime);
                    Files.writeString(source, originalSource);
                    Files.writeString(projectContract, originalContract);
                }
            } else {
                // Windows: unix:ctime is unavailable; read-only source enforcement must block
                // an in-place rewrite that restores original bytes and LastWriteTime.
                try {
                    String psCmd = "powershell -NoProfile -Command "
                            + "\"$p='src/value.txt'; $t=(Get-Item $p).LastWriteTimeUtc; "
                            + "$b=[System.IO.File]::ReadAllBytes($p); "
                            + "[System.IO.File]::WriteAllText($p, 'rewritten'); "
                            + "[System.IO.File]::WriteAllBytes($p, $b); "
                            + "(Get-Item $p).LastWriteTimeUtc=$t\"";
                    Files.writeString(projectContract, originalContract.replace(
                            "\"echo gate-ok\"",
                            "\"" + psCmd.replace("\"", "\\\"") + "\""));
                    GateRunner.Outcome winRewrite = new GateRunner(runner).run(
                            new ConfigLoader().load(repository, "smoke"),
                            "test-win-restored-mtime-preserved", null, null);
                    check.that("Windows in-place rewrite preserving mtime earns no receipt",
                            !winRewrite.ok());
                    check.that("Windows tracked source is restored writable after gate",
                            Files.isWritable(source));
                } finally {
                    try { Files.setAttribute(source, "dos:readonly", false); } catch (Exception ignored) {}
                    Files.writeString(source, originalSource);
                    Files.writeString(projectContract, originalContract);
                }
            }
            GateRunner.Outcome failedListing = new GateRunner(runner,
                    repo -> new ProcessRunner.Result(List.of("git", "ls-files", "-z"),
                            1, false, 1, "", "ls-files denied", false, false))
                    .run(loaded, "test-ls-files-failed", null, null);
            check.that("failed tracked-file listing fails closed with no receipt",
                    !failedListing.ok());
            check.eq("failed tracked-file listing reports acceptance_source_unverifiable",
                    "acceptance_source_unverifiable", failedListing.code());
            GateRunner.Outcome truncatedListing = new GateRunner(runner,
                    repo -> new ProcessRunner.Result(List.of("git", "ls-files", "-z"),
                            0, false, 1, "src/value.txt\0", "", true, false))
                    .run(loaded, "test-ls-files-truncated", null, null);
            check.that("truncated tracked-file listing fails closed with no receipt",
                    !truncatedListing.ok());
            check.eq("truncated tracked-file listing reports acceptance_source_unverifiable",
                    "acceptance_source_unverifiable", truncatedListing.code());
            GateRunner.Outcome passed = new GateRunner(runner).run(loaded, "test-pass");
            check.eq("a passing gate binds the fingerprint it checked",
                    passed.data().get("source_fingerprint_before"),
                    passed.data().get("source_fingerprint_after"));
            check.that("machine gate passes in-scope change", passed.ok());
            check.that("machine gate report written", Files.isRegularFile(passed.report()));
            check.that("ignored-path limitation disclosed", passed.data().containsKey("does_not_cover"));
            check.that("managed run evidence does not poison later blast radius",
                    git.changedPaths().stream().noneMatch(path -> path.startsWith(".oseer/runs/")));
            Files.writeString(repository.resolve(".oseer/tasks/extra.yaml"), "version: 1\nid: extra\ngoal: g\nscope: code\n");
            check.that("untracked Overseer contract files remain observable",
                    git.changedPaths().contains(".oseer/tasks/extra.yaml"));

            // A project whose `.oseer` is not committed — which is every project the day
            // `oseer do` created it — must not fail its own next task because a sibling task
            // contract exists on disk and is outside the task's source scope.
            java.util.Map<String, String> pinned =
                    dev.oseer.config.OverseerTree.snapshot(repository);
            GateRunner.Outcome withSibling = new GateRunner(runner)
                    .run(loaded, "test-sibling-contract", pinned, null);
            check.that("an unchanged sibling contract is not a blast-radius violation",
                    withSibling.ok());

            // Changed, though, and it is the terms of the run moving under it.
            Files.writeString(repository.resolve(".oseer/tasks/extra.yaml"),
                    "version: 1\nid: extra\ngoal: something else\nscope: code\n");
            GateRunner.Outcome mutated = new GateRunner(runner)
                    .run(loaded, "test-config-mutated", pinned, null);
            check.eq("editing any Overseer config mid-run fails closed",
                    "contract_mutated", mutated.code());
            check.contains("and the report names the exact file and what happened to it",
                    String.valueOf(mutated.data().get("configuration_changed")),
                    ".oseer/tasks/extra.yaml (modified)");

            Files.delete(repository.resolve(".oseer/tasks/extra.yaml"));
            GateRunner.Outcome removed = new GateRunner(runner)
                    .run(loaded, "test-config-removed", pinned, null);
            check.eq("so does deleting one", "contract_mutated", removed.code());
            check.contains("and that is reported as a removal, not a modification",
                    String.valueOf(removed.data().get("configuration_changed")), "(removed)");

            // Two questions, two scopes. A read-only role writing a task file is a violation,
            // so `.oseer` is in that fingerprint. A human accepting a candidate is accepting
            // a source change, so it is not in that one — a run whose own log lived under
            // `.oseer` invalidated its own acceptance the moment the log was written.
            String base = git.mergeBase("HEAD");
            String beforeSource = git.sourceFingerprint(base);
            String beforeAll = git.fingerprint(base);
            Files.writeString(repository.resolve(".oseer/operator-note.txt"), "written mid-run\n");
            check.eq("a change under .oseer leaves the candidate fingerprint alone",
                    beforeSource, git.sourceFingerprint(base));
            check.that("but the read-only fingerprint still sees it",
                    !beforeAll.equals(git.fingerprint(base)));
            Files.writeString(repository.resolve("src/value.txt"), "changed again\n");
            check.that("and a real source edit moves the candidate fingerprint",
                    !beforeSource.equals(git.sourceFingerprint(base)));
            Files.delete(repository.resolve(".oseer/operator-note.txt"));
            Files.writeString(repository.resolve("src/value.txt"), "changed\n");

            // The same question for a *tracked* file under `.oseer`, which is the case that
            // actually broke. The check above passed for the wrong reason: an untracked file
            // never appears in `git diff --raw` at all, so filtering the path list was enough
            // for it. A tracked one does appear, the raw shape was not filtered, and so adding
            // the `land:` block that `oseer land` itself asks for when it has nowhere to push
            // made that same command refuse the accepted run as `candidate_changed`.
            Files.writeString(repository.resolve(".oseer/land-note.txt"), "committed config\n");
            command(repository, "git", "add", "--", ".oseer/land-note.txt");
            command(repository, "git", "-c", "user.name=Overseer Tests",
                    "-c", "user.email=oseer@example.invalid",
                    "commit", "-m", "a tracked file under .oseer");
            String beforeTracked = git.sourceFingerprint(base);
            String beforeTrackedAll = git.fingerprint(base);
            Files.writeString(repository.resolve(".oseer/land-note.txt"),
                    "land:\n  remote: origin\n  base: main\n");
            check.eq("editing a tracked file under .oseer leaves the candidate fingerprint alone",
                    beforeTracked, git.sourceFingerprint(base));
            check.that("while the read-only fingerprint still sees that edit",
                    !beforeTrackedAll.equals(git.fingerprint(base)));
            Files.writeString(repository.resolve(".oseer/land-note.txt"), "committed config\n");

            // `.oseer/runs` is the exception inside that exception: it is not configuration,
            // it is what Overseer writes while the call it is guarding is still running - the
            // rotation counter when the profile was resolved, the corpus delivery status, the
            // run directory itself. Tracking it is the documented default (the .gitignore
            // `oseer init` writes un-ignores *.json under runs/), and until this held, every
            // read-only role in such a project was convicted of mutating the worktree.
            // Measured on run bakery-2 of the Crumb Raiders trial, 2026-09-19.
            Files.createDirectories(repository.resolve(".oseer/runs/some-run"));
            Files.writeString(repository.resolve(".oseer/runs/rotation.json"), "{}\n");
            command(repository, "git", "add", "--", ".oseer/runs/rotation.json");
            command(repository, "git", "-c", "user.name=Overseer Tests",
                    "-c", "user.email=oseer@example.invalid",
                    "commit", "-m", "tracked run evidence");
            String beforeEvidence = git.fingerprint(base);
            String beforeEvidenceSource = git.sourceFingerprint(base);
            Files.writeString(repository.resolve(".oseer/runs/rotation.json"), "{\"reviewer\": 2}\n");
            Files.writeString(repository.resolve(".oseer/runs/some-run/role-planner.json"), "{}\n");
            check.eq("Overseer's own evidence does not move the read-only fingerprint",
                    beforeEvidence, git.fingerprint(base));
            check.eq("nor the candidate fingerprint",
                    beforeEvidenceSource, git.sourceFingerprint(base));
            Files.writeString(repository.resolve(".oseer/config-note.txt"), "a real config edit\n");
            check.that("while a change to configuration under .oseer still moves it",
                    !beforeEvidence.equals(git.fingerprint(base)));
            Files.delete(repository.resolve(".oseer/config-note.txt"));
            Files.writeString(repository.resolve(".oseer/runs/rotation.json"), "{}\n");
            Files.delete(repository.resolve(".oseer/runs/some-run/role-planner.json"));

            // Committing the accepted change must not invalidate the acceptance. The candidate
            // is the content, not where it is sitting: measured on run torch-2, where
            // `oseer land --commit` made the commit and `oseer land --push` then refused it
            // as `candidate_changed`, because `git diff --raw` reports a zeroed destination
            // blob while a change is uncommitted and a real one once it is not.
            String beforeCommit = git.sourceFingerprint(base);
            command(repository, "git", "add", "--", "src/value.txt");
            command(repository, "git", "-c", "user.name=Overseer Tests",
                    "-c", "user.email=oseer@example.invalid",
                    "commit", "-m", "land the accepted change");
            check.eq("committing the accepted change leaves the candidate fingerprint alone",
                    beforeCommit, git.sourceFingerprint(base));

            // The raw line is still there for a reason: a deletion has no bytes to hash, so
            // only the status letter can carry it.
            Files.delete(repository.resolve("src/value.txt"));
            check.that("while deleting the file still moves it",
                    !beforeCommit.equals(git.sourceFingerprint(base)));
            // Put it back exactly as committed, so the fingerprint returns to where it was —
            // which is the other half of the property: content decides, nothing else.
            Files.writeString(repository.resolve("src/value.txt"), "changed\n");
            check.eq("and restoring the same bytes brings it back",
                    beforeCommit, git.sourceFingerprint(base));

            ConfigLoader.Loaded visual = new ConfigLoader().load(repository, "needs-eyes");
            GateRunner.Outcome eyes = new GateRunner(runner).run(visual, "test-visual");
            check.that("machine gates no longer stand in for visual QA",
                    !"visual_qa_unavailable".equals(eyes.code()));

            Files.writeString(repository.resolve("outside.txt"), "outside\n");
            GateRunner.Outcome refused = new GateRunner(runner).run(loaded, "test-refuse");
            check.eq("preflight fails closed outside scope", "preflight_outside_scope", refused.code());
            check.that("failure report is still written", Files.isRegularFile(refused.report()));
        } finally {
            deleteTree(repository);
        }
        committedCandidateChecks(check, runner);
        rawDiffPathChecks(check, runner);
        untrackedExecutableChecks(check, runner);
        largeTrackedInventoryPassesGate(check, runner);
        symlinkFingerprintChecks(check, runner);
    }

    /**
     * A candidate that adds and moves files, before and after `oseer land --commit`.
     *
     * The committed-change check above edits a file that was already tracked, which is the
     * one case the hash stripping reached. A file the candidate adds has no raw record at all
     * while it is untracked and an `A` record once committed; a file moved on disk is `D old`
     * plus an untracked `new` until the commit lets git pair them as `R100 old new`. Either one
     * made `oseer land --push` refuse the run `oseer land --commit` had just committed.
     * Reproduced 2026-09-23 on an added file.
     */
    private static void committedCandidateChecks(Check check, ProcessRunner runner) throws Exception {
        Path repository = Files.createTempDirectory("oseer-fingerprint-");
        try {
            Files.createDirectories(repository.resolve("src"));
            Files.writeString(repository.resolve("src/kept.txt"),
                    "a file long enough\nfor git to pair\nits rename\nonce both sides\nare tracked\n");
            Files.writeString(repository.resolve("src/edited.txt"), "before\n");
            Files.writeString(repository.resolve("src/removed.txt"), "going\n");
            command(repository, "git", "init", "-b", "main");
            // The index's mode, not the file system's, on every platform, so that the
            // mode-change check below means the same thing on Linux as on Windows.
            command(repository, "git", "config", "core.fileMode", "false");
            command(repository, "git", "add", ".");
            command(repository, "git", "-c", "user.name=Overseer Tests",
                    "-c", "user.email=oseer@example.invalid", "commit", "-m", "base");
            GitRepository git = new GitRepository(repository, runner);
            String base = git.mergeBase("HEAD");

            // The candidate as it is judged and accepted: an edit, a deletion, a move made on
            // disk and a new file, the last two untracked.
            Files.writeString(repository.resolve("src/edited.txt"), "after\n");
            Files.delete(repository.resolve("src/removed.txt"));
            Files.move(repository.resolve("src/kept.txt"), repository.resolve("src/moved.txt"));
            Files.writeString(repository.resolve("src/added.txt"), "new in this candidate\n");
            String accepted = git.sourceFingerprint(base);
            // Pinned, because a decision stores this value and compares it later. It is what the
            // definition before the fix produced for this tree; a change to it is a change to
            // every uncommitted candidate a pending or accepted decision was recorded against,
            // and the CHANGELOG has to say so.
            check.eq("an uncommitted candidate keeps the fingerprint it was accepted under",
                    UNCOMMITTED_CANDIDATE, accepted);

            // What `oseer land --commit` does with it.
            command(repository, "git", "add", "--", "src/added.txt", "src/edited.txt",
                    "src/kept.txt", "src/moved.txt", "src/removed.txt");
            command(repository, "git", "-c", "user.name=Overseer Tests",
                    "-c", "user.email=oseer@example.invalid", "commit", "-m", "land");
            check.eq("committing a candidate that adds and moves files leaves its fingerprint alone",
                    accepted, git.sourceFingerprint(base));

            // Everything the fingerprint is for still moves it once the candidate is committed.
            Path added = repository.resolve("src/added.txt");
            Files.writeString(added, "edited after the yes\n");
            check.that("an edit to the added file moves it", !accepted.equals(git.sourceFingerprint(base)));
            Files.writeString(added, "new in this candidate\n");
            Files.delete(added);
            check.that("so does deleting the added file", !accepted.equals(git.sourceFingerprint(base)));
            Files.writeString(added, "new in this candidate\n");
            Path moved = repository.resolve("src/moved.txt");
            Path movedAgain = repository.resolve("src/moved-again.txt");
            Files.move(moved, movedAgain);
            check.that("and renaming it", !accepted.equals(git.sourceFingerprint(base)));
            Files.move(movedAgain, moved);
            command(repository, "git", "update-index", "--chmod=+x", "--", "src/edited.txt");
            check.that("and a mode change on a file the base already had",
                    !accepted.equals(git.sourceFingerprint(base)));
            command(repository, "git", "update-index", "--chmod=-x", "--", "src/edited.txt");
            check.eq("and the same tree brings it back", accepted, git.sourceFingerprint(base));

            // The mode an added file lands with. Its raw record is left out of the shape, and
            // with it went the one thing that record held beyond the file itself: an added
            // script committed as 100755 and then as 100644, the same bytes, kept its
            // fingerprint, so land and acceptance could not tell the two apart.
            command(repository, "git", "update-index", "--chmod=+x", "--", "src/added.txt");
            command(repository, "git", "-c", "user.name=Overseer Tests",
                    "-c", "user.email=oseer@example.invalid", "commit", "-m", "executable");
            String executable = git.sourceFingerprint(base);
            check.that("an added file committed executable is a different candidate",
                    !accepted.equals(executable));
            command(repository, "git", "update-index", "--chmod=-x", "--", "src/added.txt");
            check.that("and staging it back as a plain file with the same bytes moves it",
                    !executable.equals(git.sourceFingerprint(base)));
            command(repository, "git", "-c", "user.name=Overseer Tests",
                    "-c", "user.email=oseer@example.invalid", "commit", "-m", "plain again");
            check.that("as does committing that", !executable.equals(git.sourceFingerprint(base)));
            check.eq("which is the plain candidate that was accepted", accepted, git.sourceFingerprint(base));
        } finally {
            deleteTree(repository);
        }
    }

    /**
     * An added executable before and after it is tracked, where the file system has the bit.
     *
     * With {@code core.fileMode} on, git takes an added file's mode from its executable bit,
     * so an untracked script already has the mode it will land with; the fingerprint has to
     * read it from the file then and from the raw record after, and get the same answer.
     * With the setting off, git ignores the bit and adds the file as a plain one, and so must
     * the fingerprint. Windows has no such bit to set, so there is nothing to show there.
     */
    private static void untrackedExecutableChecks(Check check, ProcessRunner runner) throws Exception {
        if (System.getProperty("os.name").toLowerCase().contains("win")) return;
        Path repository = Files.createTempDirectory("oseer-fingerprint-mode-");
        try {
            Files.writeString(repository.resolve("base.txt"), "base\n");
            command(repository, "git", "init", "-b", "main");
            command(repository, "git", "config", "core.fileMode", "true");
            command(repository, "git", "add", ".");
            command(repository, "git", "-c", "user.name=Overseer Tests",
                    "-c", "user.email=oseer@example.invalid", "commit", "-m", "base");
            GitRepository git = new GitRepository(repository, runner);
            String base = git.mergeBase("HEAD");

            Path script = repository.resolve("run.sh");
            Files.writeString(script, "#!/bin/sh\necho ran\n");
            Files.setPosixFilePermissions(script, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
            String plain = git.sourceFingerprint(base);
            Files.setPosixFilePermissions(script, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
            String untracked = git.sourceFingerprint(base);
            check.that("an untracked script's executable bit is part of the candidate", !plain.equals(untracked));
            command(repository, "git", "add", "--", "run.sh");
            check.eq("and staging it does not move the fingerprint", untracked, git.sourceFingerprint(base));
            command(repository, "git", "-c", "user.name=Overseer Tests",
                    "-c", "user.email=oseer@example.invalid", "commit", "-m", "script");
            check.eq("nor does committing it", untracked, git.sourceFingerprint(base));
            Files.setPosixFilePermissions(script, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
            check.eq("dropping the bit on the committed script is the plain candidate",
                    plain, git.sourceFingerprint(base));

            command(repository, "git", "reset", "-q", "--hard", base);
            Files.writeString(script, "#!/bin/sh\necho ran\n");
            Files.setPosixFilePermissions(script, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
            command(repository, "git", "config", "core.fileMode", "false");
            check.eq("with core.fileMode off an untracked executable is added, and fingerprinted, "
                    + "as a plain file", plain, git.sourceFingerprint(base));
        } finally {
            deleteTree(repository);
        }
    }

    /** Reusing raw names must retain HEAD-cancelled changes and treat path bytes as data. */
    private static void rawDiffPathChecks(Check check, ProcessRunner runner) throws Exception {
        Path repository = fixture();
        try {
            GitRepository git = new GitRepository(repository, runner);
            String base = git.mergeBase("HEAD");
            String pristine = git.sourceFingerprint(base);
            Files.writeString(repository.resolve("src/value.txt"), "committed change\n");
            command(repository, "git", "add", "src/value.txt");
            command(repository, "git", "-c", "user.name=Overseer Tests", "-c", "user.email=oseer@example.invalid",
                    "commit", "-m", "change tracked source");
            Files.writeString(repository.resolve("src/value.txt"), "initial\n");
            check.eq("fixture cancels the committed edit relative to the base", "",
                    git.git(List.of("diff", "--raw", "--no-renames", "-z", base, "--")).stdout());
            check.that("HEAD-relative changed paths survive an empty raw base diff",
                    !pristine.equals(git.sourceFingerprint(base)));

            Path spaced = repository.resolve("src/spaced ' Unicode-λ.txt");
            Files.writeString(spaced, "before\n");
            command(repository, "git", "add", "--", "src/spaced ' Unicode-λ.txt");
            String before = git.sourceFingerprint(base);
            Files.writeString(spaced, "after\n");
            check.that("raw diff paths preserve spaces, quotes and Unicode content identity",
                    !before.equals(git.sourceFingerprint(base)));
            if (!System.getProperty("os.name").toLowerCase().contains("win")) {
                Path unusual = repository.resolve("src/:metadata-like\nname.txt");
                Files.writeString(unusual, "before\n");
                command(repository, "git", "add", "--", "src/:metadata-like\nname.txt");
                before = git.sourceFingerprint(base);
                Files.writeString(unusual, "after\n");
                check.that("NUL framing preserves newlines and metadata-like path contents",
                        !before.equals(git.sourceFingerprint(base)));
            }
        } finally {
            deleteTree(repository);
        }
    }

    /**
     * Repositories whose NUL-delimited {@code git ls-files -z} output exceeds ProcessRunner's
     * 64 KiB preview cap must stream the complete inventory and pass ordinary gates.
     */
    private static void largeTrackedInventoryPassesGate(Check check, ProcessRunner runner) throws Exception {
        Path repository = fixture();
        try {
            Path deep = repository.resolve("src/inventory-padding-segment-alpha-beta-gamma-delta-epsilon-zeta");
            Files.createDirectories(deep);
            // 900 files x ~80 bytes per path = ~72 KiB (> 64 KiB DEFAULT_CAPTURE_BYTES).
            for (int i = 0; i < 900; i++) {
                Files.writeString(deep.resolve(String.format("tracked-file-%04d.txt", i)), "ok\n");
            }
            command(repository, "git", "add", "src/inventory-padding-segment-alpha-beta-gamma-delta-epsilon-zeta");
            command(repository, "git", "-c", "user.name=Overseer Tests", "-c", "user.email=oseer@example.invalid",
                    "commit", "-m", "add large tracked inventory");

            GitRepository git = new GitRepository(repository, runner);
            ProcessRunner.Result capped = git.git(List.of("ls-files", "-z"));
            check.that("fixture inventory exceeds default 64 KiB capture cap", capped.stdoutTruncated());
            ProcessRunner.Result streamed = git.gitStreaming(List.of("ls-files", "-z"));
            check.that("streaming ls-files captures full inventory without truncation",
                    streamed.ok() && !streamed.stdoutTruncated()
                            && streamed.stdout().length() > ProcessRunner.DEFAULT_CAPTURE_BYTES);

            ConfigLoader.Loaded loaded = new ConfigLoader().load(repository, "smoke");
            GateRunner.Outcome outcome = new GateRunner(runner).run(loaded, "test-large-inventory", null, null);
            check.that("gate passes when git ls-files -z exceeds 64 KiB", outcome.ok());
            check.eq("large inventory gate reports passed", "passed", outcome.code());
        } finally {
            deleteTree(repository);
        }
    }

    /**
     * Symlinks must be fingerprinted by their link target rather than referent bytes, and
     * versioned so older unversioned receipts cannot authorize kept-tree continuation.
     */
    private static void symlinkFingerprintChecks(Check check, ProcessRunner runner) throws Exception {
        if (dev.oseer.core.Platform.isWindows()) return;
        Path repository = fixture();
        try {
            Files.writeString(repository.resolve("src/target-a.txt"), "identical-bytes\n");
            Files.writeString(repository.resolve("src/target-b.txt"), "identical-bytes\n");
            command(repository, "git", "add", "src/target-a.txt", "src/target-b.txt");
            command(repository, "git", "-c", "user.name=Overseer Tests", "-c", "user.email=oseer@example.invalid",
                    "commit", "-m", "add identical symlink targets");

            GitRepository git = new GitRepository(repository, runner);
            String base = git.mergeBase("HEAD");
            Path link = repository.resolve("src/link.txt");
            Files.createSymbolicLink(link, Path.of("target-a.txt"));
            String fpA = git.sourceFingerprint(base);
            check.that("source fingerprint carries v2 version prefix", fpA.startsWith("v2:"));

            Files.delete(link);
            Files.createSymbolicLink(link, Path.of("target-b.txt"));
            String fpB = git.sourceFingerprint(base);
            check.that("retargeting a symlink between identical-byte files changes sourceFingerprint",
                    !fpA.equals(fpB));

            // Staging and committing an added symlink must preserve its fingerprint across land.
            command(repository, "git", "add", "src/link.txt");
            command(repository, "git", "-c", "user.name=Overseer Tests", "-c", "user.email=oseer@example.invalid",
                    "commit", "-m", "commit symlink");
            check.eq("committing an added symlink preserves its sourceFingerprint",
                    fpB, git.sourceFingerprint(base));
        } finally {
            deleteTree(repository);
        }
    }

    private static void checkDiagnostics(Check check, ProcessRunner runner) throws Exception {
        var recorded = Map.of("exit_code", 1, "stdout", """
                FAILED ./tests\\test_cache.py::test_refresh[param] - assert False
                org.example.CacheTest > invalidates() FAILED
                [ERROR] org.example.CacheTest.expires -- Time elapsed: 0.01 s <<< FAILURE!
                Tests run: 5, Failures: 3, Errors: 0, Skipped: 0
                """);
        check.eq("recognized test IDs retain class, repository path and parameter, not assertion text",
                List.of("org.example.CacheTest#expires", "org.example.CacheTest#invalidates()",
                        "tests/test_cache.py::test_refresh[param]"), CheckDiagnostics.failedTests(recorded));
        check.eq("pytest parameter IDs can contain the assertion separator",
                List.of("tests/test_cache.py::test_refresh[first - input]", "tests/test_cache.py::test_refresh[first - output]"),
                CheckDiagnostics.failedTests(Map.of("exit_code", 1, "stdout", """
                        FAILED tests/test_cache.py::test_refresh[first - input] - assert values == [3]
                        FAILED tests/test_cache.py::test_refresh[first - output] - assert values == [3]
                        """)));
        check.eq("truncated output cannot compare test IDs", List.of(),
                CheckDiagnostics.failedTests(Map.of("exit_code", 1, "stdout", recorded.get("stdout"),
                        "stdout_truncated", true)));
        Map<String, Object> old = CheckDiagnostics.observation(Map.of("command", "tests", "exit_code", 1,
                "stdout", "FAILED tests/test_cart.py::test_cart - old assertion"), Map.of());
        Map<String, Object> same = CheckDiagnostics.observation(Map.of("command", "tests", "exit_code", 1,
                "stdout", "FAILED tests\\test_cart.py::test_cart - different error prose"), Map.of());
        CheckDiagnostics.attribute(same, List.of(old), false);
        check.eq("matching test IDs are known to have failed before", "pre_existing", same.get("attribution"));
        Map<String, Object> mixed = CheckDiagnostics.observation(Map.of("command", "tests", "exit_code", 1,
                "stdout", "FAILED tests/test_cart.py::test_cart\nFAILED tests/test_cart.py::test_checkout"), Map.of());
        CheckDiagnostics.attribute(mixed, List.of(old), false);
        check.eq("one old failure does not hide a new failed test", "regression", mixed.get("attribution"));
        check.eq("newly failing IDs are identified explicitly", List.of("tests/test_cart.py::test_checkout"),
                mixed.get("new_failed_tests"));
        check.eq("existing IDs are also kept", List.of("tests/test_cart.py::test_cart"),
                mixed.get("pre_existing_failed_tests"));
        Map<String, Object> unknown = CheckDiagnostics.observation(Map.of("command", "tests", "exit_code", 1,
                "stdout", "Tests run: 1, Failures: 1"), Map.of());
        CheckDiagnostics.attribute(unknown, List.of(old), false);
        check.eq("equal exit codes and counts do not imply the same failure", "unknown", unknown.get("attribution"));

        Path project = fixture();
        try {
            Path contract = project.resolve(".oseer/project.yaml");
            Files.writeString(project.resolve("src/FlakeProbe.java"), """
                    class FlakeProbe {
                        public static void main(String[] args) throws Exception {
                            var marker = java.nio.file.Path.of(".oseer/runs/diagnostic-marker");
                            if (java.nio.file.Files.notExists(marker)) {
                                java.nio.file.Files.writeString(marker, "recorded");
                                System.out.println("FAILED tests/test_cart.py::test_checkout - first observation");
                                System.exit(1);
                            }
                            System.out.println("passing retry");
                        }
                    }
                    """);
            String baseContract = Files.readString(contract).replace("echo baseline-ok", "java src/FlakeProbe.java");
            Files.writeString(contract, baseContract);
            GateRunner gates = new GateRunner(runner);
            GateRunner.Outcome ordinary = gates.runBaseline(new ConfigLoader().load(project, "smoke"),
                    "ordinary--baseline-0", null, null);
            check.eq("an ordinary red check does not retry", null, firstCommand(ordinary.data()).get("diagnostic_retry"));
            Files.delete(project.resolve(".oseer/runs/diagnostic-marker"));
            Files.writeString(contract, baseContract.replace("defaults:\n", "defaults:\n  diagnose_flaky_checks: true\n"));
            GateRunner.Outcome diagnostic = gates.runBaseline(new ConfigLoader().load(project, "smoke"),
                    "diagnose--baseline-0", null, null);
            check.eq("a green diagnostic replay does not turn the original gate green", "command_failed", diagnostic.code());
            check.that("the baseline is still failed after the diagnostic replay", !diagnostic.ok());
            Map<?, ?> command = firstCommand(diagnostic.data());
            check.contains("primary evidence keeps failed stdout", String.valueOf(command.get("stdout")), "first observation");
            Map<?, ?> retry = (Map<?, ?>) command.get("diagnostic_retry");
            check.eq("repeat is comparable only on the same tracked source and contract", true, retry.get("comparable"));
            check.eq("the retry records its own exit separately", 0L, retry.get("exit_code"));
            check.contains("retry evidence keeps stdout", String.valueOf(retry.get("stdout")), "passing retry");

            Path summary = Files.createDirectories(project.resolve(".oseer/runs/diagnose")).resolve("task-run.json");
            Files.writeString(summary, Json.write(Map.of("task_id", "smoke", "ok", false, "reason", "baseline_failed",
                    "baseline_report", diagnostic.report().toString(), "steps", List.of(Map.of(
                            "step", "baseline", "attempt", 0L, "ok", false, "code", "command_failed",
                            "report", diagnostic.report().toString())))));
            Map<?, ?> report = new RunReport(runner).of(project, "diagnose");
            Map<?, ?> reported = firstCommand((Map<?, ?>) ((List<?>) report.get("stages")).get(0));
            check.eq("CLI JSON marks the same-source repeat as flaky", "flaky", reported.get("attribution"));
            check.contains("CLI text includes the test that failed", RunReport.render(new RunReport(runner).of(project, "diagnose")),
                    "tests/test_cart.py::test_checkout");
            Map<?, ?> timeline = dev.oseer.dashboard.RunTimeline.read(project, "diagnose");
            Map<?, ?> displayed = firstCommand((Map<?, ?>) ((List<?>) timeline.get("steps")).get(0));
            check.eq("dashboard has the same diagnosis as the CLI", "flaky", displayed.get("attribution"));
            check.eq("the dashboard command still has the original failed status", false, displayed.get("ok"));
            check.that("dashboard summary retains raw output only via the evidence route", !displayed.containsKey("stdout"));
        } finally {
            deleteTree(project);
        }
    }

    private static Map<?, ?> firstCommand(Map<?, ?> report) {
        return (Map<?, ?>) ((List<?>) report.get("commands")).getFirst();
    }

    /**
     * Pinned v2 fingerprint (symlinks hashed by target and version-prefixed so unversioned
     * v1 receipts cannot authorize kept-tree continuation when link identity is unproven).
     */
    private static final String UNCOMMITTED_CANDIDATE =
            "v2:bae738cf61d28ca201a6add87aa5b8c77c989c7c9e85c0ebf6c850bc75e747d8";

    private static Path fixture() throws Exception {
        Path root = Files.createTempDirectory("oseer-runtime-");
        Files.createDirectories(root.resolve("src"));
        Files.createDirectories(root.resolve(".oseer/tasks"));
        Files.writeString(root.resolve("src/value.txt"), "initial\n");
        Files.writeString(root.resolve(".oseer/project.yaml"), """
                version: 1
                project: fixture
                base_ref: HEAD
                checks:
                  baseline: ["echo baseline-ok"]
                  fast: ["echo gate-ok"]
                scopes:
                  code: ["src"]
                defaults:
                  checks: fast
                  baseline_checks: baseline
                  risk: medium
                  max_fix_attempts: 2
                  timeout_minutes: 1
                """);
        Files.writeString(root.resolve(".oseer/tasks/smoke.yaml"), """
                version: 1
                id: smoke
                goal: exercise machine gates
                non_goals: ["no external effects"]
                scope: code
                authority:
                  workspace_write: true
                  network: false
                  land: false
                visual_qa:
                  required: false
                budgets:
                  max_role_runs: 3
                  max_cost_usd: 1.0
                """);
        Files.writeString(root.resolve(".oseer/tasks/needs-eyes.yaml"), """
                version: 1
                id: needs-eyes
                goal: a task that requires visual QA
                scope: code
                visual_qa:
                  required: true
                  scenarios: ["1280x720: testid=main-menu visible"]
                """);
        command(root, "git", "init", "-b", "main");
        command(root, "git", "add", ".");
        command(root, "git", "-c", "user.name=Overseer Tests", "-c", "user.email=oseer@example.invalid",
                "commit", "-m", "fixture");
        return root;
    }

    private static void command(Path cwd, String... command) throws Exception {
        Process process = new ProcessBuilder(command).directory(cwd.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        if (process.waitFor() != 0) throw new IllegalStateException(String.join(" ", command) + ": " + output);
    }

    /**
     * A prompt delivered on stdin must not be able to stop the controller.
     *
     * The runner wrote the whole prompt before it started reading the child's output and
     * before it began timing the child. A vendor that never read its stdin, handed a prompt
     * larger than a pipe holds, blocked that write for as long as the vendor lived — no
     * timeout, wall-clock cap or chain deadline applied — and one that printed before reading
     * deadlocked outright: it waited for its stdout to be read, the runner waited for its stdin
     * to be. Each call is bounded here, so a regression fails the check instead of the suite.
     */
    private static void stdinChecks(Check check, ProcessRunner runner) throws Exception {
        String prompt = "x".repeat(8 * 1024 * 1024);

        long started = System.nanoTime();
        ProcessRunner.Result ignored = bounded(() -> runner.run(stub("stdin-ignored"), Path.of("."),
                Duration.ofSeconds(2), 1024, prompt), Duration.ofSeconds(60));
        long seconds = Duration.ofNanos(System.nanoTime() - started).toSeconds();
        check.that("a child that never reads a prompt larger than its pipe is stopped by the "
                + "timeout rather than waited on", ignored != null && ignored.timedOut());
        check.that("and the call returns about when the timeout says (" + seconds + " s)", seconds < 20);

        ProcessRunner.Result printed = bounded(() -> runner.run(stub("stdout-before-stdin"), Path.of("."),
                Duration.ofSeconds(60), 1024, prompt), Duration.ofSeconds(90));
        check.that("a child that prints before it reads does not deadlock with the runner",
                printed != null && printed.ok());
        check.contains("and it reads the whole prompt", printed == null ? "" : printed.stderr(),
                "read " + prompt.length());
        check.that("while its output is still capped", printed != null && printed.stdoutTruncated());

        // Unix only: there Process.destroy closes stdin after the signal, and that close waits
        // for the lock the blocked prompt write holds. A child that ignores SIGTERM and never
        // reads kept the stop inside destroy until it exited by itself, here after 60 s.
        // Windows terminates without touching the streams, so it has nothing to show.
        if (!System.getProperty("os.name").toLowerCase().contains("win")) {
            started = System.nanoTime();
            ProcessRunner.Result stubborn = bounded(() -> runner.run(
                    List.of("sh", "-c", "trap '' TERM; exec sleep 60"), Path.of("."),
                    Duration.ofSeconds(1), 1024, prompt), Duration.ofSeconds(45));
            seconds = Duration.ofNanos(System.nanoTime() - started).toSeconds();
            check.that("a child that ignores SIGTERM and never reads its prompt is killed after "
                    + "the grace period", stubborn != null && stubborn.timedOut());
            check.that("and the stop does not wait for it to exit by itself (" + seconds + " s)",
                    seconds < 20);
        }
    }

    /** The call's result, or null when it had not returned within {@code limit}. */
    private static <T> T bounded(java.util.concurrent.Callable<T> call, Duration limit) throws Exception {
        var result = new java.util.concurrent.atomic.AtomicReference<T>();
        var failure = new java.util.concurrent.atomic.AtomicReference<Exception>();
        Thread caller = Thread.ofVirtual().start(() -> {
            try {
                result.set(call.call());
            } catch (Exception failed) {
                failure.set(failed);
            }
        });
        caller.join(limit);
        if (failure.get() != null) throw failure.get();
        return result.get();
    }

    /** The stand-in vendor on the JVM already running this suite, identical on every platform. */
    private static List<String> stub(String mode) {
        String separator = java.io.File.pathSeparator;
        StringBuilder classPath = new StringBuilder();
        for (String entry : System.getProperty("java.class.path").split(java.util.regex.Pattern.quote(separator))) {
            if (entry.isBlank()) continue;
            if (classPath.length() > 0) classPath.append(separator);
            classPath.append(Path.of(entry).toAbsolutePath().normalize());
        }
        String java = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java").toString();
        return List.of(java, "-cp", classPath.toString(), "dev.oseer.testing.StubVendor", mode);
    }

    private static List<String> shell(String command) {
        return System.getProperty("os.name").toLowerCase().contains("win")
                ? List.of("cmd.exe", "/d", "/s", "/c", command)
                : List.of("/bin/sh", "-lc", command);
    }

    private static String longOutput() {
        return System.getProperty("os.name").toLowerCase().contains("win")
                ? "for /L %i in (1,1,100) do @echo 0123456789"
                : "yes 0123456789 | head -100";
    }

    private static String slowCommand() {
        return System.getProperty("os.name").toLowerCase().contains("win")
                ? "ping -n 5 127.0.0.1 >nul"
                : "sleep 5";
    }

    private static void deleteTree(Path root) throws Exception {
        if (!Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                if (System.getProperty("os.name").toLowerCase().contains("win")) {
                    try { Files.setAttribute(path, "dos:readonly", false); } catch (Exception ignored) {}
                }
                Files.deleteIfExists(path);
            }
        }
    }
}
