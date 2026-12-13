package dev.oseer.execution;

import dev.oseer.config.ProfileVerifier;
import dev.oseer.config.UserConfig;
import dev.oseer.config.UserSetup;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Claude Code was installed and signed in, yet reviews paid OpenRouter for Claude Opus, and the
 * vendors page only said "no Overseer profile uses it yet". Overseer now sets the CLI up itself,
 * puts it in place of the same vendor's API profile, and says on the card what failed.
 */
public final class CliAutoSetupTest implements Suite {
    @Override public String name() { return "cli-auto-setup"; }

    @Override public void run(Check check) throws Exception {
        promptRefresh(check);
        reviewFindings(check);
        customisedProfileKeepsStartersComing(check);
        Path home = Files.createTempDirectory("oseer-cli-setup-");
        new UserSetup().run(home);
        // The starter roster, plus an API reviewer for Anthropic models, as the operator had.
        Files.writeString(home.resolve("profiles/openrouter-opus.yaml"), """
                version: 1
                profile: openrouter-opus
                role: reviewer
                runner: api
                connection: router
                model_vendor: anthropic
                model: anthropic/claude-opus-5.5
                read_only: true
                prompt_template: prompts/reviewer.md
                json_schema: schemas/reviewer.json
                enforce_schema: true
                limits:
                  wall_clock_minutes: 5
                  max_output_tokens: 128
                """);
        Files.createDirectories(home.resolve("connections"));
        Files.writeString(home.resolve("connections/router.yaml"), """
                version: 1
                connection: router
                provider: openrouter
                protocol: openai_chat
                base_url: 'https://openrouter.ai/api/v1'
                auth:
                  type: api_key
                  credential_ref: env:OSEER_TEST_ROUTER_KEY
                enabled: true
                """);
        for (String name : List.of("claude-review", "claude-implement", "claude-plan-review", "claude-visual-qa-mcp")) {
            Files.deleteIfExists(home.resolve("profiles/" + name + ".yaml"));
        }
        String policy = Files.readString(home.resolve("policy.yaml"));
        String reviewers = policy.lines().filter(l -> l.contains("profiles:") && l.contains("grok-review")).findFirst().orElseThrow();
        Files.writeString(home.resolve("policy.yaml"), policy.replace(reviewers,
                reviewers.substring(0, reviewers.indexOf("profiles:")) + "profiles: [grok-review, openrouter-opus]"));

        Path bin = Files.createTempDirectory("oseer-cli-setup-bin-");
        for (String cli : List.of("claude", "gemini")) Files.writeString(bin.resolve(cli + ".cmd"), "@echo off\n");
        for (String cli : List.of("claude", "gemini")) {
            Path unix = bin.resolve(cli);
            Files.writeString(unix, "#!/bin/sh\n");
            unix.toFile().setExecutable(true);
        }
        Function<String, String> environment = name -> switch (name) {
            case "PATH", "Path" -> bin.toString();
            case "PATHEXT" -> ".CMD";
            default -> null;
        };

        CliAutoSetup failing = new CliAutoSetup(home, environment, (profile, where) -> new ProfileVerifier.Probe(
                false, "claude -p", 1, false, "", "Invalid API key · Please run /login", null, List.of()));
        Map<String, Map<String, Object>> first = failing.run(null);
        Map<String, Object> claude = first.get("claude");
        check.eq("a CLI that is not signed in fails setup", "failed", claude.get("state"));
        check.contains("and the card says to sign in", String.valueOf(claude.get("message")), "not signed in");
        check.contains("with the CLI's own words", String.valueOf(claude.get("message")), "Please run /login");
        check.that("its starter profiles were written",
                Files.exists(home.resolve("profiles/claude-review.yaml")) && Files.exists(home.resolve("profiles/claude-implement.yaml")));
        check.that("a profile that needs a person's MCP server is not set up unattended",
                !Files.exists(home.resolve("profiles/claude-visual-qa-mcp.yaml")));
        check.eq("the retired Gemini CLI is named as retired", "retired", first.get("gemini").get("state"));
        check.contains("and points at Antigravity", String.valueOf(first.get("gemini").get("message")), "agy");
        check.that("the API reviewer loads", UserConfig.load(home).profiles().containsKey("openrouter-opus"));
        check.eq("an unverified CLI does not replace the API reviewer",
                List.of("grok-review", "openrouter-opus"), UserConfig.load(home).policy().roles().get("reviewer").profiles());

        var vendors = new VendorSettingsService(home, home, environment);
        List<Map<String, Object>> detected = vendors.detectedClients(UserConfig.load(home));
        Map<String, Object> card = detected.stream().filter(r -> "claude".equals(r.get("client"))).findFirst().orElse(null);
        check.that("the failed CLI stays on the vendors page", card != null);
        check.eq("with its setup state", "failed", card == null ? null : card.get("setup_state"));

        check.eq("a recent failure is not retried by itself", "failed",
                new CliAutoSetup(home, environment, (p, w) -> { throw new AssertionError("no probe"); })
                        .run(null).get("claude").get("state"));

        CliAutoSetup signedIn = new CliAutoSetup(home, environment, (profile, where) -> new ProfileVerifier.Probe(
                true, "claude -p", 0, false, "{\"result\":\"ok\"}", "", null, List.of()));
        Map<String, Object> retried = signedIn.run("claude").get("claude");
        check.eq("Try again after signing in sets it up", "ready", retried.get("state"));
        UserConfig after = UserConfig.load(home);
        check.that("the profiles are stamped", after.profiles().get("claude-review").verified()
                && after.profiles().get("claude-implement").verified());
        check.eq("the CLI takes the API profile's place for the same model vendor",
                List.of("grok-review", "claude-review"), after.policy().roles().get("reviewer").profiles());
        check.eq("and the replaced API profile is reported", List.of("openrouter-opus"), retried.get("replaced_api_profiles"));
        check.that("a CLI with no API twin joins its roster's end",
                after.policy().roles().get("implementer").profiles().contains("claude-implement"));
        check.that("a ready CLI leaves the detected list",
                vendors.detectedClients(after).stream().noneMatch(r -> "claude".equals(r.get("client"))));
        check.that("the Claude plan reviewer is set up too", after.profiles().containsKey("claude-plan-review")
                && after.profiles().get("claude-plan-review").verified());

        check.eq("a ready CLI is not probed again", "ready",
                new CliAutoSetup(home, environment, (p, w) -> { throw new AssertionError("no probe"); })
                        .run(null).get("claude").get("state"));
        // A later release ships a new starter for a CLI already set up: the next start adds it.
        Files.delete(home.resolve("profiles/claude-plan-review.yaml"));
        int[] probes = {0};
        Map<String, Object> upgraded = new CliAutoSetup(home, environment, (profile, where) -> {
            probes[0]++;
            return new ProbeOk().get();
        }).run(null).get("claude");
        check.eq("a new starter for a ready CLI is installed", "ready", upgraded.get("state"));
        check.eq("and only it is probed", 1, probes[0]);
        check.that("and verified", UserConfig.load(home).profiles().get("claude-plan-review").verified());

        // Even when the CLI is already ready and in the roster, a lingering same-vendor OpenRouter
        // profile in policy.yaml is removed while a non-CLI vendor (deepseek) remains untouched.
        Files.writeString(home.resolve("profiles/openrouter-deepseek.yaml"), """
                version: 1
                profile: openrouter-deepseek
                role: reviewer
                runner: api
                connection: router
                model_vendor: deepseek
                model: deepseek/deepseek-v3
                read_only: true
                prompt_template: prompts/reviewer.md
                json_schema: schemas/reviewer.json
                enforce_schema: true
                limits: { wall_clock_minutes: 5, max_output_tokens: 128 }
                """);
        String currentPolicy = Files.readString(home.resolve("policy.yaml"));
        String revLine = currentPolicy.lines().filter(l -> l.contains("profiles:") && l.contains("claude-review")).findFirst().orElseThrow();
        Files.writeString(home.resolve("policy.yaml"), currentPolicy.replace(revLine,
                revLine.substring(0, revLine.indexOf("profiles:"))
                        + "profiles: [grok-review, claude-review, openrouter-opus, openrouter-deepseek]"));
        Map<String, Object> lingering = new CliAutoSetup(home, environment,
                (p, w) -> { throw new AssertionError("no probe"); }).run(null).get("claude");
        // PR #70 review M2: the already-verified path reports what it replaced, not silently.
        check.that("and the card names the replaced route: " + lingering.get("replaced_api_profiles"),
                lingering.get("replaced_api_profiles") instanceof List<?> named && named.contains("openrouter-opus"));
        List<String> finalReviewers = UserConfig.load(home).policy().roles().get("reviewer").profiles();
        check.eq("verified CLI replaces lingering same-vendor OpenRouter profile without dropping non-CLI OpenRouter",
                List.of("grok-review", "claude-review", "openrouter-deepseek"), finalReviewers);
    }

