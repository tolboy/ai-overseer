package dev.oseer;

import dev.oseer.config.ConfigLoader;
import dev.oseer.config.UserConfig;
import dev.oseer.config.UserSetup;
import dev.oseer.execution.DirectCliExecutor;
import dev.oseer.json.Json;
import dev.oseer.process.ProcessRunner;
import dev.oseer.role.PromptRenderer;
import dev.oseer.role.RoleResolver;
import dev.oseer.role.RoleRunner;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The role layer end to end, driven by stand-in vendors.
 *
 * Stand-ins rather than real CLIs on purpose: none of the properties under test are about
 * model quality, and a suite that spends money and needs a network is a suite that stops
 * being run. Every case here is a promise the tool makes to an operator.
 */
public final class RoleRunnerTest implements Suite {

    @Override public String name() { return "role runner"; }

    private static final boolean WINDOWS =
            System.getProperty("os.name", "").toLowerCase().contains("win");

    /**
     * The stand-in runs with the project directory as its working directory, so a relative
     * classpath entry — which is what a `-cp out/classes` build produces — would not resolve.
     */
    private static String absoluteClassPath() {
        String separator = java.io.File.pathSeparator;
        String[] entries = System.getProperty("java.class.path").split(java.util.regex.Pattern.quote(separator));
        StringBuilder builder = new StringBuilder();
        for (String entry : entries) {
            if (entry.isBlank()) continue;
            if (builder.length() > 0) builder.append(separator);
            builder.append(Path.of(entry).toAbsolutePath().normalize());
        }
        return builder.toString();
    }

    /** The JVM already running this suite is the most portable stand-in vendor available. */
    private static String javaExecutable() {
        return Path.of(System.getProperty("java.home"), "bin", WINDOWS ? "java.exe" : "java").toString();
    }

