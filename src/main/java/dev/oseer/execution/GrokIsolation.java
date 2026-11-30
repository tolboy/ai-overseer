package dev.oseer.execution;

import dev.oseer.config.Profile;
import dev.oseer.core.Platform;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * What a headless Grok role may reach. The first live loop run found the Grok implementer
 * running with {@code sandbox_profile: off} and the operator's own Telegram and Google MCP
 * servers live in its session: the CLI loads {@code ~/.grok/config.toml}, Claude's and
 * Cursor's MCP files and managed connectors unless told otherwise, and a role inherits all of
 * it. A role is not the operator.
 *
 * <p>For a direct {@code vendor: grok} role this adds, unless the profile already chose:
 * <ul>
 *   <li>{@code --sandbox workspace} for a writer, {@code --sandbox read-only} for a read-only
 *       role (Landlock/Seatbelt; Grok refuses to start when it cannot enforce one, so a broken
 *       sandbox fails the dispatch rather than running open). Windows has no Grok sandbox; there
 *       the flag is not added and the evidence says so, and the worktree is the boundary.</li>
 *   <li>{@code --deny mcp__*} when the profile declares no {@code mcp.config} of its own, so no
 *       inherited server's tool can be called, and the compat/managed MCP sources switched off in
 *       the child's environment.</li>
 * </ul>
 * A profile that passes {@code --sandbox off} (or {@code none}) is refused: that is the exact
 * configuration the loop flagged, and keeping it needs a deliberate edit, not a default.
 */
public final class GrokIsolation {

    static final Set<String> OPEN_SANDBOXES = Set.of("off", "none");

    private GrokIsolation() {}

    /** The decision for one dispatch; {@link #refusal} non-null means do not start. */
    public record Plan(List<String> command, Map<String, String> environment,
                       Map<String, Object> evidence, String refusal) {}

    public static boolean applies(Profile profile) {
        return profile != null && "grok".equalsIgnoreCase(String.valueOf(profile.vendor()))
                && (profile.runner() == null || "direct".equals(profile.runner()));
    }

    public static Plan plan(Profile profile, List<String> command) {
        return plan(profile, command, Platform.isWindows());
    }

    public static Plan plan(Profile profile, List<String> command, boolean windows) {
        Map<String, Object> evidence = new LinkedHashMap<>();
        if (!applies(profile)) return new Plan(command, Map.of(), evidence, null);
        List<String> out = new ArrayList<>(command);
        String declared = declaredSandbox(command);
        if (declared != null && OPEN_SANDBOXES.contains(declared.toLowerCase(Locale.ROOT))) {
            evidence.put("sandbox_profile", declared);
            return new Plan(command, Map.of(), evidence, "role_sandbox_disabled");
        }
        if (declared != null) {
            evidence.put("sandbox_profile", declared);
            evidence.put("sandbox_source", "profile");
        } else if (windows) {
            evidence.put("sandbox_profile", "unavailable");
            evidence.put("sandbox_source", "grok has no sandbox on Windows; the worktree is the boundary");
        } else {
            String chosen = profile.readOnly() ? "read-only" : "workspace";
            out.add("--sandbox");
            out.add(chosen);
            evidence.put("sandbox_profile", chosen);
            evidence.put("sandbox_source", "oseer");
        }
        Map<String, String> environment = new LinkedHashMap<>();
        if (profile.mcpConfig() == null) {
            out.add("--deny");
            out.add("mcp__*");
            environment.put("GROK_CLAUDE_MCPS_ENABLED", "0");
            environment.put("GROK_CURSOR_MCPS_ENABLED", "0");
            environment.put("GROK_CODEX_MCPS_ENABLED", "0");
            environment.put("GROK_MANAGED_MCPS_ENABLED", "0");
            evidence.put("mcp", "denied: the profile declares no mcp.config, inherited servers are not callable");
        } else {
            evidence.put("mcp", "profile-owned: " + profile.mcpConfig());
        }
        return new Plan(List.copyOf(out), Map.copyOf(environment), evidence, null);
    }

    static String declaredSandbox(List<String> command) {
        for (int i = 1; i < command.size(); i++) {
            String argument = command.get(i);
            if (argument.equals("--sandbox") && i + 1 < command.size()) return command.get(i + 1);
            if (argument.startsWith("--sandbox=")) return argument.substring("--sandbox=".length());
        }
        return null;
    }
}