    /** PR #70 review: no CLI on PATH, a custom route, a fresh install, a visual starter. */
    private static void reviewFindings(Check check) throws Exception {
        Path home = Files.createTempDirectory("oseer-cli-setup-review-");
        new UserSetup().run(home);
        Path bin = Files.createTempDirectory("oseer-cli-setup-review-bin-");
        for (String name : List.of("claude.cmd", "claude")) {
            Path file = bin.resolve(name);
            Files.writeString(file, name.endsWith(".cmd") ? "@echo off\n" : "#!/bin/sh\n");
            file.toFile().setExecutable(true);
        }
        Function<String, String> withClaude = name -> switch (name) {
            case "PATH", "Path" -> bin.toString();
            case "PATHEXT" -> ".CMD";
            default -> null;
        };
        check.that("a fresh home's starters are not someone's own profiles",
                UserSetup.untouchedStarter(home, "claude-review"));
        check.that("unattended setup leaves out the visual starter that needs an image and a person",
                !UserSetup.profileTemplatesFor("codex").contains("codex-visual-qa"));
        int[] probes = {0};
        var fresh = new CliAutoSetup(home, withClaude, (profile, where) -> {
            probes[0]++;
            return new ProbeOk().get();
        }).run(null);
        check.that("on a fresh installation the found CLI's starters are probed", probes[0] > 0);
        check.eq("and it is set up", "ready", fresh.get("claude") == null ? null : fresh.get("claude").get("state"));
        check.that("its reviewer is verified", UserConfig.load(home).profiles().get("claude-review").verified());

        // A custom route and an OpenRouter route for the same developer as the verified CLI.
        Files.createDirectories(home.resolve("connections"));
        Files.writeString(home.resolve("connections/mine.yaml"), """
                version: 1
                connection: mine
                provider: custom
                protocol: openai_chat
                base_url: 'http://127.0.0.1:9/v1'
                auth:
                  type: none
                enabled: true
                """);
        Files.writeString(home.resolve("connections/router.yaml"), """
                version: 1
                connection: router
                provider: openrouter
                protocol: openai_chat
                base_url: 'https://openrouter.ai/api/v1'
                auth:
                  type: api_key
                  credential_ref: env:OSEER_TEST_ROUTER_KEY
                enabled: true
                """);
        for (String[] route : new String[][] {{"local-opus", "mine"}, {"openrouter-opus", "router"}}) {
            Files.writeString(home.resolve("profiles/" + route[0] + ".yaml"), """
                    version: 1
                    profile: %s
                    role: reviewer
                    runner: api
                    connection: %s
                    model_vendor: anthropic
                    model: anthropic/claude-opus-5.5
                    read_only: true
                    prompt_template: prompts/reviewer.md
                    json_schema: schemas/reviewer.json
                    enforce_schema: true
                    limits: { wall_clock_minutes: 5, max_output_tokens: 128 }
                    """.formatted(route[0], route[1]));
        }
        String policy = Files.readString(home.resolve("policy.yaml"));
        String line = policy.lines().filter(l -> l.contains("profiles:") && l.contains("claude-review")).findFirst().orElseThrow();
        String indent = line.substring(0, line.indexOf("profiles:"));
        Files.writeString(home.resolve("policy.yaml"), policy.replace(line, indent + "profiles: [local-opus, openrouter-opus]"));
        Function<String, String> noPath = name -> switch (name) {
            case "PATHEXT" -> ".CMD";
            default -> null;
        };
        new CliAutoSetup(home, noPath, (p, w) -> { throw new AssertionError("no probe"); }).run(null);
        check.eq("with the CLI gone from PATH, a stale stamp replaces no working route",
                List.of("local-opus", "openrouter-opus"), UserConfig.load(home).policy().roles().get("reviewer").profiles());
        new CliAutoSetup(home, withClaude, (p, w) -> { throw new AssertionError("no probe"); }).run(null);
        List<String> reviewers = UserConfig.load(home).policy().roles().get("reviewer").profiles();
        check.that("the OpenRouter route gives way to the CLI", !reviewers.contains("openrouter-opus") && reviewers.contains("claude-review"));
        check.that("but a person's custom route stays", reviewers.contains("local-opus"));
    }