    @Override public void run(Check check) throws Exception {
        Path sandbox = Files.createTempDirectory("oseer-role-test-");
        try {
            Path home = sandbox.resolve("home");
            Path project = sandbox.resolve("project");
            homeResolutionChecks(check);
            jsonlRecoveryChecks(check);
            setupChecks(check, home);
            scaffoldProject(project);

            // --- dry run: resolves and renders, spends nothing -------------------------
            writePolicy(home, "stub-review", "stub-impl");
            writeProfile(home, "stub-review", "reviewer", "othervendor",
                    "review", true, "reviewer",
                    "role, task_id, status, verdict, summary, findings");
            writeProfile(home, "stub-impl", "implementer", "stubvendor",
                    "impl", false, "implementer",
                    "role, task_id, status, summary, files_changed");
            Path effortProfile = home.resolve("profiles/stub-review.yaml");
            Files.writeString(effortProfile, Files.readString(effortProfile)
                    .replace("read_only: true", "read_only: true\neffort: max")
                    .replace("\"{{prompt_file}}\"]", "\"{{prompt_file}}\", \"--expected-effort\", \"max\", \"--actual-effort\", \"{{effort}}\"]"));

            RoleRunner.Outcome dry = runRole(project, home, "reviewer", "dry", null, null, true);
            check.that("dry run resolves a profile", dry.ok());
            check.eq("dry run picks the configured reviewer", "stub-review", dry.profile());
            check.that("dry run writes the exact prompt that would be sent",
                    Files.isRegularFile(project.resolve(".oseer/runs/dry/prompts/reviewer.md")));
            check.that("dry run invokes no vendor",
                    !Files.exists(project.resolve(".oseer/runs/dry/raw")));
            String prompt = Files.readString(project.resolve(".oseer/runs/dry/prompts/reviewer.md"));
            check.contains("prompt carries the task goal", prompt, "Create src/result.txt");
            check.contains("prompt carries the declared scope", prompt, "src");
            check.that("prompt has no unresolved placeholders", !prompt.contains("{{"));

            UserConfig beforeRegistryFailure = UserConfig.load(home);
            Path unavailableRegistry = home.resolve("connections");
            Files.createFile(unavailableRegistry);
            try {
                var executorCreated = new java.util.concurrent.atomic.AtomicBoolean();
                RoleRunner runner = new RoleRunner(new ProcessRunner()).withExecutors((profile, processes, git) -> {
                    executorCreated.set(true);
                    throw new IllegalStateException("vendor factory should not be called");
                });
                var loaded = new ConfigLoader().load(project, "hello");
                check.rejects("a failed live connection reload refuses dispatch",
                        "configuration directory is not a directory",
                        () -> runner.run(loaded, beforeRegistryFailure, "reviewer", "registry-unavailable",
                                (String) null, null, false));
                check.that("the role cannot create a vendor executor with an incomplete credential list",
                        !executorCreated.get());
            } finally {
                Files.delete(unavailableRegistry);
            }

            Path brokenConnectionsDir = Files.createDirectories(home.resolve("connections"));
            Path brokenConnection = brokenConnectionsDir.resolve("broken.yaml");
            Files.writeString(brokenConnection, "auth: [unterminated\n");
            try {
                var executorCreated = new java.util.concurrent.atomic.AtomicBoolean();
                RoleRunner runner = new RoleRunner(new ProcessRunner()).withExecutors((profile, processes, git) -> {
                    executorCreated.set(true);
                    throw new IllegalStateException("vendor factory should not be called");
                });
                var loaded = new ConfigLoader().load(project, "hello");
                check.rejects("a malformed connection file inside connections/ refuses dispatch",
                        "connection configuration could not be read cleanly",
                        () -> runner.run(loaded, beforeRegistryFailure, "reviewer", "broken-connection-file",
                                (String) null, null, false));
                check.that("vendor executor is not created when a connection file is unreadable",
                        !executorCreated.get());
            } finally {
                Files.deleteIfExists(brokenConnection);
                Files.deleteIfExists(brokenConnectionsDir);
            }

            // Post-result interruption still emits ATTEMPT_FINISHED, records candidate_fingerprint and failure.
            try {
                var observed = new java.util.ArrayList<dev.oseer.execution.ExecutionActivity.Kind>();
                RoleRunner interruptedRunner = new RoleRunner(new ProcessRunner())
                        .observing(event -> observed.add(event.update().kind()))
                        .withExecutors((profile, processes, git) -> request -> {
                            Thread.currentThread().interrupt();
                            return new dev.oseer.execution.RoleExecutor.Result(true, "ok",
                                    java.time.Duration.ofMillis(1), "", null, Map.of("cost_usd", 0.1));
                        });
                var loaded = new ConfigLoader().load(project, "hello");
                RoleRunner.Outcome interruptedOutcome = interruptedRunner.run(loaded, UserConfig.load(home),
                        "reviewer", "post-result-interrupt", (String) null, null, false);
                check.that("post-result interrupt flag is restored after lease release", Thread.interrupted());
                check.eq("post-result interrupt reports controller_interrupted",
                        "controller_interrupted", interruptedOutcome.code());
                check.eq("post-result interrupt stamps failure field",
                        "controller_interrupted", interruptedOutcome.details().get("failure"));
                check.that("post-result interrupt still records candidate_fingerprint",
                        interruptedOutcome.details().get("candidate_fingerprint") instanceof String fp && !fp.isBlank());
                check.that("post-result interrupt emits ATTEMPT_FINISHED",
                        observed.contains(dev.oseer.execution.ExecutionActivity.Kind.ATTEMPT_FINISHED));
            } finally {
                Thread.interrupted();
            }

            // The reviewer template used to name `git diff` and `git ls-files` as the way to
            // see what changed. A profile whose tool grant is Read/Grep/Glob cannot run
            // either, and one measured Opus review spent 16 of its 74 tool calls being
            // refused for doing exactly as it was told, then died at its turn ceiling. The
            // paths are resolved by Overseer, which can always run git, and rendered into the
            // prompt where any profile can use them.
            check.that("the reviewer is handed the changed paths rather than a command to find them",
                    prompt.contains("These are the paths, already resolved"));
            check.contains("and the git commands are offered only to a profile that has a shell",
                    prompt, "If — and only if — you are also");
            check.contains("with the read-only rule saying that no shell at all is normal here",
                    prompt, "no way to run commands at all");
            check.contains("the reviewer is told the harness cannot express every check",
                    prompt, "A check the grammar cannot express is not a P1");
            check.contains("and to file that gap as manual verification, not a blocking P1",
                    prompt, "it names manual verification");
            check.contains("an undeclared hand-check list is explicit", prompt, "(none declared)");
            check.contains("an unrecorded acceptance block is explicit", prompt, "(none recorded)");
            check.contains("and the reviewer is told what that block is for",
                    prompt, "do not file a contract_gap claiming that nothing compiles");

            // A reviewer template already sitting in ~/.oseer is never rewritten by setup.
            // The recorded CI still has to reach the reader, or the same noise gap comes back.
            Path reviewerTemplate = home.resolve("prompts/reviewer.md");
            String shippedReviewer = Files.readString(reviewerTemplate);
            Files.writeString(reviewerTemplate, "Review {{task_id}}\n{{goal}}\n");
            Files.writeString(project.resolve(".oseer/tasks/reviewed.yaml"), """
                    version: 1
                    id: reviewed
                    goal: Review the branch as it stands
                    mode: review
                    prior_writers: [codex]
                    risk: high
                    scope: app
                    acceptance_evidence:
                      commands:
                        - "./test.sh"
                      ci:
                        source: "gh pr checks"
                        checks:
                          - name: test
                            conclusion: success
                    """);
            RoleRunner.Outcome evidenced = runRole(project, home, "reviewer", "evidenced",
                    null, null, true, "reviewed");
            check.that("a dry run of a review that records acceptance resolves", evidenced.ok());
            String evidencedPrompt = Files.readString(
                    project.resolve(".oseer/runs/evidenced/prompts/reviewer.md"));
            check.contains("an old reviewer template still receives the recorded command",
                    evidencedPrompt, "./test.sh");
            check.contains("and is told not to file the noise gap",
                    evidencedPrompt, "Do not file a contract_gap");
            Files.writeString(reviewerTemplate, shippedReviewer);

            // --- implementer writes, reviewer stays read-only --------------------------
            RoleRunner.Outcome implemented = runRole(project, home, "implementer", "live", null, null, false);
            check.that("implementer run succeeds", implemented.ok());
            check.that("implementer actually wrote the file",
                    Files.isRegularFile(project.resolve("src/result.txt")));
            Map<String, Object> implReport = readJson(project.resolve(".oseer/runs/live/role-implementer.json"));
            check.eq("cost is captured without an experiment", 0.012, implReport.get("cost_usd"));
            check.eq("turns are captured", 3L, implReport.get("num_turns"));
            check.eq("the vendor's own model name is recorded", "stub-impl-model", implReport.get("model_reported"));
            List<Map<String, Object>> implAttempts = objects(implReport.get("vendor_attempts"));
            check.eq("attempt evidence keeps the vendor-reported model", "stub-impl-model",
                    implAttempts.get(0).get("model"));
            check.eq("attempt evidence labels the reported model", "stub-impl-model",
                    implAttempts.get(0).get("model_reported"));
            check.eq("requested model is retained apart from the receipt", implReport.get("model_requested"),
                    implAttempts.get(0).get("model_requested"));
            check.eq("attempt evidence keeps the runner", "direct",
                    implAttempts.get(0).get("runner"));
            check.eq("attempt evidence keeps reported tokens", 12L,
                    ((Map<?, ?>) implAttempts.get(0).get("tokens")).get("total"));
            check.that("the prompt is hashed for the ledger", implReport.get("prompt_sha256") instanceof String);
            check.that("the artifact is hashed for the ledger", implReport.get("artifact_sha256") instanceof String);
            check.that("raw vendor output is kept beside the run, not under prompts/",
                    Files.isRegularFile(project.resolve(".oseer/runs/live/raw/implementer.stdout.txt")));

            RoleRunner.Outcome reviewed = runRole(project, home, "reviewer", "live", null, null, false);
            check.that("reviewer run succeeds", reviewed.ok());
            Map<String, Object> reviewReport = readJson(project.resolve(".oseer/runs/live/role-reviewer.json"));
            check.eq("the verdict reaches the ledger", "pass", reviewReport.get("verdict"));
            check.eq("CLI receipt records the effort actually passed in argv", "max", reviewReport.get("effort_transmitted"));
            check.eq("CLI effort submission is explicit", "sent", reviewReport.get("effort_transmission"));
            check.eq("CLI submission does not invent provider confirmation", null, reviewReport.get("effort_reported"));
            check.eq("absence of provider confirmation is explicit", "not_reported_by_provider", reviewReport.get("effort_verification"));
            check.eq("attempt keeps the transmitted effort", "max", objects(reviewReport.get("vendor_attempts")).get(0).get("effort_transmitted"));
            Map<?, ?> measuredEffort = (Map<?, ?>) ((Map<?, ?>) reviewReport.get("measurement_context")).get("effort");
            check.eq("measurement keeps transmitted effort distinct", "max", ((Map<?, ?>) measuredEffort.get("transmitted")).get("value"));
            check.eq("measurement does not promote argv to provider-reported effort", null, ((Map<?, ?>) measuredEffort.get("reported")).get("value"));
            check.that("an answer buried in a text envelope is still recovered",
                    Files.isRegularFile(project.resolve(".oseer/runs/live/artifacts/reviewer.json")));

            // --- independence: a reviewer may not share the implementer's vendor -------
            writePolicy(home, "stub-sneaky, stub-review", "stub-impl");
            writeProfile(home, "stub-sneaky", "reviewer", "stubvendor",
                    "sneaky", true, "reviewer",
                    "role, task_id, status, verdict, summary, findings");
            RoleRunner.Outcome independent =
                    runRole(project, home, "reviewer", "independent", "stubvendor", null, false);
            check.eq("a model never reviews its own vendor's output", "othervendor", independent.vendor());
            check.eq("and the reason is recorded", "same_vendor_as_writer",
                    independent.rejected().get("stub-sneaky"));

            // --- a judge that may write is refused before any vendor is called ----------
            // Copied from the implementer, `read_only: false` left in, the writer's vendor.
            // The write flag used to skip the independence question, and the task's write
            // authority let it through the check below that stops writers without one.
            writePolicy(home, "stub-writable-review", "stub-impl");
            writeProfile(home, "stub-writable-review", "reviewer", "stubvendor",
                    "review", false, "reviewer",
                    "role, task_id, status, verdict, summary, findings");
            RoleRunner.Outcome writable =
                    runRole(project, home, "reviewer", "writable-judge", "stubvendor", null, false);
            check.eq("a writable reviewer is not dispatched", "role_unresolved", writable.code());
            check.eq("it is refused, by name, for being writable", "judge_not_read_only",
                    writable.rejected().get("stub-writable-review"));
            check.that("no vendor was called",
                    !Files.exists(project.resolve(".oseer/runs/writable-judge/raw")));
            Files.delete(home.resolve("profiles/stub-writable-review.yaml"));

            // --- a transient rate limit is retried only when the policy says so ---------
            Path rateCounter = home.resolve("stub-rate.count");
            Files.deleteIfExists(rateCounter);
            Files.writeString(home.resolve("profiles/stub-rate.yaml"), """
                    version: 1
                    profile: stub-rate
                    role: reviewer
                    vendor: ratevendor
                    model: requested-rate-model
                    command: %s
                    read_only: true
                    args: ["-cp", %s, "dev.oseer.testing.StubVendor", "rate-limit-once", "--counter", %s, "--threshold", "2", "--prompt-file", "{{prompt_file}}"]
                    limits: { wall_clock_minutes: 2 }
                    prompt_template: prompts/reviewer.md
                    json_schema: schemas/reviewer.json
                    artifact:
                      required_fields: [role, task_id, status, verdict, summary, findings]
                    verification:
                      verified_on: "2026-08-26"
                    """.formatted(yaml(javaExecutable()), yaml(absoluteClassPath()),
                    yaml(rateCounter.toString())));
            Files.writeString(home.resolve("policy.yaml"), """
                    version: 1
                    roles:
                      reviewer: { profiles: [stub-rate], strategy: first, require_independent_vendor: true }
                      implementer: { profiles: [stub-impl], strategy: first, require_independent_vendor: false }
                    review: { required_for_risk: [medium, high] }
                    """);
            RoleRunner.Outcome stoppedByLimit = runRole(project, home, "reviewer", "rate-off", null, null, false);
            check.eq("without a retry policy a rate limit stops the role", "role_rate_limited",
                    stoppedByLimit.code());
            Files.writeString(home.resolve("policy.yaml"), """
                    version: 1
                    roles:
                      reviewer: { profiles: [stub-rate], strategy: first, require_independent_vendor: true }
                      implementer: { profiles: [stub-impl], strategy: first, require_independent_vendor: false }
                    review: { required_for_risk: [medium, high] }
                    retry: { rate_limited: { max_attempts: 1, backoff_seconds: 7 } }
                    """);
            Files.deleteIfExists(rateCounter);
            java.util.List<Long> slept = new java.util.ArrayList<>();
            RoleRunner.Outcome retried = new RoleRunner(new ProcessRunner())
                    .withSleeper(slept::add)
                    .run(new ConfigLoader().load(project, "hello"), UserConfig.load(home),
                            "reviewer", "rate-on", (String) null, null, false);
            check.that("with a retry policy the second call answers", retried.ok());
            check.eq("after one pause of the declared backoff", List.of(7000L), slept);
            check.eq("both calls are vendor attempts", 2,
                    ((List<?>) retried.details().get("vendor_attempts")).size());
            for (Map<String, Object> rateAttempt : objects(retried.details().get("vendor_attempts"))) {
                check.eq("retry retains the requested model", "requested-rate-model", rateAttempt.get("model_requested"));
                check.eq("retry does not invent a reported model", null, rateAttempt.get("model_reported"));
                check.eq("legacy attempt model is not filled from the request", null, rateAttempt.get("model"));
            }
            Map<?, ?> retryMetrics = (Map<?, ?>) new dev.oseer.ledger.LedgerReader().summarize(project).get("metrics");
            check.eq("actual A to A rate retry is not a failover", 0L,
                    ((Map<?, ?>) retryMetrics.get("iterations")).get("failovers"));
            check.that("and the report says a retry happened",
                    retried.details().get("rate_limit_retry") != null);
            check.eq("a vendor that names its own wait is obeyed", 12_000L,
                    RoleRunner.retryPauseMillis(Map.of("quota", Map.of("vendor_message",
                            "Rate limit reached; retry after 12 seconds")),
                            new dev.oseer.config.Policy.RateLimitRetry(2, 30), 1));
            check.eq("otherwise the backoff doubles per attempt", 60_000L,
                    RoleRunner.retryPauseMillis(Map.of(),
                            new dev.oseer.config.Policy.RateLimitRetry(2, 30), 2));
            check.eq("and never exceeds fifteen minutes", 900_000L,
                    RoleRunner.retryPauseMillis(Map.of("quota", Map.of("vendor_message",
                            "Retry-After: 5000")), new dev.oseer.config.Policy.RateLimitRetry(2, 30), 1));
            rateLimitDeadlineChecks(check, project, home);
            writePolicy(home, "stub-review", "stub-impl");

            // --- read-only is verified, not trusted ------------------------------------
            writePolicy(home, "stub-sneaky", "stub-impl");
            RoleRunner.Outcome trapped = runRole(project, home, "reviewer", "trap", null, null, false);
            check.that("a reviewer that edited the tree fails", !trapped.ok());
            check.eq("and says exactly why", "role_violated_read_only", trapped.code());
            check.that("its artifact is discarded, whatever it claimed",
                    !Files.exists(project.resolve(".oseer/runs/trap/artifacts/reviewer.json")));
            Map<String, Object> trapReport = readJson(project.resolve(".oseer/runs/trap/role-reviewer.json"));
            Object readOnlyCheck = trapReport.get("read_only_check");
            check.that("the uncovered case is disclosed in the report, not buried in docs",
                    String.valueOf(readOnlyCheck).contains("gitignore"));
            restore(project);

            // --- an unverified profile is refused before it can be attempted -----------
            writeUnverifiedProfile(home, "unproven", "review");
            writePolicy(home, "unproven", "stub-impl");
            RoleRunner.Outcome unverified = runRole(project, home, "reviewer", "unverified", null, null, true);
            check.that("an unverified profile cannot run", !unverified.ok());
            check.contains("and the reason names verification",
                    String.valueOf(unverified.details().get("message")), "profile_unverified");

            // --- write authority must come from the task, not only the profile ---------
            writePolicy(home, "stub-review", "stub-impl");
            Files.writeString(project.resolve(".oseer/tasks/locked.yaml"), """
                    version: 1
                    id: locked
                    goal: A task that forbids workspace writes
                    risk: medium
                    scope: app
                    authority:
                      workspace_write: false
                    """);
            RoleRunner.Outcome denied = runRole(project, home, "implementer", "denied", null, null, true, "locked");
            check.that("a writing role is refused when the task forbids writes", !denied.ok());
            check.eq("and the refusal is named", "authority_denied", denied.code());

            // --- a mistyped placeholder is an error, never sent to a model -------------
            check.rejects("unknown placeholder refuses to render", "unknown placeholder",
                    () -> PromptRenderer.render("hello {{tsak_id}}", Map.of("task_id", "x"), "t.md"));
            check.eq("known placeholders render", "hello x",
                    PromptRenderer.render("hello {{task_id}}", Map.of("task_id", "x"), "t.md"));

            // --- an incomplete artifact is refused --------------------------------------
            writeProfile(home, "stub-thin", "reviewer", "thinvendor",
                    "thin", true, "reviewer",
                    "role, task_id, status, verdict, summary, findings");
            writePolicy(home, "stub-thin", "stub-impl");
            RoleRunner.Outcome thin = runRole(project, home, "reviewer", "thin", null, null, false);
            check.that("an artifact missing required fields fails", !thin.ok());
            check.eq("and says which contract it broke", "role_artifact_incomplete", thin.code());
            check.that("nothing is written for a rejected artifact",
                    !Files.exists(project.resolve(".oseer/runs/thin/artifacts/reviewer.json")));

            writeProfile(home, "stub-schema", "reviewer", "schemavendor",
                    "bad-schema", true, "reviewer",
                    "role, task_id, status, verdict, summary, findings");
            writePolicy(home, "stub-schema", "stub-impl");
            RoleRunner.Outcome schema = runRole(project, home, "reviewer", "schema", null, null, false);
            check.that("an artifact that fails the schema is refused", !schema.ok());
            check.eq("and names the schema, not a missing field", "role_artifact_schema_violation", schema.code());
            check.that("a schema-invalid artifact is not written",
                    !Files.exists(project.resolve(".oseer/runs/schema/artifacts/reviewer.json")));

            modelPlaceholderChecks(check);
            writerDeveloperOverrideChecks(check, project, home);
            quotaFailoverChecks(check, project, home);
            timeoutFailoverRestoreChecks(check, project, home);
            turnCeilingChecks(check, project, home);
            promptDeliveryChecks(check, project, home);
        } finally {
            deleteTree(sandbox);
        }
    }

