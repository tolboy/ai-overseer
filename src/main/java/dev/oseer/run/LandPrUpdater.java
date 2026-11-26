package dev.oseer.run;

import dev.oseer.approval.HumanDecision;
import dev.oseer.git.GitRepository;
import dev.oseer.process.ProcessRunner;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * Validates and executes single-commit PR branch updates and offline bundle exports
 * for {@link LandCommand}.
 */
final class LandPrUpdater {

    static final String SINGLE_UPDATE_COMMIT = "the update must be one commit directly on the pinned PR head; "
            + "consolidate the accepted changes locally before retrying";

    private static final Duration GIT_TIMEOUT = Duration.ofMinutes(3);
    private static final Duration PUSH_TIMEOUT = Duration.ofMinutes(10);

    private final ProcessRunner processes;
    private final GithubPullRequests github;

    LandPrUpdater(ProcessRunner processes, GithubPullRequests github) {
        this.processes = processes;
        this.github = github;
    }

    void validateUpdate(Path root, GithubPullRequests.PullRequest pr, LandCommand.Options options,
                        String branch, String diffBase, String configuredBase, String candidateSha)
            throws IOException, InterruptedException {
        GithubPullRequests.requireHead(pr, options.expectedHead());
        if (!pr.sameRepository() || !pr.head().equals(branch)) {
            throw new GithubPullRequests.Refused("pr_head_branch_mismatch",
                    "check out the PR head branch from the selected repository; fork PR updates are unsupported");
        }
        if (branch.equals(pr.defaultBranch()) || branch.equals(pr.base())) {
            throw new GithubPullRequests.Refused("refuses_default_branch",
                    "updates target a PR head branch, never its base or the default branch");
        }
        if (configuredBase != null && !pr.base().equals(configuredBase)) {
            throw new GithubPullRequests.Refused("pr_base_mismatch",
                    "the PR base branch differs from --base or land.base");
        }
        requireUpdateParent(root, pr.headSha(), candidateSha);
        github.requireBase(root, pr, candidateSha, diffBase);
        if (options.push()) github.verifyRemoteHead(root, pr);
        if (options.bundleFile() != null && Files.exists(options.bundleFile(), LinkOption.NOFOLLOW_LINKS)) {
            throw new GithubPullRequests.Refused("bundle_exists", "choose a new bundle file");
        }
    }

    void requireUpdateParent(Path root, String expected, String candidate)
            throws IOException, InterruptedException {
        if (expected.equals(candidate)) return;
        if (!GithubPullRequests.sha(candidate) || !processes.run(List.of("git", "merge-base",
                "--is-ancestor", expected, candidate), root, GIT_TIMEOUT).ok()) {
            throw new GithubPullRequests.Refused("pr_update_not_fast_forward",
                    "the accepted branch must descend from the expected PR head");
        }
        ProcessRunner.Result parents = processes.run(
                List.of("git", "rev-list", "--parents", "-n", "1", candidate), root, GIT_TIMEOUT);
        if (!parents.ok() || !parents.stdout().strip().equals(candidate + " " + expected)) {
            throw new GithubPullRequests.Refused("pr_update_requires_single_commit", SINGLE_UPDATE_COMMIT);
        }
    }

