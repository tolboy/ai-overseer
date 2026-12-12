package dev.oseer;

import dev.oseer.approval.ApprovalStore;
import dev.oseer.approval.HumanDecision;
import dev.oseer.dashboard.Dashboard;
import dev.oseer.dashboard.RunLauncher;
import dev.oseer.json.Json;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** The browser starts runs only from a previewed, confirmed plan, in a git repository's top. */
public final class RunLauncherTest implements Suite {
    public String name() { return "run-launcher"; }

    static final String FAKE = """
            log="$1"; worktree="$2"; shift 2
            printf '%s\\n' "$*" >> "$log"
            rid=""; prev=""
            for a in "$@"; do if [ "$prev" = "--run-id" ]; then rid="$a"; fi; prev="$a"; done
            echo "run   $rid" >&2
            echo "plan  implement -> review" >&2
            echo "bound 3 vendor call(s)" >&2
            echo "vendor said api_key=sk-abcdefghijklmnop" >&2
            if [ "$1" = do ]; then
                printf '%s' "$worktree" > "$OSEER_UI_WORKTREE_FILE"
                cd "$worktree" || exit 4
            fi
            case "$*" in *broken*) echo '{"ok":false,"reason":"bad_contract","message":"api_key=sk-abcdefghijklmnop"}'; exit 1;; esac
            case "$*" in *changes*) echo '# changed during preview' >> .oseer/tasks/changes.yaml;; esac
            case "$*" in *--dry-run*) mkdir -p ".oseer/runs/$rid" ".oseer/runs/$rid--implementer-0";;
                *stops*) echo '{"ok":false,"reason":"vendor_protocol_failed"}'; exit 1;;
                *slow*) sleep 30;; esac
            if [ "$1" = approve ]; then
                case "$*" in
                  *"--decision replan"*) echo '{"ok":true,"next_run":{"ok":false,"started":true,"run_id":"run-replanned","reason":"plan_review_findings_remain"}}';;
                  *) echo '{"ok":true,"code":"decision_recorded"}';;
                esac
                exit 0
            fi
            case "$*" in *wouldstop*) echo '{"ok":true,"reason":"done","would_stop":"the plan would stop before any vendor","cast":[{"stage":"review","profile":"other","unresolved":"missing"}]}'; exit 0;; esac
            case "$*" in *budgetshort*) echo '{"ok":true,"reason":"dry_run","budget_plan":{"requested_cap":6,"minimum_success_calls":7,"sufficient_for_success":false},"cast":[{"stage":"implement","profile":"codex-implement"}]}'; exit 0;; esac
            case "$*" in *routingwarn*) echo '{"ok":true,"reason":"done","routing_warning":"independent_review_unavailable","resolution":"live routing can pick another vendor","cast":[{"stage":"review","profile":"codex-review","model":"sonnet"}]}'; exit 0;; esac
            case "$*" in *unresolved*) echo '{"ok":true,"reason":"done","cast":[{"stage":"review","profile":"codex-review","unresolved":"the profile is missing"},{"stage":"implement","effort":"high"}]}'; exit 0;; esac
            case "$*" in *bothbad*) echo '{"ok":true,"reason":"done","cast":[{"stage":"review","unresolved":"the profile is missing"},{"stage":"implement","profile":"codex-implement","model":"opus"}]}'; exit 0;; esac
            echo "home $OSEER_CONFIG_HOME" >&2
            # The preview refuses a selected stage the dry run does not account for.
            # This stub honours the use and effort the launcher test sends.
            echo '{"ok":true,"reason":"done","run_id":"'$rid'","cast":[{"stage":"review","profile":"codex-review"},{"stage":"implement","effort":"high"}]}'
            """;