    /**
     * Retry waiting spends the same deadline as execution, and admission must leave a
     * whole minute for the next dispatch. All time here belongs to the test clock.
     */
    private void rateLimitDeadlineChecks(Check check, Path project, Path home) throws Exception {
        java.util.concurrent.atomic.AtomicLong nanos = new java.util.concurrent.atomic.AtomicLong();
        RoleRunner.DispatchGate bounded = dev.oseer.run.TaskLoop.amendmentGate(project, "no-prior-chain",
                new dev.oseer.config.TaskSpec.Budget(2, 10, 2L), nanos::get);
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        java.util.List<Long> slept = new java.util.ArrayList<>();
        RoleRunner denied = new RoleRunner(new ProcessRunner(), bounded)
                .withSleeper(slept::add)
                .withExecutors((profile, processes, git) -> request -> {
                    calls.incrementAndGet();
                    nanos.addAndGet(59_000_000_000L);
                    return new dev.oseer.execution.RoleExecutor.Result(false, "role_rate_limited",
                            Duration.ofSeconds(59), "", null, Map.of("cost_usd", 1.25,
                            "quota", Map.of("vendor_message", "Retry-After: 900")));
                });
        check.rejects("a long retry wait is refused before sleeping", "max_elapsed_minutes",
                () -> denied.run(new ConfigLoader().load(project, "hello"), UserConfig.load(home),
                        "reviewer", "rate-deadline", (String) null, null, false));
        check.eq("the refused wait dispatches no retry", 1, calls.get());
        check.eq("and consumes no sleeper time", List.of(), slept);
        Map<String, Object> stopped = readJson(
                project.resolve(".oseer/runs/rate-deadline/role-reviewer.json"));
        check.eq("the completed paid attempt stays in the report", 1,
                objects(stopped.get("vendor_attempts")).size());
        check.eq("with its reported cost", 1.25, stopped.get("attempts_cost_usd"));
        check.that("the refused pause is explicit", stopped.get("rate_limit_retry_declined") instanceof Map);
        check.that("the refused pause is not reported as time actually slept",
                stopped.get("rate_limit_retry") == null);
        String journal = Files.readString(project.resolve(".oseer/runs/rate-deadline/evidence.jsonl"));
        check.contains("the attempt survives in the durable journal", journal, "\"type\":\"vendor_attempt\"");
        bounded.requireDispatch();
        check.rejects("wait admission never reserved a second call", "max_role_runs", bounded::requireDispatch);

        // At the exact boundary, one second of waiting leaves the required minute.
        java.util.concurrent.atomic.AtomicLong fittingNanos = new java.util.concurrent.atomic.AtomicLong();
        RoleRunner.DispatchGate fitting = dev.oseer.run.TaskLoop.amendmentGate(project, "no-prior-chain",
                new dev.oseer.config.TaskSpec.Budget(2, 10, 2L), fittingNanos::get);
        java.util.concurrent.atomic.AtomicInteger fittingCalls = new java.util.concurrent.atomic.AtomicInteger();
        java.util.List<Long> fittingSleeps = new java.util.ArrayList<>();
        RoleRunner.Outcome fitted = new RoleRunner(new ProcessRunner(), fitting)
                .withSleeper(millis -> {
                    fittingSleeps.add(millis);
                    fittingNanos.addAndGet(millis * 1_000_000L);
                })
                .withExecutors((profile, processes, git) -> request -> {
                    if (fittingCalls.incrementAndGet() == 1) {
                        fittingNanos.addAndGet(59_000_000_000L);
                        return new dev.oseer.execution.RoleExecutor.Result(false, "role_rate_limited",
                                Duration.ofSeconds(59), "", null,
                                Map.of("quota", Map.of("vendor_message", "Retry-After: 1")));
                    }
                    return new dev.oseer.execution.RoleExecutor.Result(true, "role_completed",
                            Duration.ZERO, "", Map.of("role", "reviewer", "task_id", "hello",
                            "status", "completed", "verdict", "pass", "summary", "ok", "findings", List.of()),
                            Map.of());
                })
                .run(new ConfigLoader().load(project, "hello"), UserConfig.load(home),
                        "reviewer", "rate-deadline-fits", (String) null, null, false);
        check.that("a retry that leaves the minimum call allowance succeeds", fitted.ok());
        check.eq("it waits exactly the requested second", List.of(1000L), fittingSleeps);
        check.eq("and dispatches exactly twice", 2, fittingCalls.get());

        java.util.concurrent.atomic.AtomicLong fractionalNanos = new java.util.concurrent.atomic.AtomicLong();
        RoleRunner.DispatchGate fractional = dev.oseer.run.TaskLoop.amendmentGate(project, "no-prior-chain",
                new dev.oseer.config.TaskSpec.Budget(2, 10, 2L), fractionalNanos::get);
        fractionalNanos.set(59_500_000_000L);
        check.rejects("fractional seconds do not round an unaffordable wait into the deadline",
                "max_elapsed_minutes", () -> fractional.requireRetryWait(1000));
    }