    LandCommand.Outcome update(Path root, GitRepository git, HumanDecision decision,
                               GithubPullRequests.PullRequest pr, LandCommand.Options options,
                               List<String> accepted, String diffBase, Map<String, Object> result,
                               String candidateSha, String currentBranch)
            throws IOException, InterruptedException {
        try {
            requireUpdateParent(root, pr.headSha(), candidateSha);
            if (!git.sourceFingerprint(diffBase).equals(decision.candidateFingerprint())
                    || accepted.stream().anyMatch(git.changedPaths(candidateSha)::contains)) {
                throw new GithubPullRequests.Refused("pr_candidate_changed",
                        "the committed PR candidate no longer matches the acceptance");
            }
            ProcessRunner.Result outgoing = git.git(List.of("diff", "--name-only", "--no-renames",
                    "-z", pr.headSha(), candidateSha, "--"));
            if (outgoing.stdoutTruncated() || !new HashSet<>(accepted).containsAll(nulSeparated(outgoing))) {
                throw new GithubPullRequests.Refused("pr_contains_unaccepted_paths",
                        "the PR update includes changes outside the accepted paths");
            }
            GithubPullRequests.PullRequest current = pr;
            if (options.prSnapshot() == null) {
                current = github.read(root, pr.remote(), pr.number());
                GithubPullRequests.requireHead(current, pr.headSha());
                if (!current.base().equals(pr.base()) || !current.baseSha().equals(pr.baseSha())
                        || !current.head().equals(pr.head()) || !current.sameRepository()
                        || current.head().equals(current.defaultBranch())) {
                    throw new GithubPullRequests.Refused("pr_destination_changed",
                            "the PR branches changed during the operation");
                }
            }
            github.requireBase(root, current, candidateSha, diffBase);
            String liveBranch = readCurrentBranch(root);
            String liveSha = readCommitSha(root);
            if (!pr.head().equals(liveBranch) || !candidateSha.equals(liveSha)) {
                throw new GithubPullRequests.Refused("pr_candidate_changed",
                        "the local PR branch moved during candidate verification");
            }
            result.put("candidate", candidateSha);
            if (candidateSha.equals(pr.headSha())) {
                result.put("ok", true);
                result.put("code", "pr_already_current");
                return new LandCommand.Outcome(true, "pr_already_current", result);
            }
            if (options.bundleFile() != null) {
                Path target = options.bundleFile().toAbsolutePath().normalize();
                exportBundle(root, pr, candidateSha, target);
                result.put("bundle", target.toString());
                result.put("relay_ref", "refs/heads/" + pr.head());
                result.put("expected_head", pr.headSha());
                result.put("ok", true);
                result.put("code", "pr_bundle_exported");
                return new LandCommand.Outcome(true, "pr_bundle_exported", result);
            }
            github.verifyRemoteHead(root, pr);
            ProcessRunner.Result pushed = processes.run(
                    updatePushCommand(pr.remote().pushUrl(), pr.head(), pr.headSha(), candidateSha),
                    root, PUSH_TIMEOUT);
            if (!pushed.ok()) {
                result.put("ok", false);
                result.put("code", "pr_push_refused");
                result.put("command", pushed.command());
                result.put("exit_code", (long) pushed.exitCode());
                result.put("stderr", pushed.stderr().strip());
                result.put("stdout", pushed.stdout().strip());
                return new LandCommand.Outcome(false, "pr_push_refused", result);
            }
            result.put("ok", true);
            result.put("pushed", true);
            result.put("code", "pr_updated");
            return new LandCommand.Outcome(true, "pr_updated", result);
        } catch (GithubPullRequests.Refused refused) {
            result.put("ok", false);
            result.put("code", refused.code);
            result.put("message", refused.getMessage());
            return new LandCommand.Outcome(false, refused.code, result);
        }
    }

    static List<String> updatePushCommand(String url, String branch, String expected, String candidate) {
        String ref = "refs/heads/" + branch;
        return List.of("git", "push", "--no-follow-tags", "--recurse-submodules=no",
                "--force-with-lease=" + ref + ":" + expected,
                "--", url, candidate + ":" + ref);
    }

    private void exportBundle(Path root, GithubPullRequests.PullRequest pr, String candidate, Path target)
            throws IOException, InterruptedException {
        Path temporary = Files.createTempFile(target.getParent(), ".oseer-pr-", ".bundle");
        String ref = "refs/heads/" + pr.head();
        try {
            ProcessRunner.Result made = processes.run(List.of("git", "bundle", "create",
                    temporary.toString(), ref, "^" + pr.headSha()), root, GIT_TIMEOUT);
            if (!made.ok()) {
                throw new GithubPullRequests.Refused("pr_bundle_failed", "Git could not export the PR update");
            }
            ProcessRunner.Result heads = processes.run(List.of("git", "bundle", "list-heads",
                    temporary.toString()), root, GIT_TIMEOUT);
            if (!heads.ok() || !heads.stdout().strip().equals(candidate + " " + ref)) {
                throw new GithubPullRequests.Refused("pr_bundle_candidate_changed",
                        "the local branch moved during bundle construction; inspect it before retrying");
            }
            try {
                Files.move(temporary, target);
            } catch (FileAlreadyExistsException exists) {
                throw new GithubPullRequests.Refused("bundle_exists", "choose a new bundle file");
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private String readCurrentBranch(Path root) throws IOException, InterruptedException {
        ProcessRunner.Result result = processes.run(
                List.of("git", "rev-parse", "--abbrev-ref", "HEAD"), root, GIT_TIMEOUT);
        String branch = result.ok() ? result.stdout().strip() : "";
        return branch.isEmpty() || "HEAD".equals(branch) ? null : branch;
    }

    private String readCommitSha(Path root) throws IOException, InterruptedException {
        ProcessRunner.Result result = processes.run(
                List.of("git", "rev-parse", "HEAD"), root, GIT_TIMEOUT);
        return result.ok() ? result.stdout().strip() : null;
    }

    private static List<String> nulSeparated(ProcessRunner.Result result) {
        List<String> paths = new ArrayList<>();
        for (String path : result.stdout().split("\0", -1)) {
            if (!path.isBlank()) paths.add(path);
        }
        return List.copyOf(paths);
    }
}