    public void run(Check check) throws Exception {
        Path scratch = Files.createTempDirectory("oseer-run-launcher-");
        Path home = scratch.resolve("home"), repo = scratch.resolve("repo"), plain = scratch.resolve("plain");
        Files.createDirectories(home);
        Files.createDirectories(repo.resolve(".oseer/tasks"));
        Files.createDirectories(repo.resolve("src"));
        Files.createDirectories(plain);
        Files.writeString(repo.resolve(".oseer/tasks/hello.yaml"), "id: hello\n");
        Files.writeString(repo.resolve(".oseer/tasks/slow.yaml"), "id: slow\n");
        Files.writeString(repo.resolve(".oseer/tasks/stops.yaml"), "id: stops\n");
        Files.writeString(repo.resolve(".oseer/tasks/broken.yaml"), "id: broken\n");
        Files.writeString(repo.resolve(".oseer/tasks/changes.yaml"), "id: changes\n");
        git(repo, "init", "-q");
        git(repo, "-c", "user.email=t@example.invalid", "-c", "user.name=t", "commit", "-q", "--allow-empty", "-m", "init");
        Path worktree = scratch.resolve("worktree");
        git(repo, "worktree", "add", "--detach", worktree.toString());
        Path script = scratch.resolve("fake-oseer.sh"), log = scratch.resolve("argv.log");
        Files.writeString(script, FAKE);
        List<String> fake = List.of("sh", script.toString(), log.toString(), worktree.toString());
        RunLauncher launcher = new RunLauncher(home, repo, fake);

        // The target is shown before anything starts, and only a repository's top is accepted.
        check.rejects("a relative path is refused", "absolute", () -> launcher.inspect(Map.of("project", "repo")));
        check.rejects("a missing directory is refused", "no such directory", () -> launcher.inspect(Map.of("project", scratch.resolve("nope").toString())));
        check.rejects("a directory outside git is refused", "not a git repository", () -> launcher.inspect(Map.of("project", plain.toString())));
        try { launcher.inspect(Map.of("project", repo.resolve("src").toString())); check.that("a subdirectory is refused", false); }
        catch (RunLauncher.Refused refused) {
            check.eq("a subdirectory is refused by code", "project_not_repo_root", refused.code());
            check.eq("the refusal names only the top folder, the page says the rest", repo.toRealPath().toString(), refused.getMessage());
        }
        for (String inner : List.of(".git", ".git/refs")) {
            try { launcher.inspect(Map.of("project", repo.resolve(inner).toString())); check.that(inner + " is refused", false); }
            catch (RunLauncher.Refused refused) {
                check.eq(inner + " is refused like any folder inside the repository", "project_not_repo_root", refused.code());
                check.eq(inner + " names the top folder", repo.toRealPath().toString(), refused.getMessage());
            }
        }
        try { launcher.inspect(Map.of("project", repo.resolve(".oseer/tasks").toString())); check.that("a folder inside .oseer is refused", false); }
        catch (RunLauncher.Refused refused) {
            check.eq("a folder inside .oseer is called Overseer's own", "project_inside_oseer", refused.code());
        }
        Map<String, Object> inspected = launcher.inspect(Map.of("project", repo.toString()));
        check.eq("inspect names the repository", repo.toRealPath().toString(), inspected.get("project"));
        check.eq("inspect lists its task contracts", List.of("broken", "changes", "hello", "slow", "stops"), inspected.get("tasks"));
        check.that("inspect shows the branch and HEAD", inspected.get("branch") != null && inspected.get("head") != null);
        check.eq("an empty project means the dashboard's own", repo.toRealPath().toString(), launcher.inspect(Map.of()).get("project"));

        // The browser sends fields; each is validated before it becomes an argument.
        check.rejects("do needs a goal", "goal", () -> launcher.preview(Map.of("kind", "do", "params", Map.of())));
        check.rejects("a call cap above 50 is refused", "max_role_runs", () -> launcher.preview(Map.of("kind", "do",
                "params", Map.of("goal", "x", "max_role_runs", 99))));
        check.rejects("an unknown mode is refused", "mode", () -> launcher.preview(Map.of("kind", "do",
                "params", Map.of("goal", "x", "mode", "yolo"))));
        check.rejects("a vendor override must name a stage and a profile", "use", () -> launcher.preview(Map.of("kind", "run",
                "params", Map.of("task", "hello", "use", Map.of("review", "x; rm -rf /")))));
        check.rejects("run needs a known task", "task", () -> launcher.preview(Map.of("kind", "run", "params", Map.of("task", "nope"))));
        check.rejects("only do and run are previewed", "kind", () -> launcher.preview(Map.of("kind", "land", "params", Map.of())));
        check.that("invalid previews do not create a scratch directory", !Files.exists(home.resolve("ui-jobs/previews")));
        invalidPreviewsWithBlockedScratch(check, scratch.resolve("blocked-home"), repo, fake);
        Map<String, Object> broken = launcher.preview(Map.of("kind", "run", "params", Map.of("task", "broken")));
        check.eq("a failed dry run is reported", false, broken.get("ok"));
        check.that("a failed dry run is not startable", !broken.containsKey("preview_id"));
        check.eq("a failed dry run explains its reason", "bad_contract", broken.get("dry_run_reason"));
        check.that("a failed dry run masks quoted credentials", !String.valueOf(broken.get("dry_run_message")).contains("sk-abcdefghijklmnop"));
        check.rejects("a task edited while the preview runs is refused", "changed since the preview",
                () -> launcher.preview(Map.of("kind", "run", "params", Map.of("task", "changes"))));

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("goal", "Сделай кнопку синей; it's \"quoted\"");
        params.put("mode", "quick");
        params.put("risk", "low");
        params.put("max_role_runs", 3);
        params.put("max_cost_usd", "0.5");
        params.put("draft_only", true);
        params.put("use", Map.of("review", "codex-review"));
        params.put("effort", Map.of("implement", "high"));
        Map<String, Object> preview = launcher.preview(Map.of("kind", "do", "params", params));
        String argv = Files.readString(log);
        check.contains("the preview is a dry run", argv, "--dry-run");
        check.contains("the goal travels in a file, not on the command line", argv, "--goal-file");
        check.that("so the goal text is not an argument", !argv.contains("синей"));
        check.contains("the call cap is passed", argv, "--max-role-runs 3");
        check.contains("the spend threshold is passed", argv, "--max-cost-usd 0.5");
        check.contains("the vendor override is passed", argv, "--use review=codex-review");
        check.contains("the effort override is passed", argv, "--effort implement=high");
        check.contains("draft-only is passed", argv, "--draft-only");
        check.contains("the job never waits on a terminal gate", argv, "--no-wait-for-gate");
        check.that("the dry run accounts for the pinned stages", !preview.containsKey("model_drift"));
        check.that("the preview has an id to start", preview.get("preview_id") instanceof String);
        try (var left = Files.list(worktree.resolve(".oseer/runs"))) {
            check.eq("the isolated dry run leaves no run or step directories behind", List.of(), left.map(p -> p.getFileName().toString()).toList());
        }
        check.contains("the plan shows the narrated bound", String.valueOf(preview.get("plan")), "bound 3 vendor call(s)");
        check.that("the plan masks a quoted key", !String.valueOf(preview.get("plan")).contains("sk-abcdefghijklmnop"));
        check.contains("the plan runs with the server's configuration home", String.valueOf(preview.get("plan")), home.toString());
        Path worktreeTasks = Files.createDirectories(worktree.resolve(".oseer/tasks"));
        Files.writeString(worktreeTasks.resolve("changes.yaml"), "id: changes\n");
        check.rejects("a reused isolated checkout edited during preview is refused", "changed since the preview",
                () -> launcher.preview(Map.of("kind", "do", "params", Map.of("goal", "test", "task_id", "changes"))));

        // The start names the preview, carries the confirmation, and finds nothing moved.
        check.rejects("a start without confirmation is refused", "confirm", () -> launcher.start(Map.of("preview_id", preview.get("preview_id"))));
        check.rejects("an unknown preview is refused", "preview again", () -> launcher.start(Map.of("preview_id", "nope", "confirm", true)));
        Map<String, Object> stale = launcher.preview(Map.of("kind", "run", "params", Map.of("task", "hello")));
        Files.writeString(repo.resolve(".oseer/tasks/hello.yaml"), "id: hello\n# edited\n");
        check.rejects("a task edited after the preview is refused", "changed since the preview",
                () -> launcher.start(Map.of("preview_id", stale.get("preview_id"), "confirm", true)));
        check.rejects("a refused preview cannot be reused", "preview again",
                () -> launcher.start(Map.of("preview_id", stale.get("preview_id"), "confirm", true)));

        Map<String, Object> fresh = launcher.preview(Map.of("kind", "run", "params", Map.of("task", "hello", "no_orca_gate", true)));
        Map<String, Object> started = launcher.start(Map.of("preview_id", fresh.get("preview_id"), "confirm", true));
        String job = String.valueOf(started.get("id"));
        Map<String, Object> done = waitFor(launcher, job);
        check.eq("the job finishes (" + done.get("note") + " exit " + done.get("exit_code") + ")", "finished", done.get("state"));
        check.eq("the job runs under the previewed run id", fresh.get("run_id"), done.get("run_id"));
        check.eq("the job reports the engine's result", true, done.get("result") instanceof Map<?, ?> result ? result.get("ok") : null);
        check.that("the job's narration is redacted", !String.valueOf(done.get("narration")).contains("sk-abcdefghijklmnop"));
        check.that("a real start is not a dry run", !Files.readAllLines(log).getLast().contains("--dry-run"));
        check.contains("the Orca gate switch reaches the engine", Files.readAllLines(log).getLast(), "--no-orca-gate");
        check.contains("a launcher run returns control at a gate", Files.readAllLines(log).getLast(), "--no-wait-for-gate");
        check.rejects("a preview starts once", "preview again", () -> launcher.start(Map.of("preview_id", fresh.get("preview_id"), "confirm", true)));

        Map<String, Object> stopsPlan = launcher.preview(Map.of("kind", "run", "params", Map.of("task", "stops")));
        String stoppingRun = String.valueOf(stopsPlan.get("run_id"));
        ApprovalStore approval = new ApprovalStore(repo);
        HumanDecision stoppedDecision = approval.createFailure(stoppingRun, "stops", "vendor_protocol_failed",
                repo.resolve(".oseer/runs").resolve(stoppingRun).resolve("task-run.json"), null);
        Map<String, Object> stopped = waitFor(launcher, String.valueOf(launcher.start(Map.of("preview_id", stopsPlan.get("preview_id"), "confirm", true)).get("id")));
        check.eq("a run with a pending decision stops", "stopped", stopped.get("state"));
        check.eq("a job list row says whether it waits for a person", true, launcher.jobs().get(0).get("waiting"));
        check.eq("the job exposes the decision revision", stoppedDecision.updatedAt().toString(),
                stopped.get("decision") instanceof Map<?, ?> decision ? decision.get("updated_at") : null);

        // One job per project; cancel stops it.
        Map<String, Object> slowPlan = launcher.preview(Map.of("kind", "run", "params", Map.of("task", "slow")));
        Map<String, Object> slow = launcher.start(Map.of("preview_id", slowPlan.get("preview_id"), "confirm", true));
        Map<String, Object> second = launcher.preview(Map.of("kind", "run", "params", Map.of("task", "hello")));
        check.eq("the preview says the project is busy", true, second.get("busy"));
        check.rejects("a second job in the same project is refused", "still running",
                () -> launcher.start(Map.of("preview_id", second.get("preview_id"), "confirm", true)));
        long before = System.nanoTime();
        launcher.cancel(Map.of("job", slow.get("id")));
        Map<String, Object> cancelled = waitFor(launcher, String.valueOf(slow.get("id")));
        check.eq("cancel stops the job", "cancelled", cancelled.get("state"));
        check.that("cancel does not wait for the job to finish on its own", System.nanoTime() - before < 15_000_000_000L);
        check.eq("the job list shows every job", 3, launcher.jobs().size());
        check.rejects("an unknown job is refused", "no such job", () -> launcher.job("job-nope"));

        Path prior = Files.createDirectories(repo.resolve(".oseer/runs/run--earlier"));
        Files.writeString(prior.resolve("task-run.json"), "{}");
        Map<String, Object> attached = launcher.attach(Map.of("project", repo.toString(), "run_id", "run--earlier"));
        check.eq("a run started elsewhere can be attached", "run--earlier", attached.get("run_id"));
        check.eq("attaching runs nothing", "finished", attached.get("state"));
        check.rejects("an unknown run cannot be attached", "no such run", () -> launcher.attach(Map.of("project", repo.toString(), "run_id", "run-nope")));

        // A restarted dashboard lists the jobs it had and re-attaches to their runs.
        for (int i = 0; i < 100 && Files.readString(home.resolve("ui-jobs").resolve(String.valueOf(slow.get("id"))).resolve(RunLauncher.JOB_RECORD)).contains("\"running\""); i++) Thread.sleep(50);
        RunLauncher restarted = new RunLauncher(home, repo, fake);
        check.eq("a restarted dashboard lists the jobs it had", 4, restarted.jobs().size());
        Map<String, Object> again = restarted.job(job);
        check.eq("a restored job keeps its state", "finished", again.get("state"));
        check.eq("a restored job keeps its run", fresh.get("run_id"), again.get("run_id"));
        check.eq("a restored job reads its result back", true, again.get("result") instanceof Map<?, ?> result ? result.get("ok") : null);
        check.eq("a restored cancel stays cancelled", "cancelled", restarted.job(String.valueOf(slow.get("id"))).get("state"));
        check.eq("a restored job's project still serves its timeline", repo.toRealPath(), restarted.projectOf(job));
        Path record = home.resolve("ui-jobs").resolve(job).resolve(RunLauncher.JOB_RECORD);
        Files.writeString(record, Files.readString(record).replace("\"finished\"", "\"running\""));
        Map<String, Object> interrupted = new RunLauncher(home, repo, fake).job(job);
        check.eq("a job a dead dashboard left running is shown as stopped", "stopped", interrupted.get("state"));
        check.contains("and says why", String.valueOf(interrupted.get("note")), "restarted");
        check.that("the record keeps no argv or goal", !Files.readString(record).contains("--goal-file") && !Files.readString(record).contains("argv"));

        Path blockedHome = scratch.resolve("attach-blocked-home");
        Files.createDirectories(blockedHome);
        Files.writeString(blockedHome.resolve("ui-jobs"), "not a directory");
        try (RunLauncher blocked = new RunLauncher(blockedHome, repo, fake)) {
            try {
                blocked.attach(Map.of("project", repo.toString(), "run_id", "run--earlier"));
                check.that("a failed attachment is refused", false);
            } catch (RunLauncher.Refused refused) {
                check.eq("the attachment is not recorded", "attach_not_saved", refused.code());
                check.eq("and the refusal is a server error", 503, refused.status());
            }
            check.eq("a failed attachment publishes nothing", 0, blocked.jobs().size());
        }

        Map<String, Object> isolatedPlan = launcher.preview(Map.of("kind", "do", "params", params));
        Map<String, Object> doStarted = launcher.start(Map.of("preview_id", isolatedPlan.get("preview_id"), "confirm", true));
        String doJob = String.valueOf(doStarted.get("id"));
        check.eq("the isolated do job reads from the actual checkout", worktree.toRealPath(), launcher.projectOf(doJob));
        check.eq("the isolated job's actions target the actual checkout", worktree.toRealPath().toString(),
                waitFor(launcher, doJob).get("project"));
        check.eq("an isolated job re-attaches to the actual checkout after restart", worktree.toRealPath(),
                new RunLauncher(home, repo, fake).projectOf(doJob));

        // Answers and lands are validated before anything starts.
        check.rejects("an answer needs a pending decision", "no pending decision",
                () -> launcher.answer(Map.of("project", repo.toString(), "run_id", "run-none", "decision", "abort")));
        check.rejects("an answer needs the displayed pending decision revision", "the decision changed",
                () -> launcher.answer(Map.of("project", repo.toString(), "run_id", stoppingRun, "decision", "abort",
                        "expected_updated_at", "stale")));
        try (var supervisor = dev.oseer.dashboard.DecisionPage.supervise(repo, stoppingRun)) {
            check.that("the test owns the terminal supervision lock", supervisor != null);
            check.rejects("a stage override cannot be discarded by a terminal supervisor", "a process is already waiting",
                    () -> launcher.answer(Map.of("project", repo.toString(), "run_id", stoppingRun,
                            "decision", "retry", "confirm", true, "expected_updated_at", stoppedDecision.updatedAt().toString(),
                            "params", Map.of("use", Map.of("implement", "another-writer")))));
        }
        check.rejects("a non-replan answer refuses a bootstrap stage", "not a stage",
                () -> launcher.answer(Map.of("project", repo.toString(), "run_id", stoppingRun,
                        "decision", "retry", "confirm", true,
                        "expected_updated_at", stoppedDecision.updatedAt().toString(),
                        "params", Map.of("use", Map.of("prepare", "plan-alt")))));
        Map<String, Object> retry = launcher.answer(Map.of("project", repo.toString(), "run_id", stoppingRun,
                "decision", "retry", "confirm", true, "note", "--acknowledge-expired",
                "expected_updated_at", stoppedDecision.updatedAt().toString()));
        waitFor(launcher, String.valueOf(retry.get("id")));
        String commands = Files.readString(log);
        check.contains("the continuation returns control at a gate", commands.lines().reduce((a, b) -> b).orElse(""), "--no-wait-for-gate");
        check.contains("notes travel in a file", commands, "--note-file");
        check.that("note text cannot be read as a CLI flag", !commands.contains("--acknowledge-expired"));
        HumanDecision preparation = approval.createPreparationStop("run-prepare", "hello", "plan_review_findings_remain",
                repo.resolve(".oseer/runs/run-prepare/task-run.json"), null);
        Map<String, Object> replan = launcher.answer(Map.of("project", repo.toString(), "run_id", preparation.runId(),
                "decision", "replan", "confirm", true, "expected_updated_at", preparation.updatedAt().toString(),
                "params", Map.of("use", Map.of("prepare", "plan-alt"))));
        Map<String, Object> replanned = waitFor(launcher, String.valueOf(replan.get("id")));
        String replanArgs = Files.readAllLines(log).getLast();
        check.contains("replan is handled by the engine's approval command", replanArgs, "approve run-prepare --decision replan");
        check.contains("replan may pin the prepare stage", replanArgs, "--use prepare=plan-alt");
        check.that("replan does not use the generic start-less approval", !replanArgs.contains("--no-start"));
        check.eq("the replan job follows the engine's actual next run", "run-replanned", replanned.get("run_id"));
        check.eq("the successful approval does not hide a failed replan", "failed", replanned.get("state"));
        HumanDecision expired = new ApprovalStore(repo, Clock.fixed(Instant.EPOCH, ZoneOffset.UTC)).createSuccess(
                "run-expired", "hello", "expired", repo.resolve(".oseer/runs/run-expired/task-run.json"), "candidate", Duration.ofMinutes(1));
        Map<String, Object> expiredAnswer = new LinkedHashMap<>(Map.of("project", repo.toString(), "run_id", expired.runId(),
                "decision", "accept", "expected_updated_at", expired.updatedAt().toString()));
        check.rejects("a browser acceptance of an expired gate needs explicit acknowledgement", "gate expired",
                () -> launcher.answer(expiredAnswer));
        expiredAnswer.put("acknowledge_expired", true);
        Map<String, Object> accepted = launcher.answer(expiredAnswer);
        waitFor(launcher, String.valueOf(accepted.get("id")));
        check.contains("the explicit acknowledgement reaches the engine", Files.readAllLines(log).getLast(), "--acknowledge-expired");
        Map<String, Object> waiver = new LinkedHashMap<>(Map.of("project", repo.toString(), "run_id", stoppingRun,
                "decision", "waive", "expected_updated_at", stoppedDecision.updatedAt().toString()));
        check.rejects("waiving needs the finding's identity", "contract-gap finding", () -> launcher.answer(waiver));
        waiver.put("finding", "CG/Example 42");
        Map<String, Object> waived = launcher.answer(waiver);
        waitFor(launcher, String.valueOf(waived.get("id")));
        check.contains("an actual vendor-named finding reaches the engine", Files.readAllLines(log).getLast(), "--finding CG/Example 42");
        check.rejects("a push needs its own confirmation", "confirm the push",
                () -> launcher.land(Map.of("project", repo.toString(), "run_id", "run-x", "push", true)));

        // Over HTTP every launcher action needs the page token and the page's own origin.
        try (Dashboard server = new Dashboard(repo, 0, null, home, name -> null);
             HttpClient client = HttpClient.newHttpClient()) {
            server.start();
            String base = server.url();
            HttpResponse<String> disabled = post(client, base, "inspect", Map.of(), token(client, base), null);
            check.eq("an embedded dashboard does not launch", 404, disabled.statusCode());
            server.enableLauncher(launcher);
            String token = token(client, base);
            check.eq("no token, no launch", 403, post(client, base, "inspect", Map.of(), null, null).statusCode());
            check.eq("a foreign origin cannot launch", 403, post(client, base, "inspect", Map.of(), token, "https://foreign.invalid").statusCode());
            HttpResponse<String> ok = post(client, base, "inspect", Map.of("project", repo.toString()), token, null);
            check.eq("the page can inspect a project", 200, ok.statusCode());
            check.contains("inspect answers JSON", ok.body(), "\"tasks\"");
            HttpResponse<String> bad = post(client, base, "inspect", Map.of("project", plain.toString()), token, null);
            check.eq("a refusal is a client error", 400, bad.statusCode());
            check.contains("with its code", bad.body(), "project_not_git");
            check.contains("the job list is readable", get(client, base, "api/launch/jobs").body(), job);
            check.eq("a job's view is readable", 200, get(client, base, "api/launch/jobs/" + job).statusCode());
            check.eq("a run of an unknown job's project is not readable", 404, get(client, base, "api/runs/run-x?job=job-nope").statusCode());
            check.contains("the page has the launch tab", get(client, base, "").body(), "id=\"launch-form\"");
        }
        check.that("redaction masks bearer tokens", !String.valueOf(redact("Authorization: Bearer abcdefghijkl1234")).contains("abcdefghijkl1234"));

        Files.writeString(repo.resolve(".oseer/tasks/wouldstop.yaml"), "id: wouldstop\n");
        Files.writeString(repo.resolve(".oseer/tasks/budgetshort.yaml"), "id: budgetshort\n");
        Files.writeString(repo.resolve(".oseer/tasks/unresolved.yaml"), "id: unresolved\n");
        // The HTTP block closed the first launcher. These previews need their own.
        try (RunLauncher previews = new RunLauncher(home, repo, fake)) {
            try {
                previews.preview(Map.of("kind", "run", "params", Map.of("task", "hello",
                        "use", Map.of("notastage", "codex-review"))));
                check.that("an unknown stage is refused", false);
            } catch (RunLauncher.Refused refused) {
                check.eq("an unknown stage is use_invalid", "use_invalid", refused.code());
                check.contains("and the refusal names use", refused.getMessage(), "use");
            }
            try {
                previews.preview(Map.of("kind", "run", "params", Map.of("task", "hello",
                        "use", Map.of("secondary_review", "codex-review"))));
                check.that("a custom stage is refused until the workflow names it", false);
            } catch (RunLauncher.Refused refused) {
                check.eq("secondary_review is not admitted by the built-in chain", "use_invalid", refused.code());
            }
            for (String machine : List.of("gates", "browser")) {
                try {
                    previews.preview(Map.of("kind", "run", "params", Map.of("task", "hello",
                            "use", Map.of(machine, "codex-review"))));
                    check.that(machine + " is not a role stage", false);
                } catch (RunLauncher.Refused refused) {
                    check.eq(machine + " is use_invalid", "use_invalid", refused.code());
                }
            }
            Map<String, Object> wouldStop = previews.preview(Map.of("kind", "run", "params", Map.of("task", "wouldstop",
                    "use", Map.of("review", "codex-review"))));
            check.eq("a dry run that would stop is not startable", false, wouldStop.get("ok"));
            check.eq("and the refusal is the preflight stop", "preflight_stop", wouldStop.get("dry_run_code"));
            check.contains("the stop text is the reason", String.valueOf(wouldStop.get("dry_run_message")),
                    "the plan would stop before any vendor");
            check.that("would_stop wins over an unresolved cast row", !wouldStop.containsKey("preview_id"));
            Map<String, Object> budgetShort = previews.preview(Map.of("kind", "run", "params", Map.of("task", "budgetshort")));
            check.eq("an under-budget preview is not startable", false, budgetShort.get("ok"));
            check.eq("and the refusal code is budget_insufficient", "budget_insufficient", budgetShort.get("dry_run_code"));
            check.contains("the message names both the cap and minimum", String.valueOf(budgetShort.get("dry_run_message")), "7");
            check.that("budget_plan is exposed on preview", budgetShort.get("budget_plan") instanceof Map<?, ?>);
            check.that("no preview id is issued when cap cannot finish", !budgetShort.containsKey("preview_id"));
            Map<String, Object> unresolved = previews.preview(Map.of("kind", "run", "params", Map.of("task", "unresolved",
                    "use", Map.of("review", "codex-review"))));
            check.eq("a selected unresolved cast row is not startable", false, unresolved.get("ok"));
            check.eq("and the refusal names the unresolved selection", "selection_unresolved",
                    unresolved.get("dry_run_code"));
            check.contains("the message names the stage", String.valueOf(unresolved.get("dry_run_message")),
                    "stage review is selected and its cast row is unresolved");
            check.contains("and the unresolved reason comes before a value comparison",
                    String.valueOf(unresolved.get("dry_run_message")), "the profile is missing");
            check.that("no preview id is issued", !unresolved.containsKey("preview_id"));
            Map<String, Object> blank = previews.preview(Map.of("kind", "run", "params", Map.of("task", "unresolved",
                    "use", Map.of("review", "  "))));
            check.that("a blank override is not a selection", blank.get("preview_id") instanceof String);
            Files.writeString(repo.resolve(".oseer/tasks/routingwarn.yaml"), "id: routingwarn\n");
            Map<String, Object> warned = previews.preview(Map.of("kind", "run", "params", Map.of("task", "routingwarn",
                    "model", Map.of("review", "sonnet"))));
            check.eq("a routing warning is not a refusal", true, warned.get("ok"));
            check.eq("and it is named on the preview", "independent_review_unavailable", warned.get("routing_warning"));
            check.contains("the resolution is in the dry-run message",
                    String.valueOf(warned.get("dry_run_message")), "live routing can pick another vendor");
            check.that("the warning still issues a preview id", warned.get("preview_id") instanceof String);
            Files.writeString(repo.resolve(".oseer/tasks/bothbad.yaml"), "id: bothbad\n");
            Map<String, Object> both = previews.preview(Map.of("kind", "run", "params", Map.of("task", "bothbad",
                    "use", Map.of("review", "codex-review"),
                    "model", Map.of("implement", "gpt-9"))));
            check.eq("an unresolved row is reported before model drift", "selection_unresolved",
                    both.get("dry_run_code"));
            Map<String, Object> failed = previews.preview(Map.of("kind", "run", "params", Map.of("task", "broken",
                    "model", Map.of("review", "sonnet"),
                    "use", Map.of("review", "codex-review"))));
            check.eq("a failed dry run stays failed", false, failed.get("ok"));
            check.that("and is not renamed as model drift",
                    !"model_drift".equals(failed.get("dry_run_code"))
                            && !"selection_unresolved".equals(failed.get("dry_run_code")));
            Map<String, Object> unselected = previews.preview(Map.of("kind", "run", "params", Map.of("task", "unresolved",
                    "effort", Map.of("implement", "high"))));
            check.that("an unresolved row the person did not select still previews",
                    unselected.get("preview_id") instanceof String);
            Files.writeString(home.resolve("policy.yaml"), """
                    version: 1
                    roles:
                      implementer: { profiles: [loop-impl], strategy: first, require_independent_vendor: false }
                      reviewer: { profiles: [loop-review], strategy: first, require_independent_vendor: true }
                    review: { required_for_risk: [medium, high] }
                    workflow:
                      stages:
                        - { stage: secondary_review, run: role, role: reviewer, on_fail: stop }
                    """);
            Map<String, Object> custom = previews.preview(Map.of("kind", "run", "params", Map.of("task", "hello",
                    "use", Map.of("secondary_review", "codex-review"))));
            check.that("a configured custom stage is not use_invalid",
                    !"use_invalid".equals(custom.get("dry_run_code")));
            check.contains("and the stage reaches the engine", Files.readString(log),
                    "--use secondary_review=codex-review");
            Files.writeString(home.resolve("policy.yaml"), "version: 1\nworkflow: [\n");
            try {
                previews.preview(Map.of("kind", "run", "params", Map.of("task", "hello",
                        "use", Map.of("review", "codex-review"))));
                check.that("a malformed policy is refused", false);
            } catch (RunLauncher.Refused refused) {
                check.eq("a policy that does not parse is stages_unreadable", "stages_unreadable", refused.code());
            }
            Files.writeString(home.resolve("policy.yaml"), """
                    version: 1
                    roles:
                      implementer: { profiles: [loop-impl], strategy: first, require_independent_vendor: false }
                      reviewer: { profiles: [loop-review], strategy: first, require_independent_vendor: true }
                    review: { required_for_risk: [medium, high] }
                    workflow:
                      stages:
                        - { stage: "-review", run: role, role: reviewer, on_fail: stop }
                        - { stage: "--review", run: role, role: reviewer, on_fail: stop }
                    """);
            Map<String, Object> dashed = previews.preview(Map.of("kind", "run", "params", Map.of("task", "hello",
                    "use", Map.of("-review", "codex-review"))));
            check.that("a single leading dash is a stage name the CLI accepts",
                    !"use_invalid".equals(dashed.get("dry_run_code")));
            check.contains("and the dashed stage reaches the engine", Files.readString(log),
                    "--use -review=codex-review");
            try {
                previews.preview(Map.of("kind", "run", "params", Map.of("task", "hello",
                        "use", Map.of("--review", "codex-review"))));
                check.that("a flag-shaped stage is refused", false);
            } catch (RunLauncher.Refused refused) {
                check.eq("a stage that starts with -- is use_invalid", "use_invalid", refused.code());
            }
            Path dashRun = Files.createDirectories(repo.resolve(".oseer/runs/run-dash"));
            Files.writeString(dashRun.resolve("task-run.json"), "{}");
            ApprovalStore answers = new ApprovalStore(repo);
            HumanDecision dashDecision = answers.createFailure("run-dash", "hello", "vendor_protocol_failed",
                    dashRun.resolve("task-run.json"), null);
            try {
                previews.answer(Map.of("project", repo.toString(), "run_id", "run-dash", "decision", "retry",
                        "confirm", true, "expected_updated_at", dashDecision.updatedAt().toString(),
                        "params", Map.of("use", Map.of("gates", "codex-review"))));
                check.that("an answer cannot pin the gates stage", false);
            } catch (RunLauncher.Refused refused) {
                check.eq("an answer names gates as use_invalid", "use_invalid", refused.code());
            }
            Map<String, Object> answered = previews.answer(Map.of("project", repo.toString(), "run_id", "run-dash",
                    "decision", "retry", "confirm", true, "expected_updated_at", dashDecision.updatedAt().toString(),
                    "params", Map.of("use", Map.of("-review", "codex-review"))));
            waitFor(previews, String.valueOf(answered.get("id")));
            check.contains("an answer carries the custom stage", Files.readString(log),
                    "--use -review=codex-review");
        }
    }

