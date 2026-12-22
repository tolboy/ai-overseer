package dev.oseer.run;

import dev.oseer.approval.ApprovalStore;
import dev.oseer.approval.HumanDecision;
import dev.oseer.config.ConfigLoader;
import dev.oseer.config.OverseerTree;
import dev.oseer.config.ProjectConfig;
import dev.oseer.core.Maps;
import dev.oseer.core.OseerLog;
import dev.oseer.core.Preconditions;
import dev.oseer.git.GitRepository;
import dev.oseer.json.Json;
import dev.oseer.ledger.RunReport;
import dev.oseer.process.ProcessRunner;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Turns an accepted candidate into a commit, a pushed branch and a pull request.
 *
 * <p>Delegates commit/PR message formatting to {@link LandMessageFormatter} and
 * single-commit PR branch updates/bundle exports to {@link LandPrUpdater}.
 */
public final class LandCommand {

    private static final OseerLog LOG = OseerLog.of(LandCommand.class);

    public record Options(String runId, boolean commit, boolean push, boolean pullRequest,
                          String title, Path bodyFile, Path messageFile, String base,
                          String remote, String type, Integer updatePr, String expectedHead, Path bundleFile,
                          Path prSnapshot) {
        public Options {
            if (type == null || type.isBlank()) type = "feat";
            if (prSnapshot != null && (bundleFile == null || updatePr == null || !GithubPullRequests.sha(expectedHead)
                    || push || pullRequest || !commit)) {
                throw new IllegalArgumentException("--pr-snapshot requires --emit-bundle, --update-pr and --expect-head");
            }
        }

        public Options(String runId, boolean commit, boolean push, boolean pullRequest,
                       String title, Path bodyFile, Path messageFile, String base, String remote) {
            this(runId, commit, push, pullRequest, title, bodyFile, messageFile, base, remote, "feat");
        }

        public Options(String runId, boolean commit, boolean push, boolean pullRequest,
                       String title, Path bodyFile, Path messageFile, String base,
                       String remote, String type) {
            this(runId, commit, push, pullRequest, title, bodyFile, messageFile, base, remote, type,
                    null, null, null, null);
        }
    }

    public record Outcome(boolean ok, String code, Map<String, Object> report) {}

    private static final Duration GIT_TIMEOUT = Duration.ofMinutes(3);
    private static final Duration PUSH_TIMEOUT = Duration.ofMinutes(10);
    private static final Set<String> COMMIT_TYPES = Set.of(
            "feat", "fix", "docs", "chore", "refactor", "test", "perf");
    private static final String REFUSED_COMMITS_FILE = "land-refused.json";

    private final ProcessRunner processes;
    private final GithubPullRequests github;
    private final LandPrUpdater prUpdater;

    public LandCommand(ProcessRunner processes) {
        this(processes, new GithubPullRequests(processes));
    }

    LandCommand(ProcessRunner processes, GithubPullRequests github) {
        this.processes = Preconditions.requireNonNull(processes, "processes");
        this.github = Preconditions.requireNonNull(github, "github");
        this.prUpdater = new LandPrUpdater(processes, github);
    }

