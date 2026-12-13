package dev.oseer.config;

import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.util.List;
import java.util.Map;

/** #39: doctor names profiles whose model is unpinned or whose command is resolved on PATH. */
public final class ProfileWarningsTest implements Suite {
    @Override public String name() { return "profile-warnings"; }

    @Override public void run(Check check) {
        // PR #70 live L3: the newer of an answer and a key refusal decides what Connections shows.
        Map<String, Object> ok = Map.of("model", "m1", "profile", "p", "checked_at", "2026-12-12T10:00:00Z");
        Map<String, Object> refused = Map.of("model", "m2", "profile", "p", "code", "role_api_auth_invalid",
                "checked_at", "2026-12-13T10:00:00Z");
        check.eq("a later refusal wins over an older answer", "rejected", ConnectionService.authSummary(
                Map.of("answered", List.of(ok), "failed", List.of(refused))).get("state"));
        Map<String, Object> later = Map.of("model", "m1", "profile", "p", "checked_at", "2026-12-14T10:00:00Z");
        check.eq("a later answer clears an older refusal", "confirmed_by_model", ConnectionService.authSummary(
                Map.of("answered", List.of(ok, later), "failed", List.of(refused))).get("state"));
        Profile pinned = cli("pinned", "model: gemini-4-neon-high\n", "agy");
        Profile unpinned = cli("unpinned", "", "agy");
        Profile absolute = cli("absolute", "model: m\n", "/opt/tools/bin/agy");
        Profile missing = cli("missing", "model: m\n", "no-such-cli");
        Profile local = Profile.parse("""
                version: 1
                profile: local-only
                role: reviewer
                vendor: local
                command: ollama
                runner: local
                endpoint: http://127.0.0.1:11434/v1/chat/completions
                """, "local-only.yaml");

        List<Map<String, Object>> warnings = ProfileWarnings.of(
                List.of(pinned, unpinned, absolute, missing, local),
                profile -> !profile.command().equals("no-such-cli"));
        check.eq("one warning per problem", 4, warnings.size());
        check.eq("a bare command that is found is still named", "pinned", warnings.get(0).get("profile"));
        check.eq("as path-relative", "command_path_relative", warnings.get(0).get("code"));
        check.eq("at the advice level", "info", warnings.get(0).get("level"));
        check.eq("a missing model is a warning", "warning", warnings.get(1).get("level"));
        check.contains("with the way out", String.valueOf(warnings.get(0).get("message")), "absolute path");
        check.eq("an unpinned model is named", "unpinned", warnings.get(1).get("profile"));
        check.eq("with its code", "model_unset", warnings.get(1).get("code"));
        check.eq("and its bare command too", "command_path_relative", warnings.get(2).get("code"));
        check.eq("a bare command this process cannot find is named", "missing", warnings.get(3).get("profile"));
        check.eq("with its code", "command_not_on_path", warnings.get(3).get("code"));
        check.contains("and the way out", String.valueOf(warnings.get(3).get("message")), "absolute path");
        check.eq("an absolute command is never probed on PATH", List.of(),
                ProfileWarnings.of(List.of(absolute), profile -> false));
        check.eq("an HTTP runner needs no model or command warning", List.of(),
                ProfileWarnings.of(List.of(local), profile -> false));
    }

    private static Profile cli(String name, String model, String command) {
        return Profile.parse("""
                version: 1
                profile: %s
                role: reviewer
                vendor: google
                %scommand: "%s"
                read_only: true
                """.formatted(name, model, command), name + ".yaml");
    }
}