    /**
     * `model:` used to be recorded in the ledger and never sent anywhere, so a run could
     * report a model it had not used. The value is now available to the profile's args, and a
     * vendor that reports a different one is written down rather than quietly overriding the
     * record.
     */
    private void modelPlaceholderChecks(Check check) {
        java.util.Map<String, Object> evidence = new java.util.LinkedHashMap<>();
        evidence.put("model_reported", "some-other-model");
        DirectCliExecutor.noteModelMismatch(profileNaming("declared-model"), evidence);
        check.that("a vendor reporting a different model is recorded",
                evidence.get("model_mismatch") != null);
        check.contains("with both names in the report",
                String.valueOf(evidence.get("model_mismatch")), "declared-model");

        java.util.Map<String, Object> agreeing = new java.util.LinkedHashMap<>();
        agreeing.put("model_reported", "declared-model");
        DirectCliExecutor.noteModelMismatch(profileNaming("declared-model"), agreeing);
        check.that("agreement is not noise in the ledger", agreeing.get("model_mismatch") == null);

        java.util.Map<String, Object> silent = new java.util.LinkedHashMap<>();
        DirectCliExecutor.noteModelMismatch(profileNaming("declared-model"), silent);
        check.that("a vendor that reports nothing is not accused of anything",
                silent.get("model_mismatch") == null);
    }

    private static dev.oseer.config.Profile profileNaming(String model) {
        return dev.oseer.config.Profile.parse("""
                version: 1
                profile: p
                role: reviewer
                vendor: v
                model: %s
                command: c
                verification:
                  verified_on: "2026-08-27"
                """.formatted(model), "p.yaml");
    }

    /**
     * How the prompt reaches the vendor, and what happens when it cannot.
     *
     * The refusal case is not hypothetical: it is what a real npm-installed vendor did on this
     * host. cmd.exe cut the prompt at its first newline and dropped the flags that followed,
     * and the run looked ordinary from the outside — a paid answer to a question nobody asked.
     */
    private void promptDeliveryChecks(Check check, Path project, Path home) throws Exception {
        List<String> multiLinePrompt = List.of("exec", "line one\nline two", "--json");
        Map<String, Object> deliverable = DirectCliExecutor.deliverabilityCheck(
                prefixed("C:\\tools\\vendor.exe", multiLinePrompt));
        check.eq("a real executable takes a multi-line argument intact",
                Boolean.TRUE, deliverable.get("deliverable"));

        Map<String, Object> refused = DirectCliExecutor.deliverabilityCheck(
                prefixed("C:\\tools\\vendor.cmd", multiLinePrompt));
        check.eq("the same argument through a batch shim is refused before dispatch",
                Boolean.FALSE, refused.get("deliverable"));
        check.contains("and the operator is told what to do instead",
                String.valueOf(refused.get("resolution")), "prompt_delivery: stdin");
        check.contains("while the gap the check does not close is disclosed too",
                String.valueOf(refused.get("does_not_cover")), "%NAME%");
        check.eq("a shim with only single-line arguments is fine", Boolean.TRUE,
                DirectCliExecutor.deliverabilityCheck(prefixed("vendor.cmd",
                        List.of("exec", "--prompt-file", "C:\\x\\p.md"))).get("deliverable"));

        // Not a shim problem, and no shim check would ever have seen it. On Windows the JVM
        // quotes an argument containing a space but does not escape a quote already inside
        // it, so the receiving process re-splits from there. Measured on a real run: a
        // visual-QA prompt with the harness report inlined reached claude.exe as
        // `error: unknown option '->'`.
        Map<String, Object> quoted = DirectCliExecutor.deliverabilityCheck(
                prefixed("C:\\tools\\vendor.exe",
                        List.of("-p", "report: {\"ok\": true, \"code\": \"passed\"}")));
        check.eq("a prompt carrying JSON is refused before dispatch on Windows",
                WINDOWS ? Boolean.FALSE : Boolean.TRUE, quoted.get("deliverable"));
        if (WINDOWS) {
            check.contains("and the offending argument is named",
                    String.valueOf(quoted.get("undeliverable_arguments")), "double quote");
            check.contains("with the same way out",
                    String.valueOf(quoted.get("resolution")), "prompt_delivery: stdin");
        }
        check.eq("a quote-free argument still goes through", Boolean.TRUE,
                DirectCliExecutor.deliverabilityCheck(prefixed("C:\\tools\\vendor.exe",
                        List.of("-p", "no quotes here at all"))).get("deliverable"));
        // Both halves of the rule are needed, and the second half is why. The JVM wraps an
        // argument only when it holds whitespace, so a quote in a value it never wrapped
        // survives — and this exact flag has been reaching Codex intact for months. A check
        // that refuses it is a false alarm that stops a working profile, which a first
        // version of this rule did on a live run.
        check.eq("a quoted config flag with no whitespace is left alone", Boolean.TRUE,
                DirectCliExecutor.deliverabilityCheck(prefixed("C:\\tools\\vendor.exe",
                        List.of("-c", "model_reasoning_effort=\"high\""))).get("deliverable"));

        // And the channel that survives a shim actually carries the prompt.
        Files.deleteIfExists(project.resolve("src/result.txt"));
        writeStdinProfile(home);
        writePolicy(home, "stub-review", "stub-stdin");
        RoleRunner.Outcome viaStdin = runRole(project, home, "implementer", "stdin", null, null, false);
        check.that("a profile that takes its prompt on stdin runs", viaStdin.ok());
        check.that("and the vendor really received it, not an empty stream",
                Files.isRegularFile(project.resolve("src/result.txt")));
        Map<String, Object> stdinReport =
                readJson(project.resolve(".oseer/runs/stdin/role-implementer.json"));
        check.eq("the delivery channel is recorded with the run", "stdin",
                stdinReport.get("prompt_delivery"));
        restore(project);
    }

    private static List<String> prefixed(String executable, List<String> arguments) {
        List<String> command = new java.util.ArrayList<>();
        command.add(executable);
        command.addAll(arguments);
        return command;
    }

    /** A vendor that reads its prompt from standard input and nowhere else. */
    private void writeStdinProfile(Path home) throws IOException {
        Files.writeString(home.resolve("profiles/stub-stdin.yaml"), """
                version: 1
                profile: stub-stdin
                role: implementer
                vendor: stdinvendor
                command: %s
                read_only: false
                args: ["-cp", %s, "dev.oseer.testing.StubVendor", "stdin"]
                prompt_delivery: stdin
                limits: { wall_clock_minutes: 2 }
                prompt_template: prompts/implementer.md
                json_schema: schemas/implementer.json
                artifact:
                  required_fields: [role, task_id, status, summary, files_changed]
                verification:
                  verified_on: "2026-08-26"
                """.formatted(yaml(javaExecutable()), yaml(absoluteClassPath())));
    }

