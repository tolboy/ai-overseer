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
        check.eq("agy rows are parsed once each", List.of("gemini-4-neon-high", "claude-opus-5-5-high"),
                agy.stream().map(m -> m.get("id")).toList());
        check.eq("agy labels are kept", "Claude Opus 5.5 (High)", agy.get(1).get("label"));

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
            case "agy" -> new VendorSettingsService.CliCatalogResult(agy, "Antigravity CLI agy models", null, "current");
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
        check.that("the Claude card offers the CLI's aliases", ids.containsAll(List.of("opus", "sonnet")));
        var antigravity = cards.stream().filter(card -> "cli-provider-antigravity".equals(card.get("id"))).findFirst().orElseThrow();
        var agyIds = ((List<Map<String, Object>>) antigravity.get("models")).stream().map(m -> m.get("id")).toList();
        check.that("the Antigravity card offers Claude models agy lists", agyIds.contains("claude-opus-5-5-high"));

        // A home without Claude profiles still says Claude Code is installed and signed in.
        Path bare = Files.createTempDirectory("oseer-claude-detect-");
        new UserSetup().run(bare);
        Files.delete(bare.resolve("profiles/claude-review.yaml"));
        Files.delete(bare.resolve("profiles/claude-visual-qa-mcp.yaml"));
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