    static Object redact(String line) throws Exception {
        var method = RunLauncher.class.getDeclaredMethod("redact", List.class);
        method.setAccessible(true);
        return method.invoke(null, List.of(line));
    }

    static Map<String, Object> waitFor(RunLauncher launcher, String job) throws Exception {
        long deadline = System.nanoTime() + 40_000_000_000L;
        Map<String, Object> view = launcher.job(job);
        while ("running".equals(view.get("state")) && System.nanoTime() < deadline) {
            Thread.sleep(100);
            view = launcher.job(job);
        }
        return view;
    }

    private static void invalidPreviewsWithBlockedScratch(Check check, Path home, Path repo, List<String> command)
            throws Exception {
        Path uiJobs = Files.createDirectories(home.resolve("ui-jobs"));
        Files.writeString(uiJobs.resolve("previews"), "the scratch path is a file");
        Map<String, Map<String, Object>> invalid = Map.of(
                "kind_invalid", Map.of("kind", "land"),
                "goal_invalid", Map.of("kind", "do"),
                "max_role_runs_invalid", Map.of("kind", "do", "params", Map.of("goal", "test", "max_role_runs", 99)),
                "task_unknown", Map.of("kind", "run", "params", Map.of("task", "unknown")));
        try (RunLauncher launcher = new RunLauncher(home, repo, command)) {
            for (var request : invalid.entrySet()) {
                try {
                    launcher.preview(request.getValue());
                    check.that("invalid preview is refused before scratch I/O: " + request.getKey(), false);
                } catch (RunLauncher.Refused refused) {
                    check.eq("preview reports its validation error", request.getKey(), refused.code());
                    check.eq("preview validation reports HTTP 400 for " + request.getKey(), 400, refused.status());
                }
            }
        }
    }

    static void git(Path dir, String... args) throws Exception {
        List<String> argv = new java.util.ArrayList<>(List.of("git", "-C", dir.toString()));
        argv.addAll(List.of(args));
        Process process = new ProcessBuilder(argv).redirectErrorStream(true).start();
        process.getInputStream().readAllBytes();
        if (process.waitFor() != 0) throw new IllegalStateException("git " + List.of(args) + " failed");
    }

    static String token(HttpClient client, String base) throws Exception {
        var match = Pattern.compile("name=\"oseer-settings-token\" content=\"([^\"]+)\"").matcher(get(client, base, "").body());
        if (!match.find()) throw new IllegalStateException("no token");
        return match.group(1);
    }

    static HttpResponse<String> get(HttpClient client, String base, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(10)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    static HttpResponse<String> post(HttpClient client, String base, String action, Map<String, Object> payload,
                                     String token, String origin) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + "api/launch/" + action))
                .timeout(Duration.ofSeconds(30)).header("Content-Type", "application/json");
        if (token != null) request.header("X-Overseer-Token", token);
        if (origin != null) request.header("Origin", origin);
        return client.send(request.POST(HttpRequest.BodyPublishers.ofString(Json.write(payload))).build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