    /**
     * PR #70 live review M1: a person's own Claude profile no longer hides the starters that
     * are missing. Their profile is left as they wrote it; only the missing files are added.
     */
    private static void customisedProfileKeepsStartersComing(Check check) throws Exception {
        Path home = Files.createTempDirectory("oseer-cli-custom-");
        new UserSetup().run(home);
        Path review = home.resolve("profiles/claude-review.yaml");
        String mine = Files.readString(review).replace("wall_clock_minutes:", "wall_clock_minutes: 9 #") ;
        Files.writeString(review, mine.equals(Files.readString(review)) ? mine + "\n# my own reviewer\n" : mine);
        String customised = Files.readString(review);
        Files.deleteIfExists(home.resolve("profiles/claude-implement.yaml"));
        Files.deleteIfExists(home.resolve("profiles/claude-plan-review.yaml"));
        Path bin = Files.createTempDirectory("oseer-cli-custom-bin-");
        Files.writeString(bin.resolve("claude.cmd"), "@echo off\n");
        Path unix = bin.resolve("claude");
        Files.writeString(unix, "#!/bin/sh\n");
        unix.toFile().setExecutable(true);
        Function<String, String> environment = name -> switch (name) {
            case "PATH", "Path" -> bin.toString();
            case "PATHEXT" -> ".CMD";
            default -> null;
        };
        new CliAutoSetup(home, environment, (profile, where) -> new ProbeOk().get()).run(null);
        check.that("a missing Claude starter is added beside a person's own Claude profile",
                Files.exists(home.resolve("profiles/claude-implement.yaml")));
        check.eq("and the person's profile is left as they wrote it", customised, Files.readString(review));

        // PR #70 live review M2: a newer answer on the same account settles an older sign-in failure.
        String base = Files.readString(home.resolve("profiles/claude-implement.yaml")).replaceAll("(?m)^model:.*\\R", "");
        var profiles = List.of(
                dev.oseer.config.Profile.parse(base.replaceFirst("(?m)^profile: .*$", "profile: claude-review") + "\nmodel: claude-a\n", "a.yaml"),
                dev.oseer.config.Profile.parse(base.replaceFirst("(?m)^profile: .*$", "profile: claude-implement") + "\nmodel: claude-b\n", "b.yaml"));
        Map<String, Map<String, Object>> receipts = new java.util.HashMap<>();
        receipts.put("claude-implement", Map.of("ok", false, "code", "check_auth_required",
                "checked_at", "2026-11-03T10:00:00Z", "profile", "claude-implement"));
        receipts.put("claude-review", Map.of("ok", true, "code", "pong",
                "checked_at", "2026-12-13T06:16:00Z", "profile", "claude-review"));
        {
            check.eq("an older sign-in failure no longer makes the card partial", "answered",
                    CheckEvidence.status(profiles, List.of(), receipts).get("state"));
            receipts.put("claude-implement", Map.of("ok", false, "code", "check_auth_required",
                    "checked_at", "2026-12-14T10:00:00Z", "profile", "claude-implement"));
            check.eq("but a newer one still does", "partial",
                    CheckEvidence.status(profiles, List.of(), receipts).get("state"));
        }
    }