    public static Options parse(String[] args) {
        if (args.length < 2 || args[1].startsWith("--")) {
            throw new IllegalArgumentException("land requires a run id: oseer land <run-id>");
        }
        Set<String> switches = Set.of("--commit", "--push", "--pull-request", "--pr");
        Set<String> withValue = Set.of("--title", "--body-file", "--message-file", "--base", "--remote",
                "--type", "--update-pr", "--expect-head", "--emit-bundle", "--pr-snapshot");
        Set<String> flags = new HashSet<>();
        Map<String, String> values = new LinkedHashMap<>();
        for (int i = 2; i < args.length; i++) {
            String argument = args[i];
            if (switches.contains(argument) && flags.add(argument)) continue;
            if (withValue.contains(argument) && !values.containsKey(argument)
                    && i + 1 < args.length && !args[i + 1].startsWith("--")) {
                values.put(argument, args[++i]);
                continue;
            }
            throw new IllegalArgumentException("invalid, duplicate, or incomplete land option: " + argument);
        }
        boolean pullRequest = flags.contains("--pull-request") || flags.contains("--pr");
        boolean push = pullRequest || flags.contains("--push");
        String bodyFile = values.get("--body-file");
        String messageFile = values.get("--message-file");
        String bundle = values.get("--emit-bundle");
        String snapshot = values.get("--pr-snapshot");
        Integer updatePr = values.containsKey("--update-pr") ? GithubPullRequests.number(values.get("--update-pr")) : null;
        String expectedHead = values.get("--expect-head");
        if (expectedHead != null && (updatePr == null || !GithubPullRequests.sha(expectedHead))) {
            throw new IllegalArgumentException("--expect-head needs --update-pr and a full lowercase GitHub head SHA");
        }
        if (updatePr != null && (pullRequest || values.containsKey("--title") || bodyFile != null)) {
            throw new IllegalArgumentException("--update-pr cannot be combined with PR creation options");
        }
        if (bundle != null && (updatePr == null || push)) {
            throw new IllegalArgumentException("--emit-bundle requires --update-pr and cannot be combined with --push");
        }
        if (updatePr != null && (push || bundle != null) && expectedHead == null) {
            throw new IllegalArgumentException("updating or exporting a PR branch requires --expect-head SHA");
        }
        boolean commit = push || bundle != null || flags.contains("--commit");
        String type = values.getOrDefault("--type", "feat");
        if (!COMMIT_TYPES.contains(type)) {
            throw new IllegalArgumentException(
                    "--type must be feat, fix, docs, chore, refactor, test or perf, not '" + type + "'");
        }
        return new Options(args[1], commit, push, pullRequest,
                values.get("--title"),
                bodyFile == null ? null : Path.of(bodyFile),
                messageFile == null ? null : Path.of(messageFile),
                values.get("--base"), values.get("--remote"), type, updatePr, expectedHead,
                bundle == null ? null : Path.of(bundle), snapshot == null ? null : Path.of(snapshot));
    }

    public Outcome run(Options options) throws Exception {
        return run(options, new ConfigLoader().findProjectRoot(Path.of(".")));
    }