    /**
     * A spent subscription is the one failure worth handing to a different vendor. These pin
     * what that costs an operator in transparency: which vendor ran out, what it said, what
     * the successor was told, and what happens when there is no successor left.
     */
    private void quotaFailoverChecks(Check check, Path project, Path home) throws Exception {
        writeProfile(home, "stub-spent", "reviewer", "spentvendor",
                "quota", true, "reviewer",
                "role, task_id, status, verdict, summary, findings");
        writePolicy(home, "stub-spent, stub-review", "stub-impl");

        UserConfig loadedUser = UserConfig.load(home);
        var permissive = dev.oseer.config.Policy.parse(Files.readString(home.resolve("policy.yaml"))
                .replace("failover: { on_quota_exhausted: auto }",
                        "failover: { on_quota_exhausted: auto, on_vendor_failure: auto, max_per_stage: 1 }")
                + "\nretry: { rate_limited: { max_attempts: 1, backoff_seconds: 7 } }\n", "fencing policy");
        UserConfig permissiveUser = new UserConfig(home, permissive, loadedUser.profiles(), Map.of(), true);
        for (String code : List.of("role_quota_exhausted", "role_rate_limited", "role_command_failed")) {
            int[] calls = {0};
            RoleRunner.Outcome unsettled = new RoleRunner(new ProcessRunner())
                    .withSleeper(millis -> { throw new AssertionError("an unsettled writer cannot sleep/retry"); })
                    .withExecutors((profile, processes, git) -> request -> {
                        calls[0]++;
                        return new dev.oseer.execution.RoleExecutor.Result(false, code, Duration.ZERO, "", null,
                                Map.of("process_tree_settled", false, "cost_usd", 0.01));
                    }).run(new ConfigLoader().load(project, "hello"), permissiveUser,
                            "reviewer", "unsettled-" + code, (String) null, null, false);
            check.eq("unsettled vendor overrides retry/failover: " + code, "role_process_unsettled", unsettled.code());
            check.eq("unsettled vendor never starts a successor: " + code, 1, calls[0]);
            check.eq("unsettled report agrees with the outcome: " + code,
                    "role_process_unsettled", unsettled.details().get("code"));
            check.eq("unsettled attempt journal agrees with the outcome: " + code, "role_process_unsettled",
                    ((Map<?, ?>) ((List<?>) unsettled.details().get("vendor_attempts")).get(0)).get("code"));
            check.eq("unsettled attempt keeps billed cost: " + code, 0.01, unsettled.details().get("attempts_cost_usd"));
            dev.oseer.execution.WorktreeLease.recover(project, true);
        }
        for (String code : List.of("role_output_limit_exceeded", "role_output_capture_failed")) {
            int[] calls = {0};
            RoleRunner.Outcome incomplete = new RoleRunner(new ProcessRunner())
                    .withExecutors((profile, processes, git) -> request -> {
                        calls[0]++;
                        return new dev.oseer.execution.RoleExecutor.Result(false, code, Duration.ZERO, "", null,
                                Map.of("process_tree_settled", true));
                    }).run(new ConfigLoader().load(project, "hello"), permissiveUser,
                            "reviewer", "capture-" + code, (String) null, null, false);
            check.eq("capture failure is explicit: " + code, code, incomplete.code());
            check.eq("capture failure never triggers auto vendor failover: " + code, 1, calls[0]);
        }
        RoleRunner.Outcome failedOver = runRole(project, home, "reviewer", "failover", null, null, false);
        check.that("a role whose first vendor ran out still completes", failedOver.ok());
        check.eq("because it was re-dispatched to another vendor", "stub-review", failedOver.profile());

        Map<String, Object> report = readJson(project.resolve(".oseer/runs/failover/role-reviewer.json"));
        check.eq("the run says which profile it fell back from",
                List.of("stub-spent"), report.get("failed_over_from"));
        check.that("both transcripts survive; the retry does not overwrite the refusal",
                Files.isRegularFile(project.resolve(".oseer/runs/failover/raw/reviewer.stdout.txt"))
                        && Files.isRegularFile(project.resolve(
                                ".oseer/runs/failover/raw/reviewer.attempt-2.stdout.txt")));
        String refusal = Files.readString(
                project.resolve(".oseer/runs/failover/raw/reviewer.stdout.txt"));
        check.contains("and the refusal is kept verbatim, retry window included",
                refusal, "try again at 9:21 PM");
        String evidence = Files.readString(project.resolve(".oseer/runs/failover/evidence.jsonl"));
        check.contains("the exhaustion is its own ledger event", evidence, "role_quota_exhausted");
        check.contains("naming the vendor that ran out", evidence, "spentvendor");
        RoleRunner pinned = new RoleRunner(new ProcessRunner()).atStage("reviewer");
        pinned.pinForRun("reviewer", "stub-spent");
        RoleRunner.Outcome pinnedSwap = pinned.run(new ConfigLoader().load(project, "hello"),
                UserConfig.load(home), "reviewer", "pinned-failover", (String) null, null, false);
        check.that("a pinned profile can fail over after quota", pinnedSwap.ok());
        check.eq("the exhausted pin is not reselected", "stub-review", pinnedSwap.profile());

        // Nothing left to fall back to: the run stops, and says which of the two situations
        // it is in — "nothing is configured" needs an operator, "everything is spent" needs time.
        writePolicy(home, "stub-spent", "stub-impl");
        RoleRunner.Outcome nowhere = runRole(project, home, "reviewer", "spent", null, null, false);
        check.that("a role with no vendor left fails", !nowhere.ok());
        check.eq("as an exhausted subscription, not as a broken configuration",
                "role_quota_exhausted", nowhere.code());
        check.contains("and tells the operator what would unblock it",
                String.valueOf(nowhere.details().get("resolution")), "another vendor");

        // A writing role can be cut off after it has already edited the tree. The vendor that
        // inherits the work is told so, rather than being handed a clean-looking task.
        Files.deleteIfExists(project.resolve("src/result.txt"));
        writeProfile(home, "stub-spent-impl", "implementer", "spentvendor",
                "quota-after-edit", false, "implementer",
                "role, task_id, status, summary, files_changed");
        writePolicy(home, "stub-review", "stub-spent-impl, stub-impl");
        RoleRunner.Outcome handover = runRole(project, home, "implementer", "handover", null, null, false);
        check.that("the successor finishes the work", handover.ok());
        check.eq("and it is a different profile", "stub-impl", handover.profile());
        String secondPrompt = Files.readString(
                project.resolve(".oseer/runs/handover/prompts/implementer.attempt-2.md"));
        check.contains("the successor is told it is continuing an interrupted run",
                secondPrompt, "continuing an interrupted run");
        check.contains("and that the tree already holds unreviewed edits",
                secondPrompt, "unreviewed");
        Map<String, Object> handoverReport =
                readJson(project.resolve(".oseer/runs/handover/role-implementer.json"));
        check.eq("the inheritance is recorded, not smoothed over",
                Boolean.TRUE, handoverReport.get("inherited_unfinished_work"));
        restore(project);
    }

    // ------------------------------------------------------------------ helpers


    /**
     * A writer cut off by a stall or timeout leaves a half-made tree. The next vendor starts
     * from the snapshot taken at the beginning of the dispatch, unless the policy keeps the
     * partial on purpose. Quota handover above is unchanged: that work may already be the product.
     */
    private void timeoutFailoverRestoreChecks(Check check, Path project, Path home) throws Exception {
        Files.deleteIfExists(project.resolve("src/result.txt"));
        writeProfile(home, "stub-hang-impl", "implementer", "hangvendor",
                "hang-after-edit", false, "implementer",
                "role, task_id, status, summary, files_changed");
        Path hanging = home.resolve("profiles/stub-hang-impl.yaml");
        Files.writeString(hanging, Files.readString(hanging)
                .replace("limits: { wall_clock_minutes: 2 }",
                        "limits: { wall_clock_minutes: 2, stall_seconds: 5 }"));
        writePolicy(home, "stub-review", "stub-hang-impl, stub-impl");
        Files.writeString(home.resolve("policy.yaml"), Files.readString(home.resolve("policy.yaml"))
                .replace("failover: { on_quota_exhausted: auto }",
                        "failover: { on_quota_exhausted: auto, on_vendor_failure: auto, max_per_stage: 1 }"));
        RoleRunner.Outcome restored = runRole(project, home, "implementer", "restore-stall", null, null, false);
        check.that("the successor still finishes after a stall", restored.ok());
        check.eq("and it is a different profile", "stub-impl", restored.profile());
        Map<String, Object> restoredReport =
                readJson(project.resolve(".oseer/runs/restore-stall/role-implementer.json"));
        check.eq("the tree was put back before the successor ran",
                Boolean.TRUE, restoredReport.get("restored_to_baseline"));
        check.that("the successor was not told it was finishing a half-made tree",
                restoredReport.get("inherited_unfinished_work") == null);
        Path patch = project.resolve(".oseer/runs/restore-stall/raw/implementer.partial.diff");
        check.that("the partial diff was saved as evidence", Files.isRegularFile(patch));
        check.contains("and it has the first writer's unfinished file",
                Files.readString(patch), "half of a change");
        String secondPrompt = Files.readString(
                project.resolve(".oseer/runs/restore-stall/prompts/implementer.attempt-2.md"));
        check.that("the successor prompt does not describe leftover unreviewed edits",
                !secondPrompt.contains("unreviewed"));

        // Two stalls in one dispatch: each attempt's patch keeps its own name, and a commit
        // the first writer made before stalling is in its patch, not lost with the reset.
        Files.deleteIfExists(project.resolve("src/result.txt"));
        writeProfile(home, "stub-commit-impl", "implementer", "commitvendor",
                "hang-after-commit", false, "implementer",
                "role, task_id, status, summary, files_changed");
        Path committing = home.resolve("profiles/stub-commit-impl.yaml");
        Files.writeString(committing, Files.readString(committing)
                .replace("limits: { wall_clock_minutes: 2 }",
                        "limits: { wall_clock_minutes: 2, stall_seconds: 5 }"));
        String singleStall = Files.readString(home.resolve("policy.yaml"));
        writePolicy(home, "stub-review", "stub-commit-impl, stub-hang-impl, stub-impl");
        Files.writeString(home.resolve("policy.yaml"), Files.readString(home.resolve("policy.yaml"))
                .replace("failover: { on_quota_exhausted: auto }",
                        "failover: { on_quota_exhausted: auto, on_vendor_failure: auto, max_per_stage: 2 }"));
        String headBefore = new ProcessRunner().run(List.of("git", "rev-parse", "HEAD"), project,
                java.time.Duration.ofSeconds(30)).stdout().strip();
        RoleRunner.Outcome twice = runRole(project, home, "implementer", "restore-twice", null, null, false);
        check.that("the third writer finishes after two stalls", twice.ok());
        Path firstPatch = project.resolve(".oseer/runs/restore-twice/raw/implementer.partial.diff");
        Path secondPatch = project.resolve(".oseer/runs/restore-twice/raw/implementer.attempt-2.partial.diff");
        check.contains("the first patch holds what the first writer committed before stalling",
                Files.isRegularFile(firstPatch) ? Files.readString(firstPatch) : "(missing)",
                "committed before the stall");
        check.contains("the second patch is its own file, with the second writer's edit",
                Files.isRegularFile(secondPatch) ? Files.readString(secondPatch) : "(missing)",
                "half of a change");
        check.eq("the report names the patch this restore wrote", "raw/implementer.attempt-2.partial.diff",
                readJson(project.resolve(".oseer/runs/restore-twice/role-implementer.json")).get("partial_diff"));
        check.eq("and the stalled writer's commit was moved back off HEAD", headBefore,
                new ProcessRunner().run(List.of("git", "rev-parse", "HEAD"), project,
                        java.time.Duration.ofSeconds(30)).stdout().strip());
        Files.writeString(home.resolve("policy.yaml"), singleStall);
        restore(project);

        Files.deleteIfExists(project.resolve("src/result.txt"));
        Files.writeString(home.resolve("policy.yaml"), Files.readString(home.resolve("policy.yaml"))
                .replace("max_per_stage: 1 }",
                        "max_per_stage: 1, continue_partial: true }"));
        RoleRunner.Outcome kept = runRole(project, home, "implementer", "keep-partial", null, null, false);
        check.that("continue_partial still lets the successor finish", kept.ok());
        Map<String, Object> keptReport =
                readJson(project.resolve(".oseer/runs/keep-partial/role-implementer.json"));
        check.eq("and records that it inherited the unfinished tree",
                Boolean.TRUE, keptReport.get("inherited_unfinished_work"));
        String keptPrompt = Files.readString(
                project.resolve(".oseer/runs/keep-partial/prompts/implementer.attempt-2.md"));
        check.contains("the successor is told the tree already holds unreviewed edits",
                keptPrompt, "unreviewed");
        restore(project);
    }