    private static final class ProbeOk {
        ProfileVerifier.Probe get() {
            return new ProfileVerifier.Probe(true, "claude -p", 0, false, "{\"result\":\"ok\"}", "", null, List.of());
        }
    }

    /**
     * Setup never overwrote a prompt, so a home set up months ago kept a planner prompt that
     * named none of the scenario grammar (live 2026-12-12). A copy setup wrote and nobody
     * touched now follows the shipped text; an edited copy is kept unless forced, and a forced
     * refresh keeps a backup.
     */
    private static void promptRefresh(Check check) throws Exception {
        Path home = Files.createTempDirectory("oseer-prompt-refresh-");
        new UserSetup().run(home);
        check.that("setup records what it wrote", Files.isRegularFile(home.resolve("prompts/.shipped.properties")));
        Path planner = home.resolve("prompts/planner.md");
        String shipped = Files.readString(planner);
        var nothing = UserSetup.refreshShared(home, false);
        check.that("a current home needs no refresh", nothing.updated().isEmpty() && nothing.kept().isEmpty());

        // An older shipped text: recorded as written by setup, then the template moved on.
        String older = "# planner prompt as shipped long ago\n";
        Files.writeString(planner, older);
        java.util.Properties record = new java.util.Properties();
        try (var in = Files.newBufferedReader(home.resolve("prompts/.shipped.properties"))) { record.load(in); }
        record.setProperty("prompts/planner.md", java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(older.getBytes(java.nio.charset.StandardCharsets.UTF_8))));
        try (var out = Files.newBufferedWriter(home.resolve("prompts/.shipped.properties"))) { record.store(out, null); }
        var refreshed = UserSetup.refreshShared(home, false);
        check.eq("an untouched older copy is refreshed", java.util.List.of("prompts/planner.md"), refreshed.updated());
        check.eq("to the shipped text", shipped, Files.readString(planner));

