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
                       Map<String, Object> evidence, String refusal, int insertedAt, List<String> inserted) {
        public Plan(List<String> command, Map<String, String> environment,
                    Map<String, Object> evidence, String refusal) {
            this(command, environment, evidence, refusal, command == null ? 0 : command.size(), List.of());
        }
    }

    /**
     * A direct role that runs the Grok CLI: {@code vendor: grok}, {@code xai} or {@code x-ai}
     * (one vendor to {@link Profile#canonicalVendor}), or a launcher named {@code grok}.
     */
    public static boolean applies(Profile profile) {
        if (profile == null || !(profile.runner() == null || "direct".equals(profile.runner()))) return false;
        if ("x-ai".equals(Profile.canonicalVendor(profile.vendor()))) return true;
        String command = profile.command() == null ? "" : profile.command().strip().replace('\\', '/');
        String base = command.substring(command.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
        return base.matches("grok(?:[.](?:exe|cmd|bat))?");
    }

    public static Plan plan(Profile profile, List<String> command) {
        return plan(profile, command, Platform.isWindows());
    }

    public static Plan plan(Profile profile, List<String> command, boolean windows) {
        Map<String, Object> evidence = new LinkedHashMap<>();
        if (!applies(profile)) return new Plan(command, Map.of(), evidence, null);
        List<String> added = new ArrayList<>();
        List<String> declaredAll = declaredSandboxes(command);
        // The CLI takes the last value it is given, so every occurrence is judged: a
        // workspace sandbox followed by `--sandbox off` is an open one.
        for (String declared : declaredAll) {
            if (declared == null || declared.isBlank()
                    || OPEN_SANDBOXES.contains(declared.strip().toLowerCase(Locale.ROOT))) {
                evidence.put("sandbox_profile", declared == null || declared.isBlank() ? "(no value)" : declared);
                if (declaredAll.size() > 1) evidence.put("sandbox_declared", declaredAll);
                return new Plan(command, Map.of(), evidence, "role_sandbox_disabled");
            }
        }
        String declared = declaredAll.isEmpty() ? null : declaredAll.getLast();
        if (declared != null) {
            evidence.put("sandbox_profile", declared);
            evidence.put("sandbox_source", "profile");
            if (declaredAll.size() > 1) evidence.put("sandbox_declared", declaredAll);
        } else if (windows) {
            evidence.put("sandbox_profile", "unavailable");
            evidence.put("sandbox_source", "grok has no sandbox on Windows; the worktree is the boundary");
        } else {
            String chosen = profile.readOnly() ? "read-only" : "workspace";
            added.add("--sandbox");
            added.add(chosen);
            evidence.put("sandbox_profile", chosen);
            evidence.put("sandbox_source", "oseer");
        }
        // The compat and managed MCP sources are the operator's, whatever servers the profile
        // brings of its own, so they are switched off for every Grok role.
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("GROK_CLAUDE_MCPS_ENABLED", "0");
        environment.put("GROK_CURSOR_MCPS_ENABLED", "0");
        environment.put("GROK_CODEX_MCPS_ENABLED", "0");
        environment.put("GROK_MANAGED_MCPS_ENABLED", "0");
        if (profile.mcpConfig() == null) {
            added.add("--deny");
            added.add("mcp__*");
            evidence.put("mcp", "denied: the profile declares no mcp.config, inherited servers are not callable");
        } else {
            evidence.put("mcp", "profile-owned: " + profile.mcpConfig()
                    + "; the operator's Claude, Cursor, Codex and managed servers are switched off");
        }
        // Flags go before a `--` that ends option parsing; everything after it is positional.
        int at = command.indexOf("--");
        if (at < 1) at = command.size();
        List<String> out = new ArrayList<>(command);
        out.addAll(at, added);
        return new Plan(List.copyOf(out), Map.copyOf(environment), evidence, null, at, List.copyOf(added));
    }

    static List<String> declaredSandboxes(List<String> command) {
        List<String> found = new ArrayList<>();
        for (int i = 1; i < command.size(); i++) {
            String argument = command.get(i);
            if ("--".equals(argument)) break;
            if (argument.equals("--sandbox")) {
                // `--sandbox --`, `--sandbox --other` and a trailing `--sandbox` name no profile:
                // they are recorded as missing values, which the plan refuses.
                String value = i + 1 < command.size() ? command.get(i + 1) : null;
                if (value == null || value.startsWith("-")) {
                    found.add(null);
                } else {
                    found.add(value);
                    i++;
                }
            } else if (argument.startsWith("--sandbox=")) {
                found.add(argument.substring("--sandbox=".length()));
            }
        }
        return found;
    }

    static String declaredSandbox(List<String> command) {
        List<String> found = declaredSandboxes(command);
        return found.isEmpty() ? null : found.getLast();
    }
}
