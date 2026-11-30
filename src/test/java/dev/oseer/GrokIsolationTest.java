package dev.oseer;

import dev.oseer.config.Profile;
import dev.oseer.execution.GrokIsolation;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.util.List;
import java.util.Map;

/** A headless Grok role runs sandboxed and cannot call the operator's own MCP servers. */
public final class GrokIsolationTest implements Suite {
    @Override public String name() { return "grok isolation"; }

    @Override public void run(Check check) {
        List<String> base = List.of("grok", "--prompt-file", "/p", "--always-approve");

        var writer = GrokIsolation.plan(profile("implementer", false, "", ""), base, false);
        check.eq("a writer is sandboxed to its workspace", "workspace", after(writer.command(), "--sandbox"));
        check.eq("inherited MCP tools are denied", "mcp__*", after(writer.command(), "--deny"));
        check.eq("compat MCP sources are off in the child", "0", writer.environment().get("GROK_CLAUDE_MCPS_ENABLED"));
        check.eq("managed MCP is off in the child", "0", writer.environment().get("GROK_MANAGED_MCPS_ENABLED"));
        check.eq("evidence records the sandbox", "workspace", writer.evidence().get("sandbox_profile"));
        check.eq("the profile's own args are kept in front", base, writer.command().subList(0, base.size()));
        check.eq("nothing refused", null, writer.refusal());

        var reader = GrokIsolation.plan(profile("reviewer", true, "", ""), base, false);
        check.eq("a read-only role gets the read-only sandbox", "read-only", after(reader.command(), "--sandbox"));

        var chosen = GrokIsolation.plan(profile("implementer", false, "  - \"--sandbox\"\n  - \"strict\"\n", ""),
                List.of("grok", "--sandbox", "strict"), false);
        check.eq("a profile's own sandbox wins", "strict", after(chosen.command(), "--sandbox"));
        check.eq("and is not added twice", 1L, chosen.command().stream().filter("--sandbox"::equals).count());

        var off = GrokIsolation.plan(profile("implementer", false, "", ""), List.of("grok", "--sandbox", "off"), false);
        check.eq("sandbox off is refused, the loop's exact configuration", "role_sandbox_disabled", off.refusal());
        var offEq = GrokIsolation.plan(profile("implementer", false, "", ""), List.of("grok", "--sandbox=none"), false);
        check.eq("--sandbox=none is refused too", "role_sandbox_disabled", offEq.refusal());

        var windows = GrokIsolation.plan(profile("implementer", false, "", ""), base, true);
        check.eq("Windows has no grok sandbox: no flag added", null, after(windows.command(), "--sandbox"));
        check.eq("and the evidence says so", "unavailable", windows.evidence().get("sandbox_profile"));
        check.eq("MCP is still denied on Windows", "mcp__*", after(windows.command(), "--deny"));

        var owned = GrokIsolation.plan(profile("implementer", false, "  - \"{{mcp_config}}\"\n",
                "mcp:\n  config: unity.json\n"), base, false);
        check.eq("a profile-owned MCP config is not denied", null, after(owned.command(), "--deny"));

        var codex = GrokIsolation.plan(Profile.parse("""
                version: 1
                profile: codex-implement
                role: implementer
                vendor: codex
                command: codex
                read_only: false
                args: ["exec"]
                """, "codex.yaml"), List.of("codex", "exec"), false);
        check.eq("other vendors are untouched", List.of("codex", "exec"), codex.command());
        check.eq("and get no environment", Map.of(), codex.environment());

        for (String vendor : List.of("xai", "x-ai")) {
            Profile spelled = Profile.parse("version: 1\nprofile: grok-x\nrole: implementer\nvendor: " + vendor
                    + "\ncommand: grok\nread_only: false\nargs: [\"--prompt-file\", \"{{prompt_file}}\"]\n", "grok.yaml");
            check.that("vendor " + vendor + " is the Grok CLI too", GrokIsolation.applies(spelled));
            check.eq("and is sandboxed like it", "workspace",
                    after(GrokIsolation.plan(spelled, base, false).command(), "--sandbox"));
        }
        Profile launcher = Profile.parse("version: 1\nprofile: grok-x\nrole: reviewer\nvendor: someone\n"
                + "command: \"C:\\\\tools\\\\grok.exe\"\nread_only: true\nargs: [\"-p\"]\n", "grok.yaml");
        check.that("a launcher named grok is the Grok CLI whatever vendor it claims", GrokIsolation.applies(launcher));

        var reopened = GrokIsolation.plan(profile("implementer", false, "", ""),
                List.of("grok", "--sandbox", "workspace", "--sandbox", "off"), false);
        check.eq("a later --sandbox off overrides an earlier one, so it is refused",
                "role_sandbox_disabled", reopened.refusal());
        var dangling = GrokIsolation.plan(profile("implementer", false, "", ""),
                List.of("grok", "--prompt-file", "/p", "--sandbox"), false);
        check.eq("a --sandbox with no value is refused, not completed with a second flag",
                "role_sandbox_disabled", dangling.refusal());
        // Round-2 review M3: an end-of-options marker or another flag is not a sandbox name.
        var beforeMarker = GrokIsolation.plan(profile("implementer", false, "", ""),
                List.of("grok", "--sandbox", "--", "literal"), false);
        check.eq("--sandbox followed by -- is a missing value and is refused",
                "role_sandbox_disabled", beforeMarker.refusal());
        var beforeFlag = GrokIsolation.plan(profile("implementer", false, "", ""),
                List.of("grok", "--sandbox", "--prompt-file", "/p"), false);
        check.eq("--sandbox followed by another flag is refused too",
                "role_sandbox_disabled", beforeFlag.refusal());
        var named = GrokIsolation.plan(profile("implementer", false, "", ""),
                List.of("grok", "--sandbox", "workspace", "-p", "x"), false);
        check.eq("a real value followed by another flag is still accepted", null, named.refusal());
        var positional = GrokIsolation.plan(profile("implementer", false, "", ""),
                List.of("grok", "--prompt-file", "/p", "--", "literal"), false);
        check.eq("injected flags go before --, never into the positional tail",
                List.of("--", "literal"), positional.command().subList(positional.command().size() - 2,
                        positional.command().size()));
        check.eq("and are reported where they went", 3, positional.insertedAt());
        check.eq("the compat MCP sources are off even when the profile brings its own servers",
                "0", owned.environment().get("GROK_CURSOR_MCPS_ENABLED"));
        check.eq("managed too", "0", owned.environment().get("GROK_MANAGED_MCPS_ENABLED"));
    }

    private static Profile profile(String role, boolean readOnly, String extraArgs, String extra) {
        return Profile.parse("version: 1\nprofile: grok-x\nrole: " + role + "\nvendor: grok\ncommand: grok\n"
                + "read_only: " + readOnly + "\nargs:\n  - \"--prompt-file\"\n  - \"{{prompt_file}}\"\n"
                + extraArgs + extra, "grok.yaml");
    }

    private static String after(List<String> args, String flag) {
        int at = args.indexOf(flag);
        return at < 0 || at + 1 >= args.size() ? null : args.get(at + 1);
    }
}