        // A person's edit is not overwritten without asking.
        Files.writeString(planner, shipped + "\nMy own rule.\n");
        var kept = UserSetup.refreshShared(home, false);
        check.eq("an edited copy is kept", java.util.List.of("prompts/planner.md"), kept.kept());
        check.contains("with the edit", Files.readString(planner), "My own rule.");
        var forced = UserSetup.refreshShared(home, true);
        check.eq("a forced refresh replaces it", java.util.List.of("prompts/planner.md"), forced.updated());
        check.eq("and keeps one backup", 1, forced.backups().size());
        check.contains("which holds the edit", Files.readString(home.resolve(forced.backups().get(0))), "My own rule.");
        check.eq("the copy is the shipped text again", shipped, Files.readString(planner));

        // PR #70 review M1: a home set up before digests were recorded has no record, so an
        // untouched copy of an earlier release is known by that release's digest.
        check.that("the planner prompt of 2026-12-01 is known as shipped", UserSetup.shippedBefore(
                "prompts/planner.md", "cee20268bb510defacb38ad23e5bd6cfa1282d7cb43bb2a0cb8b48811943cc18"));
        check.that("and the current one is not listed as old", !UserSetup.shippedBefore("prompts/planner.md",
                java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                        .digest(shipped.getBytes(java.nio.charset.StandardCharsets.UTF_8)))));
        // The `style=` grammar changed three shared prompts at once; each earlier text must refresh.
        for (String[] earlier : new String[][] {
                {"prompts/planner.md", "28339cf84445191716e8f7dccf454eb61d58caff6fa0bd7144f3c8e5265ee704"},
                {"prompts/plan-reviewer.md", "9a68e95dc881063f1c619cbdab45839a167777a05041491af3abf8228e17fa11"},
                {"prompts/reviewer.md", "ee15b28d361ca27d16360676d7e0cdf0553b156d1683bba2fda9c076436a5e27"}}) {
            check.that(earlier[0] + " from before style= is known as shipped",
                    UserSetup.shippedBefore(earlier[0], earlier[1]));
            String current = Files.readString(home.resolve(earlier[0]));
            check.that("and its current text is not listed as old", !UserSetup.shippedBefore(earlier[0],
                    java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                            .digest(current.getBytes(java.nio.charset.StandardCharsets.UTF_8)))));
            check.contains(earlier[0] + " now names the style step", current, "style=PROPERTY:VALUE");
        }
        check.that("an edit is not mistaken for a shipped text", !UserSetup.shippedBefore("prompts/planner.md",
                java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                        .digest((shipped + "\nMy own rule.\n").getBytes(java.nio.charset.StandardCharsets.UTF_8)))));

        // A missing prompt comes back.
        Files.delete(home.resolve("prompts/plan-reviewer.md"));
        check.that("a missing prompt is restored",
                UserSetup.refreshShared(home, false).updated().contains("prompts/plan-reviewer.md"));
    }
}