    public Outcome run(Options options, Path root) throws Exception {
        GitRepository git = new GitRepository(root, processes);
        ApprovalStore decisions = new ApprovalStore(root);

        HumanDecision decision;
        try {
            decision = decisions.read(options.runId());
        } catch (IOException unknown) {
            return refuse("unknown_run", root, "no decision exists for run " + options.runId()
                    + "; land acts on an acceptance, and there is none");
        }
        if (decision.state() != HumanDecision.State.RESOLVED || !"accept".equals(decision.decision())) {
            return refuse("not_accepted", root, "run " + options.runId() + " is "
                    + decision.state().jsonValue()
                    + (decision.decision() == null ? "" : " as '" + decision.decision() + "'")
                    + ". Land acts only on an accepted candidate: record one with "
                    + "`oseer approve " + options.runId() + " --decision accept`.");
        }

        Map<String, Object> report = new RunReport(processes).of(root, options.runId());
        if (!(report.get("diff_base_commit") instanceof String diffBase)) {
            return refuse("candidate_unverifiable", root,
                    "the run summary has no diff_base_commit, so what was accepted cannot be identified");
        }
        if (!git.sourceFingerprint(diffBase).equals(decision.candidateFingerprint())) {
            return refuse("candidate_changed", root, "the worktree no longer matches the candidate "
                    + "that was accepted. Landing it would push something nobody said yes to; "
                    + "run the task again and accept the result.");
        }

        String branch = currentBranch(root);
        if (branch == null) {
            return refuse("detached_head", root, "HEAD is detached, so there is no branch to push");
        }
        ProjectConfig.Land land = new ConfigLoader().load(root,
                        dev.oseer.config.ContractRef.selector(root, options.runId(), String.valueOf(report.get("task_id"))))
                .project().land();

        String remote = options.remote() != null ? options.remote() : land.remote();
        GithubPullRequests.PullRequest existingPr = null;
        if (options.updatePr() != null) {
            try {
                GithubPullRequests.Remote prRemote = github.remote(root, remote);
                existingPr = options.prSnapshot() == null
                        ? github.read(root, prRemote, options.updatePr())
                        : github.readSnapshot(root, prRemote, options.updatePr(), options.prSnapshot());
                remote = prRemote.name();
                prUpdater.validateUpdate(root, existingPr, options, branch, diffBase,
                        options.base() != null ? options.base() : land.base(), commitSha(root));
            } catch (GithubPullRequests.Refused refused) {
                return refuse(refused.code, root, refused.getMessage());
            }
        }
        if (remote == null && (options.push() || options.pullRequest())) {
            List<String> remotes = remotes(root);
            if (remotes.size() == 1) {
                remote = remotes.get(0);
            } else if (remotes.isEmpty()) {
                return refuse("no_remote", root, "this repository has no remote, so there is "
                        + "nowhere to push. The commit step still works: re-run with --commit.");
            } else {
                return refuse("remote_ambiguous", root, "this repository has several remotes "
                        + remotes + ". Name one with --remote, or set land.remote in "
                        + ".oseer/project.yaml — picking one would be choosing where your work goes.");
            }
        }
        String target = options.base() != null ? options.base()
                : land.base() != null ? land.base()
                : existingPr != null ? existingPr.base() : defaultBranch(root, remote);
        if (branch.equals(target)) {
            return refuse("refuses_default_branch", root, "this worktree is on '" + branch
                    + "', which is the branch a pull request would target. Landing here would be a "
                    + "merge with extra steps; work on a branch of your own.");
        }

        List<String> accepted = sourcePaths(report);
        if (accepted.isEmpty()) {
            return refuse("nothing_to_land", root, "the accepted run changed no source file");
        }
        Set<String> uncommitted = git.changedPaths();
        List<String> paths = accepted.stream().filter(uncommitted::contains).toList();
        if (existingPr != null && !paths.isEmpty() && !existingPr.headSha().equals(commitSha(root))) {
            return refuse("pr_update_requires_single_commit", root, LandPrUpdater.SINGLE_UPDATE_COMMIT);
        }
        List<String> alreadyCommitted = accepted.stream().filter(path -> !uncommitted.contains(path)).toList();
        List<String> leftStaged = stagedPaths(git).stream().filter(path -> !accepted.contains(path)).toList();
        List<String> toStage = paths.isEmpty() ? List.of() : stageable(git, root, paths);

        String message = options.messageFile() != null
                ? Files.readString(options.messageFile(), StandardCharsets.UTF_8)
                : commitMessage(report, options.type());
        String title = options.title() != null ? options.title() : LandMessageFormatter.firstLine(message);
        String body = existingPr != null ? null : options.bodyFile() != null
                ? Files.readString(options.bodyFile(), StandardCharsets.UTF_8)
                : LandMessageFormatter.pullRequestBody(root, report);

        Map<String, Object> result = buildBaseResult(options, root, branch, remote, target, decision,
                paths, alreadyCommitted, leftStaged, message, title, existingPr, toStage, land);

        Path refusals = decisions.decisionPath(options.runId()).resolveSibling(REFUSED_COMMITS_FILE);
        List<String> refusedInHistory = refusedInHistory(root, refusals);
        if (!refusedInHistory.isEmpty()) result.put("refused_commits_in_history", refusedInHistory);

        if (!options.commit()) {
            result.put("ok", true);
            result.put("code", "planned");
            result.put("next", existingPr == null
                    ? "re-run with --commit, --push or --pull-request to carry it out"
                    : "re-run with --push --expect-head " + existingPr.headSha()
                            + " to update this PR, or use --emit-bundle FILE with the same --expect-head to export");
            return new Outcome(true, "planned", result);
        }

        if (!refusedInHistory.isEmpty()) {
            result.put("ok", false);
            result.put("code", "refused_commit_in_history");
            result.put("message", "HEAD still contains " + LandMessageFormatter.joinEnglish(refusedInHistory)
                    + ", which an earlier `oseer land` for this run made and refused. Nothing was committed or "
                    + "pushed. Inspect it, undo it (`git reset --soft " + refusedInHistory.get(0)
                    + "~1` for the most recent one), and land again.");
            return new Outcome(false, "refused_commit_in_history", result);
        }

        Outcome commitFailure = createAndVerifyCommit(root, git, paths, toStage, message, refusals, result);
        if (commitFailure != null) return commitFailure;

        if (existingPr != null && (options.push() || options.bundleFile() != null)) {
            return prUpdater.update(root, git, decision, existingPr, options, accepted, diffBase, result,
                    commitSha(root), currentBranch(root));
        }

        if (!options.push()) {
            String code = paths.isEmpty() ? "already_committed" : "committed";
            result.put("ok", true);
            result.put("code", code);
            result.put("next", existingPr == null ? "re-run with --push or --pull-request"
                    : "re-run with --push --expect-head " + existingPr.headSha() + " to update this PR");
            return new Outcome(true, code, result);
        }

        ProcessRunner.Result pushed = processes.run(List.of("git", "push", "-u", remote, branch), root, PUSH_TIMEOUT);
        if (!pushed.ok()) return failed(result, "git_push_failed", pushed);
        result.put("pushed", true);

        if (!options.pullRequest()) {
            result.put("ok", true);
            result.put("code", "pushed");
            result.put("next", "open the pull request yourself, or re-run with --pull-request");
            return new Outcome(true, "pushed", result);
        }
        return openPullRequest(root, land, remote, branch, target, title, body, result);
    }

