package dev.oseer.execution;

import dev.oseer.config.UserSetup;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Claude and Antigravity get live model lists from their own CLIs, and an unused Claude Code is visible. */
public final class ClaudeAgyCatalogTest implements Suite {
    public String name() { return "claude-agy-catalog"; }

    @SuppressWarnings("unchecked")
    public void run(Check check) throws Exception {
        String agyOutput = "Fetching available models...\n"
                + "gemini-4-neon-high\tGemini 4 Neon (High)\n"
                + "claude-opus-5-5-high\tClaude Opus 5.5 (High)\n"
                + "claude-opus-5-5-high\tduplicate\n"
                + "bad id\tignored\n";
        var agy = CliModelCatalog.parseAgyModels(agyOutput);
        check.eq("agy rows are parsed once each, without Claude (Claude runs through Claude Code)",
                List.of("gemini-4-neon-high"), agy.stream().map(m -> m.get("id")).toList());
        check.eq("agy labels are kept", "Gemini 4 Neon (High)", agy.get(0).get("label"));
        check.that("anthropic ids and Claude labels are recognised",
                CliModelCatalog.anthropicModel("anthropic/claude-x", "") && CliModelCatalog.anthropicModel("x", "Claude Y")
                        && !CliModelCatalog.anthropicModel("gemini-4-neon-high", "Gemini 4 Neon (High)"));

        String help = """
                  --mcp-config <configs...>             Load MCP servers
                  --model <model>                       Model for the current session. Provide
                                                        an alias for the latest model (e.g.
                                                        'fable', 'opus', or 'sonnet') or a
                                                        model's full name.
                  -n, --name <name>                     Set a display name for 'this'
                """;
        check.eq("claude --help aliases are read from the --model option only", List.of("fable", "opus", "sonnet"),
                CliModelCatalog.parseClaudeAliases(help).stream().map(m -> m.get("id")).toList());
        check.eq("no --model option, no aliases", List.of(), CliModelCatalog.parseClaudeAliases("usage: claude"));

        Path home = Files.createTempDirectory("oseer-claude-agy-");
        new UserSetup().run(home);
        Path project = Files.createTempDirectory("oseer-claude-agy-project-");
        Path cliHome = Files.createTempDirectory("oseer-claude-agy-cli-");
        VendorSettingsService.CliMetadata metadata = (client, executable, dir, ignored) -> switch (client) {
            // Raw rows, as a cache written before the Claude filter would hold them.
            case "agy" -> new VendorSettingsService.CliCatalogResult(List.of(
                    Map.of("id", "gemini-4-neon-high", "label", "Gemini 4 Neon (High)"),
                    Map.of("id", "claude-opus-5-5-high", "label", "Claude Opus 5.5 (High)")),
                    "Antigravity CLI agy models", null, "current");
            case "claude" -> new VendorSettingsService.CliCatalogResult(CliModelCatalog.parseClaudeAliases(help),
                    "Claude Code --help model aliases", null, "current");
            default -> null;
        };
        var service = new VendorSettingsService(home, project, name -> null,
                new ModelCheck(new dev.oseer.process.ProcessRunner(), name -> null, null), cliHome, metadata);
        var refreshed = (List<Map<String, Object>>) service.refresh(
                Set.of("cli-provider-anthropic", "cli-provider-antigravity")).get("results");
        for (var row : refreshed) {
            check.eq(row.get("vendor") + " catalog is available", "available", row.get("status"));
        }
        var cards = (List<Map<String, Object>>) service.list().get("vendors");
        var anthropic = cards.stream().filter(card -> "cli-provider-anthropic".equals(card.get("id"))).findFirst().orElseThrow();
        var ids = ((List<Map<String, Object>>) anthropic.get("models")).stream().map(m -> m.get("id")).toList();
        check.that("the Claude card offers the CLI's aliases", ids.containsAll(List.of("fable", "opus", "sonnet")));
        // M6: verified native Anthropic reviewer accepts catalog-offered alias (including fable and
        // any custom alias listed in the refreshed Claude CLI catalog).
        Path claudeReviewFile = home.resolve("profiles/claude-review.yaml");
        Files.writeString(claudeReviewFile, Files.readString(claudeReviewFile)
                .replace("verification:\n", "verification:\n  verified_on: \"2026-10-29\"\n"));
        var verifiedHome = dev.oseer.config.UserConfig.load(home);
        var claudeReview = verifiedHome.profiles().get("claude-review");
        check.that("claude-review loads as verified profile", claudeReview != null && claudeReview.verified());
        check.eq("verified native Anthropic reviewer accepts fable", null,
                dev.oseer.config.RunOverride.fromArgs(new String[] {"--model", "review=fable"})
                        .problem("review", claudeReview, verifiedHome.profiles(), verifiedHome));
        Path catalogFile = home.resolve("vendors/cli-provider-anthropic-catalog.json");
        if (Files.isRegularFile(catalogFile)) {
            Map<String, Object> parsedCatalog = new java.util.LinkedHashMap<>(
                    dev.oseer.json.Json.parseObject(Files.readString(catalogFile)));
            List<Object> models = new java.util.ArrayList<>((List<?>) parsedCatalog.get("models"));
            models.add(Map.of("id", "catalog_custom_alias", "label", "custom (Claude Code alias)"));
            parsedCatalog.put("models", models);
            Files.writeString(catalogFile, dev.oseer.json.Json.write(parsedCatalog));
        }
        dev.oseer.config.RunOverride customAliasOverride = dev.oseer.config.RunOverride.fromArgs(
                new String[] {"--use", "review=claude-review", "--model", "review=catalog_custom_alias"});
        check.eq("verified native Anthropic reviewer accepts another alias advertised by Claude CLI catalog", null,
                customAliasOverride.problem("review", claudeReview, verifiedHome.profiles(), verifiedHome));
        // End-to-end M6: peek and preview cast builders must propagate UserConfig so catalog-only
        // Claude aliases appear as the effective model in peek, overlayCast, and dispatchPreview.
        dev.oseer.role.RoleRunner peekRunner = new dev.oseer.role.RoleRunner(new dev.oseer.process.ProcessRunner())
                .availability(p -> true)
                .overlay(customAliasOverride);
        customAliasOverride.pin(peekRunner);
        dev.oseer.config.Profile peekedCustom = peekRunner.peek(project, verifiedHome, "review", "reviewer",
                dev.oseer.role.RoleResolver.Writers.of("openai"), 0);
        check.eq("RoleRunner.peek returns catalog-only Claude alias as effective model",
                "catalog_custom_alias", peekedCustom == null ? null : peekedCustom.model());
        List<Map<String, Object>> overlayCast = dev.oseer.run.CastPreview.of(verifiedHome, customAliasOverride);
        Map<String, Object> overlayRevRow = overlayCast.stream()
                .filter(r -> "review".equals(r.get("stage"))).findFirst().orElseThrow();
        check.eq("overlayCast reports catalog-only Claude alias as effective model",
                "catalog_custom_alias", overlayRevRow.get("model"));
        check.eq("overlayCast marks catalog-only Claude alias as from_overlay",
                Boolean.TRUE, overlayRevRow.get("from_overlay"));
        Files.createDirectories(project.resolve(".oseer/tasks"));
        Files.writeString(project.resolve(".oseer/project.yaml"),
                "version: 1\nproject: claude-alias-test\nbase_ref: HEAD\nchecks: {pass: ['echo ok']}\n");
        Files.writeString(project.resolve(".oseer/tasks/alias-task.yaml"),
                "version: 1\nid: alias-task\ngoal: test alias preview\nrisk: medium\nscope: [src]\nacceptance: ['echo ok']\n");
        dev.oseer.config.ConfigLoader.Loaded aliasLoaded = new dev.oseer.config.ConfigLoader()
                .load(project, "alias-task");
        List<Map<String, Object>> dispatchCast = dev.oseer.run.TaskLoop.dispatchPreview(
                project, aliasLoaded, verifiedHome, p -> true, customAliasOverride);
        Map<String, Object> dispatchRevRow = dispatchCast.stream()
                .filter(r -> "review".equals(r.get("stage"))).findFirst().orElseThrow();
        check.eq("dispatchPreview reports catalog-only Claude alias as effective model",
                "catalog_custom_alias", dispatchRevRow.get("model"));
        check.eq("dispatchPreview marks catalog-only Claude alias as from_overlay",
                Boolean.TRUE, dispatchRevRow.get("from_overlay"));
        dev.oseer.config.Profile genericRev = dev.oseer.config.Profile.parse("""
                version: 1
                profile: generic-rev
                role: reviewer
                vendor: local
                command: runner
                args: ["--model", "{{model}}"]
                read_only: true
                verification:
                  verified_on: "2026-10-29"
                """, "generic-rev.yaml");
        check.that("multi-developer/generic reviewer still refuses catalog-only Claude alias",
                dev.oseer.config.RunOverride.fromArgs(new String[] {"--model", "review=catalog_custom_alias"})
                        .problem("review", genericRev, Map.of("generic-rev", genericRev), verifiedHome) != null);
        var antigravity = cards.stream().filter(card -> "cli-provider-antigravity".equals(card.get("id"))).findFirst().orElseThrow();
        var agyIds = ((List<Map<String, Object>>) antigravity.get("models")).stream().map(m -> m.get("id")).toList();
        check.that("the Antigravity card offers its Gemini models", agyIds.contains("gemini-4-neon-high"));
        check.that("the Antigravity card never offers Claude (Claude runs through Claude Code)",
                agyIds.stream().noneMatch(id -> String.valueOf(id).startsWith("claude")));

        // A home without Claude profiles still says Claude Code is installed and signed in.
        Path bare = Files.createTempDirectory("oseer-claude-detect-");
        new UserSetup().run(bare);
        Files.delete(bare.resolve("profiles/claude-review.yaml"));
        Files.delete(bare.resolve("profiles/claude-visual-qa-mcp.yaml"));
        Files.delete(bare.resolve("profiles/claude-implement.yaml"));
        Files.delete(bare.resolve("profiles/claude-plan-review.yaml"));
        Path bin = Files.createTempDirectory("oseer-claude-bin-");
        Path claude = bin.resolve(System.getProperty("os.name", "").toLowerCase().contains("win") ? "claude.exe" : "claude");
        Files.writeString(claude, "#!/bin/sh\nexit 0\n");
        claude.toFile().setExecutable(true);
        Files.createDirectories(cliHome.resolve(".claude"));
        Files.writeString(cliHome.resolve(".claude/.credentials.json"), "{}");
        var detecting = new VendorSettingsService(bare, project, name -> "PATH".equals(name) ? bin.toString() : null,
                new ModelCheck(new dev.oseer.process.ProcessRunner(), name -> null, null), cliHome, metadata);
        var detected = (List<Map<String, Object>>) detecting.list().get("detected");
        var row = detected.stream().filter(d -> "claude".equals(d.get("client"))).findFirst().orElse(null);
        check.that("Claude Code on PATH with no profile is reported", row != null);
        if (row != null) {
            check.eq("as the Anthropic service", "anthropic", row.get("service"));
            check.eq("the credentials file counts as sign-in evidence even when auth status says otherwise",
                    "credentials_file_present", row.get("sign_in_evidence"));
            check.eq("and the next step adds the starter profiles", "oseer setup", row.get("next_step"));
        }
        check.that("a client a profile already uses is not repeated",
                ((List<Map<String, Object>>) service.list().get("detected")).stream().noneMatch(d -> "claude".equals(d.get("client"))));
    }
}