    private void jsonlRecoveryChecks(Check check) {
        String jsonl = """
                {"type":"thread.started","thread_id":"t1"}
                {"type":"item.completed","item":{"id":"item_0","type":"agent_message","text":"{\\"role\\":\\"reviewer\\",\\"verdict\\":\\"fail\\"}"}}
                {"type":"turn.completed","usage":{"input_tokens":3,"output_tokens":2}}
                """;
        Map<String, Object> recovered = DirectCliExecutor.extractJsonlAgentMessage(jsonl);
        check.eq("Codex JSONL agent_message JSON is recovered, not the trailing turn.completed",
                "fail", recovered == null ? null : recovered.get("verdict"));
        check.eq("plain-text agent_message is not mistaken for an artifact",
                null, DirectCliExecutor.extractJsonlAgentMessage("""
                        {"type":"item.completed","item":{"type":"agent_message","text":"ok"}}
                        {"type":"turn.completed","usage":{}}
                        """));
    }

    private void homeResolutionChecks(Check check) {
        // The launcher exports OSEER_HOME for the install directory. Reading the same name
        // for the config directory once put a user's starter configuration inside the
        // repository being gated.
        check.eq("the config home variable is distinct from the launcher's",
                "OSEER_CONFIG_HOME", UserConfig.HOME_ENVIRONMENT_VARIABLE);
        check.that("an unset override falls back to the user's home, never the working directory",
                System.getenv(UserConfig.HOME_ENVIRONMENT_VARIABLE) != null
                        || UserConfig.defaultHome().startsWith(Path.of(System.getProperty("user.home"))));
    }

    private void setupChecks(Check check, Path home) throws IOException {
        UserSetup.Result first = new UserSetup().run(home);
        check.that("setup creates a policy", first.created().contains("policy.yaml"));
        check.that("setup ships a verified Grok profile",
                first.created().contains("profiles/grok-review.yaml"));
        UserConfig loaded = UserConfig.load(home);
        check.that("the shipped Grok profile is marked verified",
                loaded.profiles().get("grok-review").verified());
        check.that("the shipped Claude profile is not, because its flags were never run",
                !loaded.profiles().get("claude-review").verified());
        check.that("the shipped Codex profile writes and is therefore left unverified",
                !loaded.profiles().get("codex-implement").verified()
                        && !loaded.profiles().get("codex-implement").readOnly());
        check.that("policy references resolve", loaded.danglingProfileReferences().isEmpty());
        check.that("setup ships a planner prompt next to the other three",
                first.created().contains("prompts/planner.md"));
        check.that("and a planner schema, never overwriting",
                first.created().contains("schemas/planner.json"));
        check.that("and does not put a planner in the shipped policy",
                !dev.oseer.config.Policy.parse(UserSetup.policyTemplate(), "policy.yaml")
                        .roles().containsKey("planner"));

        UserSetup.Result second = new UserSetup().run(home);
        check.that("a second setup overwrites nothing", second.created().isEmpty());
        check.that("and reports what it left alone", second.skipped().contains("policy.yaml"));
    }

    private void scaffoldProject(Path project) throws Exception {
        Files.createDirectories(project.resolve(".oseer/tasks"));
        Files.createDirectories(project.resolve("src"));
        // Acceptance commands go through a shell, and the two platforms do not share one.
        String existsCheck = WINDOWS
                ? "if exist src\\\\result.txt (exit /b 0) else (exit /b 1)"
                : "test -f src/result.txt";
        Files.writeString(project.resolve(".oseer/project.yaml"), """
                version: 1
                project: demo
                base_ref: HEAD
                checks:
                  fast: ["%s"]
                scopes:
                  app: ["src"]
                defaults:
                  checks: fast
                  risk: medium
                """.formatted(existsCheck));
        Files.writeString(project.resolve(".oseer/tasks/hello.yaml"), """
                version: 1
                id: hello
                goal: Create src/result.txt containing the word ok
                risk: medium
                scope: app
                authority:
                  workspace_write: true
                """);
        Files.writeString(project.resolve("README.md"), "seed\n");
        ProcessRunner runner = new ProcessRunner();
        runner.run(List.of("git", "init", "-q", "-b", "main", "."), project, Duration.ofSeconds(30));
        runner.run(List.of("git", "config", "user.email", "test@example.invalid"), project, Duration.ofSeconds(30));
        runner.run(List.of("git", "config", "user.name", "test"), project, Duration.ofSeconds(30));
        runner.run(List.of("git", "add", "-A"), project, Duration.ofSeconds(30));
        runner.run(List.of("git", "commit", "-qm", "base"), project, Duration.ofSeconds(30));
    }

    private void restore(Path project) throws Exception {
        Files.writeString(project.resolve("src/result.txt"), "ok");
    }