    // ---- Public & package-private compatibility facades ----

    public static String commitMessage(Map<String, Object> report, String type) {
        return LandMessageFormatter.commitMessage(report, type);
    }

    public static String subjectFor(String type, String taskId, String goal) {
        return LandMessageFormatter.subjectFor(type, taskId, goal);
    }

    public static String checksFrom(Map<String, Object> report) {
        return LandMessageFormatter.checksFrom(report);
    }

    static List<String> updatePushCommand(String url, String branch, String expected, String candidate) {
        return LandPrUpdater.updatePushCommand(url, branch, expected, candidate);
    }

    // ---- Internal git & commit mechanics ----

    private Map<String, Object> buildBaseResult(
            Options options, Path root, String branch, String remote, String target,
            HumanDecision decision, List<String> paths, List<String> alreadyCommitted,
            List<String> leftStaged, String message, String title,
            GithubPullRequests.PullRequest existingPr, List<String> toStage, ProjectConfig.Land land) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("run_id", options.runId());
        result.put("project", root.toString());
        result.put("branch", branch);
        result.put("remote", remote);
        result.put("base", target);
        result.put("accepted_by", decision.actor());
        result.put("accepted_at", decision.updatedAt().toString());
        result.put("paths", paths);
        if (!alreadyCommitted.isEmpty()) result.put("already_committed", alreadyCommitted);
        if (!leftStaged.isEmpty()) result.put("left_staged", leftStaged);
        result.put("commit_message", message);
        if (existingPr == null) {
            result.put("pull_request_title", title);
        } else {
            result.put("pull_request", existingPr.view());
            result.put("pr_metadata_source", options.prSnapshot() == null ? "github" : "snapshot");
        }
        result.put("would_run", LandMessageFormatter.plan(
                paths, toStage, branch, remote, target, land, title, options, existingPr));
        result.put("lands", false);
        result.put("note", "a pull request is a request; nothing is merged by this command");
        return result;
    }

    private Outcome createAndVerifyCommit(Path root, GitRepository git, List<String> paths,
                                          List<String> toStage, String message, Path refusals,
                                          Map<String, Object> result) throws IOException, InterruptedException {
        if (paths.isEmpty()) {
            result.put("committed", null);
            return null;
        }
        if (!toStage.isEmpty()) {
            ProcessRunner.Result staged = processes.run(LandMessageFormatter.addCommand(toStage), root, GIT_TIMEOUT);
            if (!staged.ok()) return failed(result, "git_add_failed", staged);
        }
        Map<String, String> intended = entries(git.git(indexCommand(paths)), true);
        Path messageOnDisk = Files.createTempFile("oseer-commit-", ".txt");
        ProcessRunner.Result committed;
        try {
            Files.writeString(messageOnDisk, message, StandardCharsets.UTF_8);
            committed = processes.run(LandMessageFormatter.commitCommand(messageOnDisk.toString(), paths),
                    root, GIT_TIMEOUT);
        } finally {
            Files.deleteIfExists(messageOnDisk);
        }
        if (!committed.ok()) return failed(result, "git_commit_failed", committed);
        String sha = commitSha(root);
        result.put("committed", sha);

        List<String> landed = committedPaths(git);
        if (!new HashSet<>(landed).equals(new HashSet<>(paths))) {
            result.put("committed_paths", landed);
            recordRefusal(refusals, sha, "commit_differs_from_plan");
            result.put("ok", false);
            result.put("code", "commit_differs_from_plan");
            result.put("message", "commit " + sha + " holds " + landed + ", not the accepted "
                    + paths + "; a commit hook probably staged more. Nothing was pushed, and "
                    + "land will not push while this commit is in HEAD's history. Inspect it, "
                    + "and undo it with `git reset --soft HEAD~1` if it is wrong.");
            return new Outcome(false, "commit_differs_from_plan", result);
        }

        Map<String, String> committedEntries = entries(git.git(treeCommand(paths)), false);
        List<String> altered = new ArrayList<>();
        for (String path : paths) {
            if (!Objects.equals(intended.get(path), committedEntries.get(path))) altered.add(path);
        }
        if (!altered.isEmpty()) {
            result.put("altered_paths", altered);
            recordRefusal(refusals, sha, "commit_differs_from_accepted");
            result.put("ok", false);
            result.put("code", "commit_differs_from_accepted");
            result.put("message", "commit " + sha + " holds " + LandMessageFormatter.joinEnglish(altered)
                    + " with content or a mode other than the accepted one; a commit hook probably rewrote and "
                    + "restaged it. Nothing was pushed, and land will not push while this commit "
                    + "is in HEAD's history. Inspect it, and undo it with `git reset --soft HEAD~1`; "
                    + "a change the hook makes is a new candidate to run and accept.");
            return new Outcome(false, "commit_differs_from_accepted", result);
        }
        return null;
    }

    private Outcome openPullRequest(Path root, ProjectConfig.Land land, String remote, String branch,
                                    String target, String title, String body, Map<String, Object> result)
            throws IOException, InterruptedException {
        if (!land.opensRequests()) {
            result.put("ok", false);
            result.put("code", "no_pull_request_command");
            result.put("message", "the branch is pushed, but this project declares no way to "
                    + "open a request. Overseer knows git, not your forge. Add land.pull_request "
                    + "to .oseer/project.yaml as argv, for example: " + suggestion(root, remote));
            return new Outcome(false, "no_pull_request_command", result);
        }
        Path bodyOnDisk = Files.createTempFile("oseer-pr-", ".md");
        Files.writeString(bodyOnDisk, body, StandardCharsets.UTF_8);
        try {
            List<String> command = LandMessageFormatter.render(land.pullRequest(), remote, branch, target,
                    title, bodyOnDisk.toString());
            result.put("pull_request_command", command);
            ProcessRunner.Result opened = processes.run(command, root, PUSH_TIMEOUT);
            if (!opened.ok()) return failed(result, "pull_request_failed", opened);
            result.put("pull_request", opened.stdout().strip());
        } finally {
            Files.deleteIfExists(bodyOnDisk);
        }
        result.put("ok", true);
        result.put("code", "pull_request_opened");
        result.put("next", "review and merge it yourself; Overseer merges nothing");
        return new Outcome(true, "pull_request_opened", result);
    }

    private static List<String> sourcePaths(Map<String, Object> report) {
        List<String> paths = new ArrayList<>();
        for (String path : Maps.stringListOf(report.get("changed_files"))) {
            if (path.equals(OverseerTree.DIRECTORY) || path.startsWith(OverseerTree.DIRECTORY + "/")) continue;
            paths.add(path);
        }
        return List.copyOf(paths);
    }

    private static List<String> stageable(GitRepository git, Path root, List<String> paths)
            throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of("--literal-pathspecs", "ls-files", "-z", "--"));
        command.addAll(paths);
        Set<String> indexed = new HashSet<>(nulSeparated(git.git(command)));
        return paths.stream()
                .filter(path -> indexed.contains(path)
                        || Files.exists(root.resolve(path), LinkOption.NOFOLLOW_LINKS))
                .toList();
    }

    private static List<String> indexCommand(List<String> paths) {
        List<String> command = new ArrayList<>(List.of("--literal-pathspecs", "ls-files", "-s", "-z", "--"));
        command.addAll(paths);
        return command;
    }

    private static List<String> treeCommand(List<String> paths) {
        List<String> command = new ArrayList<>(List.of("--literal-pathspecs", "ls-tree", "-r", "-z", "HEAD", "--"));
        command.addAll(paths);
        return command;
    }

    private static Map<String, String> entries(ProcessRunner.Result listing, boolean index) {
        Map<String, String> entries = new LinkedHashMap<>();
        for (String record : listing.stdout().split("\0", -1)) {
            int tab = record.indexOf('\t');
            if (tab < 0) continue;
            String[] fields = record.substring(0, tab).trim().split("\\s+");
            if (fields.length < 3) continue;
            entries.put(record.substring(tab + 1), fields[0] + " " + (index ? fields[1] : fields[2]));
        }
        return entries;
    }

    private List<String> refusedInHistory(Path root, Path refusals) throws IOException, InterruptedException {
        if (!Files.isRegularFile(refusals)) return List.of();
        List<String> inHistory = new ArrayList<>();
        for (Map<String, Object> row : Maps.mapListOf(
                Json.parseObject(Files.readString(refusals, StandardCharsets.UTF_8)).get("refused_commits"))) {
            if (!(row.get("commit") instanceof String sha)) continue;
            ProcessRunner.Result ancestor = processes.run(
                    List.of("git", "merge-base", "--is-ancestor", sha, "HEAD"), root, GIT_TIMEOUT);
            if (ancestor.exitCode() == 0 && !inHistory.contains(sha)) inHistory.add(0, sha);
        }
        return List.copyOf(inHistory);
    }

    private static void recordRefusal(Path refusals, String sha, String code) throws IOException {
        Map<String, Object> record = Files.isRegularFile(refusals)
                ? Json.parseObject(Files.readString(refusals, StandardCharsets.UTF_8))
                : new LinkedHashMap<>();
        List<Object> rows = new ArrayList<>(Maps.listOf(record.get("refused_commits")));
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("commit", sha);
        row.put("code", code);
        row.put("at", Instant.now().toString());
        rows.add(row);
        record.put("refused_commits", rows);
        Files.writeString(refusals, Json.writePretty(record), StandardCharsets.UTF_8);
    }

    private static List<String> stagedPaths(GitRepository git) throws IOException, InterruptedException {
        return nulSeparated(git.git(List.of("diff", "--cached", "--name-only", "-z", "--no-renames", "HEAD", "--")));
    }

    private static List<String> committedPaths(GitRepository git) throws IOException, InterruptedException {
        return nulSeparated(git.git(List.of("diff-tree", "-r", "--no-commit-id", "--name-only", "-z",
                "--no-renames", "HEAD")));
    }

    private static List<String> nulSeparated(ProcessRunner.Result result) {
        List<String> paths = new ArrayList<>();
        for (String path : result.stdout().split("\0", -1)) {
            if (!path.isBlank()) paths.add(path);
        }
        return List.copyOf(paths);
    }

    private List<String> remotes(Path root) throws IOException, InterruptedException {
        ProcessRunner.Result result = processes.run(List.of("git", "remote"), root, GIT_TIMEOUT);
        if (!result.ok()) return List.of();
        List<String> names = new ArrayList<>();
        for (String line : result.stdout().split("\\R")) {
            String name = line.strip();
            if (!name.isEmpty()) names.add(name);
        }
        return List.copyOf(names);
    }

    private String suggestion(Path root, String remote) {
        String url = "";
        try {
            ProcessRunner.Result result = processes.run(
                    List.of("git", "remote", "get-url", remote), root, GIT_TIMEOUT);
            if (result.ok()) url = result.stdout().strip().toLowerCase(Locale.ROOT);
        } catch (IOException | InterruptedException noRemote) {
            Preconditions.restoreInterrupt(noRemote);
            LOG.debug("Unable to read git remote URL for " + remote, noRemote);
        }
        String tool = url.contains("gitlab") ? "glab\", \"mr\", \"create"
                : url.contains("gitea") || url.contains("codeberg") ? "tea\", \"pr\", \"create"
                : "gh\", \"pr\", \"create";
        return "land:\n  pull_request: [\"" + tool + "\", \"--base\", \"{{base}}\", "
                + "\"--head\", \"{{branch}}\", \"--title\", \"{{title}}\", "
                + "\"--body-file\", \"{{body_file}}\"]";
    }

    private String currentBranch(Path root) throws IOException, InterruptedException {
        ProcessRunner.Result result = processes.run(
                List.of("git", "rev-parse", "--abbrev-ref", "HEAD"), root, GIT_TIMEOUT);
        String branch = result.ok() ? result.stdout().strip() : "";
        return branch.isEmpty() || "HEAD".equals(branch) ? null : branch;
    }

    private String commitSha(Path root) throws IOException, InterruptedException {
        ProcessRunner.Result result = processes.run(List.of("git", "rev-parse", "HEAD"), root, GIT_TIMEOUT);
        return result.ok() ? result.stdout().strip() : null;
    }

    private String defaultBranch(Path root, String remote) throws IOException, InterruptedException {
        if (remote == null) return "main";
        ProcessRunner.Result head = processes.run(
                List.of("git", "symbolic-ref", "--short", "refs/remotes/" + remote + "/HEAD"),
                root, GIT_TIMEOUT);
        if (head.ok() && !head.stdout().isBlank()) {
            String name = head.stdout().strip();
            int slash = name.lastIndexOf('/');
            return slash < 0 ? name : name.substring(slash + 1);
        }
        return "main";
    }

    private Outcome refuse(String code, Path root, String message) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("ok", false);
        report.put("code", code);
        report.put("project", root.toString());
        report.put("message", message);
        report.put("lands", false);
        return new Outcome(false, code, report);
    }

    private Outcome failed(Map<String, Object> report, String code, ProcessRunner.Result result) {
        report.put("ok", false);
        report.put("code", code);
        report.put("command", result.command());
        report.put("exit_code", (long) result.exitCode());
        report.put("stderr", result.stderr().strip());
        report.put("stdout", result.stdout().strip());
        return new Outcome(false, code, report);
    }
}