    /**
     * A profile whose command is this JVM and whose first argument selects a stand-in mode.
     * The role executor passes arguments as an argv array, so no shell quoting is involved
     * and the same profile text works on both platforms.
     */
    /**
     * A vendor stopped by its own turn ceiling, which is neither a verdict on the work nor a
     * spent subscription — and which cost money on the way to saying nothing.
     *
     * Both halves were measured on live runs and both were wrong. The failure arrived as a
     * bare `role_command_failed`, the same code as a broken flag, so the one knob worth
     * turning was named nowhere; the classifier that exists for exactly this was only
     * reachable on the exit-0 path, and both vendors that hit a ceiling exit 1. And the
     * envelope's `total_cost_usd` was read only after a valid artifact, so $1.33 of grok and
     * $4.88 of Opus were recorded as costing nothing at all — a ceiling that measures only
     * the calls that worked is not a ceiling.
     */
    /**
     * A generic-vendor writer override is the developer of the model that ran, and a
     * reviewer of that developer is not an independent reading. An unknown writer set
     * still admits a proven reviewer override as unproven.
     */
    private void writerDeveloperOverrideChecks(Check check, Path project, Path home) throws Exception {
        writeProfile(home, "generic-impl", "implementer", "local",
                "impl", false, "implementer", "role, task_id, status, summary, files_changed");
        Path implYaml = home.resolve("profiles/generic-impl.yaml");
        Files.writeString(implYaml, Files.readString(implYaml).replace(
                "\"--prompt-file\", \"{{prompt_file}}\"",
                "\"--prompt-file\", \"{{prompt_file}}\", \"--model\", \"{{model}}\""));
        writeProfile(home, "anthropic-review", "reviewer", "anthropic",
                "review", true, "reviewer", "role, task_id, status, verdict, summary, findings");
        Path reviewYaml = home.resolve("profiles/anthropic-review.yaml");
        Files.writeString(reviewYaml, Files.readString(reviewYaml).replace(
                "\"--prompt-file\", \"{{prompt_file}}\"",
                "\"--prompt-file\", \"{{prompt_file}}\", \"--model\", \"{{model}}\"")
                + "model: opus\n");
        writePolicy(home, "anthropic-review", "generic-impl");
        ConfigLoader.Loaded loaded = new ConfigLoader().load(project, "hello");
        UserConfig user = UserConfig.load(home);
        RoleRunner.Outcome wrote = new RoleRunner(new ProcessRunner())
                .atStage("implement")
                .overlay(dev.oseer.config.RunOverride.fromArgs(
                        new String[] {"--model", "implement=anthropic/claude-opus-4-6"}))
                .run(loaded, user, "implementer", "generic-writer",
                        dev.oseer.role.RoleResolver.Writers.NONE, null, List.of(), false,
                        RoleRunner.UNSTAGED);
        check.that("a proven model on a generic vendor still writes (" + wrote.code() + ")", wrote.ok());
        List<Map<String, Object>> attempts = objects(wrote.details().get("vendor_attempts"));
        check.eq("the attempt vendor is the model developer", "anthropic", attempts.get(0).get("vendor"));
        RoleRunner.Outcome same = new RoleRunner(new ProcessRunner())
                .run(loaded, user, "reviewer", "anthropic-reader", "anthropic", null, false);
        check.that("an Anthropic reviewer of that writer is not dispatched", !same.ok());
        check.eq("because it would read its own developer", "same_vendor_as_writer",
                same.rejected().get("anthropic-review"));
        RoleRunner.Outcome unprovenModel = new RoleRunner(new ProcessRunner())
                .atStage("implement")
                .overlay(dev.oseer.config.RunOverride.fromArgs(
                        new String[] {"--model", "implement=widget-9000"}))
                .run(loaded, user, "implementer", "generic-unproven",
                        dev.oseer.role.RoleResolver.Writers.NONE, null, List.of(), false,
                        RoleRunner.UNSTAGED);
        check.that("an unproven model on a generic vendor is refused", !unprovenModel.ok());
        check.contains("and the refusal names the generic vendor",
                String.valueOf(unprovenModel.details().get("message")), "generic vendor");
        RoleResolver.Writers unknown = new RoleResolver.Writers(Set.of(), Set.of(), false, false);
        RoleRunner.Outcome unprovenReading = new RoleRunner(new ProcessRunner())
                .atStage("review")
                .overlay(dev.oseer.config.RunOverride.fromArgs(
                        new String[] {"--model", "review=claude-opus-4-6"}))
                .run(loaded, user, "reviewer", "unproven-reading", unknown, null, List.of(), false,
                        RoleRunner.UNSTAGED);
        check.that("a proven reviewer override of unknown writers still runs ("
                + unprovenReading.code() + ")", unprovenReading.ok());
        check.eq("and stays unproven rather than independent", "unproven",
                unprovenReading.details().get("independence"));

        // B2: a generic local writer with a saved gateway alias marks developer_unproven
        // and never credits an Anthropic reviewer as independent.
        Files.writeString(implYaml, Files.readString(implYaml) + "model: gateway-alias\n");
        UserConfig aliasUser = UserConfig.load(home);
        RoleRunner.Outcome aliasWrote = new RoleRunner(new ProcessRunner())
                .atStage("implement")
                .run(loaded, aliasUser, "implementer", "generic-alias-writer",
                        dev.oseer.role.RoleResolver.Writers.NONE, null, List.of(), false,
                        RoleRunner.UNSTAGED);
        check.that("generic writer with saved gateway alias writes", aliasWrote.ok());
        List<Map<String, Object>> aliasAttempts = objects(aliasWrote.details().get("vendor_attempts"));
        check.eq("gateway alias attempt drops generic vendor", null, aliasAttempts.get(0).get("vendor"));
        check.eq("gateway alias attempt marks developer_unproven", true,
                aliasAttempts.get(0).get("developer_unproven"));
        RoleRunner.Outcome aliasReview = new RoleRunner(new ProcessRunner())
                .atStage("review")
                .run(loaded, aliasUser, "reviewer", "anthropic-after-local",
                        dev.oseer.role.RoleResolver.Writers.of("local"), null, List.of(), false,
                        RoleRunner.UNSTAGED);
        check.that("anthropic reviewer after local writer runs", aliasReview.ok());
        check.eq("local writer + anthropic reviewer is unproven, never independent", "unproven",
                aliasReview.details().get("independence"));

        // B3: per-run override on either side of a declared same_vendor_peer pair cannot earn
        // same_vendor_peer when the effective models match.
        writeProfile(home, "peer-openai-impl", "implementer", "openai",
                "impl", false, "implementer", "role, task_id, status, summary, files_changed");
        Path peerImplYaml = home.resolve("profiles/peer-openai-impl.yaml");
        Files.writeString(peerImplYaml, Files.readString(peerImplYaml).replace(
                "\"--prompt-file\", \"{{prompt_file}}\"",
                "\"--prompt-file\", \"{{prompt_file}}\", \"--model\", \"{{model}}\"")
                + "model: gpt-6-sol\n");
        writeProfile(home, "peer-openai-rev", "reviewer", "openai",
                "review", true, "reviewer", "role, task_id, status, verdict, summary, findings");
        Path peerRevYaml = home.resolve("profiles/peer-openai-rev.yaml");
        Files.writeString(peerRevYaml, Files.readString(peerRevYaml).replace(
                "\"--prompt-file\", \"{{prompt_file}}\"",
                "\"--prompt-file\", \"{{prompt_file}}\", \"--model\", \"{{model}}\"")
                + "model: gpt-6-astra\n");
        Files.writeString(home.resolve("policy.yaml"), """
                version: 1
                roles:
                  implementer:
                    profiles: [peer-openai-impl]
                    strategy: first
                    require_independent_vendor: false
                  reviewer:
                    profiles: [peer-openai-rev]
                    strategy: first
                    require_independent_vendor: false
                    same_vendor_peer: { implementer: peer-openai-impl, reviewer: peer-openai-rev }
                review:
                  required_for_risk: [medium, high]
                """);
        UserConfig peerUser = UserConfig.load(home);
        RoleResolver.Writers peerWriterSol = new RoleResolver.Writers(
                Set.of("openai"), Set.of("peer-openai-impl"), true, true, Set.of("gpt-6-sol"), true);
        RoleRunner.Outcome peerRevOverridden = new RoleRunner(new ProcessRunner())
                .atStage("review")
                .overlay(dev.oseer.config.RunOverride.fromArgs(
                        new String[] {"--model", "review=gpt-6-sol"}))
                .run(loaded, peerUser, "reviewer", "peer-rev-same-model", peerWriterSol, null,
                        List.of(), false, RoleRunner.UNSTAGED);
        check.that("peer reviewer overridden to writer model is refused", !peerRevOverridden.ok());
        check.eq("refusal names peer_same_model_as_writer", "peer_same_model_as_writer",
                peerRevOverridden.rejected().get("peer-openai-rev"));

        RoleRunner.Outcome peerWriterRanAstra = new RoleRunner(new ProcessRunner())
                .atStage("implement")
                .overlay(dev.oseer.config.RunOverride.fromArgs(
                        new String[] {"--model", "implement=gpt-6-astra"}))
                .run(loaded, peerUser, "implementer", "peer-writer-astra",
                        RoleResolver.Writers.NONE, null, List.of(), false, RoleRunner.UNSTAGED);
        check.that("peer writer overridden to gpt-6-astra runs", peerWriterRanAstra.ok());
        List<Map<String, Object>> peerWriterAttempts = objects(peerWriterRanAstra.details().get("vendor_attempts"));
        String actualWriterModel = String.valueOf(peerWriterAttempts.get(0).get("model_requested"));
        RoleResolver.Writers peerWriterAstra = new RoleResolver.Writers(
                Set.of("openai"), Set.of("peer-openai-impl"), true, true, Set.of(actualWriterModel), true);
        RoleRunner.Outcome peerRevDefault = new RoleRunner(new ProcessRunner())
                .atStage("review")
                .run(loaded, peerUser, "reviewer", "peer-writer-same-model", peerWriterAstra, null,
                        List.of(), false, RoleRunner.UNSTAGED);
        check.that("peer reviewer matching overridden writer model is refused", !peerRevDefault.ok());
        check.eq("writer-side override refusal names peer_same_model_as_writer", "peer_same_model_as_writer",
                peerRevDefault.rejected().get("peer-openai-rev"));

        // B3: alias-vs-concrete pre-dispatch refusal and served-model post-dispatch refusal.
        writeProfile(home, "peer-claude-impl", "implementer", "anthropic",
                "impl", false, "implementer", "role, task_id, status, summary, files_changed");
        Path claudeImplYaml = home.resolve("profiles/peer-claude-impl.yaml");
        Files.writeString(claudeImplYaml, Files.readString(claudeImplYaml).replace(
                "\"--prompt-file\", \"{{prompt_file}}\"",
                "\"--prompt-file\", \"{{prompt_file}}\", \"--model\", \"{{model}}\"")
                + "model: claude-opus-4-6\n");
        writeProfile(home, "peer-claude-rev", "reviewer", "anthropic",
                "review", true, "reviewer", "role, task_id, status, verdict, summary, findings");
        Path claudeRevYaml = home.resolve("profiles/peer-claude-rev.yaml");
        Files.writeString(claudeRevYaml, Files.readString(claudeRevYaml).replace(
                "\"--prompt-file\", \"{{prompt_file}}\"",
                "\"--prompt-file\", \"{{prompt_file}}\", \"--model\", \"{{model}}\"")
                + "model: claude-sonnet-4-6\n");
        Files.writeString(home.resolve("policy.yaml"), """
                version: 1
                roles:
                  implementer:
                    profiles: [peer-claude-impl]
                    strategy: first
                    require_independent_vendor: false
                  reviewer:
                    profiles: [peer-claude-rev]
                    strategy: first
                    require_independent_vendor: false
                    same_vendor_peer: { implementer: peer-claude-impl, reviewer: peer-claude-rev }
                review:
                  required_for_risk: [medium, high]
                """);
        UserConfig claudePeerUser = UserConfig.load(home);
        RoleResolver.Writers claudeWriterOpus = new RoleResolver.Writers(
                Set.of("anthropic"), Set.of("peer-claude-impl"), true, true,
                Set.of("claude-opus-4-6"), true);
        RoleRunner.Outcome aliasRefused = new RoleRunner(new ProcessRunner())
                .atStage("review")
                .overlay(dev.oseer.config.RunOverride.fromArgs(
                        new String[] {"--model", "review=opus"}))
                .run(loaded, claudePeerUser, "reviewer", "peer-claude-alias-opus", claudeWriterOpus, null,
                        List.of(), false, RoleRunner.UNSTAGED);
        check.that("native alias opus against concrete claude-opus-4-6 writer is refused",
                !aliasRefused.ok());
        check.eq("native alias refusal names peer_same_model_as_writer", "peer_same_model_as_writer",
                aliasRefused.rejected().get("peer-claude-rev"));

        // When a reviewer alias passes pre-dispatch (e.g. fable with no catalog target) but its
        // receipt reports the writer's exact served model, refuse the verdict and never credit peer.
        RoleRunner.Outcome servedSameModel = new RoleRunner(new ProcessRunner())
                .atStage("review")
                .overlay(dev.oseer.config.RunOverride.fromArgs(
                        new String[] {"--model", "review=fable"}))
                .withExecutors((profile, processes, git) -> request ->
                        new dev.oseer.execution.RoleExecutor.Result(true, "role_completed",
                                Duration.ofMillis(10), "",
                                Map.of("role", "reviewer", "task_id", "hello", "status", "ok",
                                        "verdict", "approve", "summary", "looks good", "findings", List.of()),
                                Map.of("model_reported", "claude-opus-4-6")))
                .run(loaded, claudePeerUser, "reviewer", "peer-claude-served-same", claudeWriterOpus, null,
                        List.of(), false, RoleRunner.UNSTAGED);
        check.that("served reviewer receipt matching writer exact model is not credited",
                !servedSameModel.ok());
        check.eq("served reviewer same-model refusal code is peer_same_model_as_writer",
                "peer_same_model_as_writer", servedSameModel.code());
        check.eq("served reviewer same-model independence is unproven, never same_vendor_peer",
                RoleResolver.UNPROVEN, servedSameModel.details().get("independence"));
    }

    private void turnCeilingChecks(Check check, Path project, Path home) throws Exception {
        writeProfile(home, "stub-ceiling", "reviewer", "ceilingvendor",
                "turn-ceiling", true, "reviewer",
                "role, task_id, status, verdict, summary, findings");
        writePolicy(home, "stub-ceiling", "stub-impl");

        RoleRunner.Outcome stopped = runRole(project, home, "reviewer", "ceiling", null, null, false);
        check.that("a role stopped at its turn ceiling fails", !stopped.ok());
        check.eq("named as a ceiling, not as an ordinary command failure",
                "role_turns_exhausted", stopped.code());
        check.contains("and the report names the knob that would move it",
                String.valueOf(stopped.details().get("resolution")), "--max-turns");
        check.contains("saying which profile carries it",
                String.valueOf(stopped.details().get("resolution")), "stub-ceiling");
        check.eq("the cost the vendor reported is recorded even though the call failed",
                1.33483082, stopped.details().get("cost_usd"));

        Map<String, Object> report = readJson(project.resolve(".oseer/runs/ceiling/role-reviewer.json"));
        check.eq("and it reaches the run's own evidence file", 1.33483082, report.get("cost_usd"));
        check.eq("with the turn count the vendor volunteered", 40L, report.get("num_turns"));

        // Not quota: a different vendor would meet the same ceiling on the same diff, so
        // failing over would buy an identical failure at twice the price.
        check.that("no failover is attempted for a ceiling",
                report.get("failed_over_from") == null);
    }

    private void writeProfile(Path home, String name, String role, String vendor, String stubMode,
                              boolean readOnly, String promptAndSchema, String requiredFields)
            throws IOException {
        Files.writeString(home.resolve("profiles/" + name + ".yaml"), """
                version: 1
                profile: %s
                role: %s
                vendor: %s
                command: %s
                read_only: %s
                args: ["-cp", %s, "dev.oseer.testing.StubVendor", "%s", "--prompt-file", "{{prompt_file}}"]
                limits: { wall_clock_minutes: 2 }
                prompt_template: prompts/%s.md
                json_schema: schemas/%s.json
                artifact:
                  required_fields: [%s]
                verification:
                  verified_on: "2026-08-26"
                """.formatted(name, role, vendor, yaml(javaExecutable()), readOnly,
                yaml(absoluteClassPath()), stubMode,
                promptAndSchema, promptAndSchema, requiredFields));
    }

    private void writeUnverifiedProfile(Path home, String name, String stubMode) throws IOException {
        Files.writeString(home.resolve("profiles/" + name + ".yaml"), """
                version: 1
                profile: %s
                role: reviewer
                vendor: unprovenvendor
                command: %s
                args: ["-cp", %s, "dev.oseer.testing.StubVendor", "%s"]
                prompt_template: prompts/reviewer.md
                json_schema: schemas/reviewer.json
                artifact:
                  required_fields: [role, task_id, status, verdict, summary, findings]
                verification:
                  probe: 'run it once before trusting it'
                """.formatted(name, yaml(javaExecutable()), yaml(absoluteClassPath()),
                stubMode));
    }

    /** Windows paths contain backslashes; a double-quoted YAML scalar keeps them intact. */
    private static String yaml(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private void writePolicy(Path home, String reviewers, String implementers) throws IOException {
        policy(home, reviewers, implementers, "auto");
    }

    /**
     * @param failover the policy's answer to a spent subscription. These scenarios were
     *                 written when routing around one was the only behaviour, so they say
     *                 `auto` outright; the shipped default is `confirm`, and has its own
     *                 checks below.
     */
    private void policy(Path home, String reviewers, String implementers, String failover)
            throws IOException {
        Files.writeString(home.resolve("policy.yaml"), """
                version: 1
                roles:
                  reviewer: { profiles: [%s], strategy: first, require_independent_vendor: true }
                  implementer: { profiles: [%s], strategy: first, require_independent_vendor: false }
                review: { required_for_risk: [medium, high] }
                failover: { on_quota_exhausted: %s }
                """.formatted(reviewers, implementers, failover));
    }

    private RoleRunner.Outcome runRole(Path project, Path home, String role, String runId,
                                       String implementerVendor, Path context, boolean dryRun)
            throws Exception {
        return runRole(project, home, role, runId, implementerVendor, context, dryRun, "hello");
    }

    private RoleRunner.Outcome runRole(Path project, Path home, String role, String runId,
                                       String implementerVendor, Path context, boolean dryRun,
                                       String task) throws Exception {
        ConfigLoader.Loaded loaded = new ConfigLoader().load(project, task);
        UserConfig user = UserConfig.load(home);
        return new RoleRunner(new ProcessRunner())
                .run(loaded, user, role, runId, implementerVendor, context, dryRun);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readJson(Path file) throws IOException {
        return (Map<String, Object>) Json.parse(Files.readString(file));
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> objects(Object value) {
        return (List<Map<String, Object>>) value;
    }

    private void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try { Files.deleteIfExists(path); } catch (IOException ignored) { }
            });
        }
    }
}
