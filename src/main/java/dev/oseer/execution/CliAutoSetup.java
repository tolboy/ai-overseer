package dev.oseer.execution;

import dev.oseer.config.ConfigFileStore;
import dev.oseer.config.Profile;
import dev.oseer.config.ProfileVerifier;
import dev.oseer.config.RosterCommand;
import dev.oseer.config.ServiceBinding;
import dev.oseer.config.UserConfig;
import dev.oseer.config.UserSetup;
import dev.oseer.core.OseerLog;
import dev.oseer.json.Json;
import dev.oseer.process.ProcessRunner;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Turns a vendor CLI found on this computer into profiles Overseer can use, without a person
 * writing YAML. Before this the vendors page said "Installed on this computer; no Overseer
 * profile uses it yet" and stopped there, while runs paid OpenRouter for Claude Opus although
 * Claude Code was installed and signed in.
 *
 * <p>For each CLI on PATH that no profile uses: install its starter profiles, run each one's
 * verification probe, and stamp the ones that answer. A verified CLI profile then takes the
 * place, in its role's roster, of an API profile for the same model vendor: a subscription the
 * person already has beats a per-token key. Whatever fails (not signed in, a CLI the vendor
 * retired) is written to {@code vendors/cli-setup.json}, and the vendors page shows it on the
 * CLI's card with a Try again button.
 */
public final class CliAutoSetup {
    private static final OseerLog LOG = OseerLog.of(CliAutoSetup.class);
    static final List<String> CLIENTS = List.of("claude", "agy", "codex", "grok", "gemini");
    /** A failed setup is tried again by itself after this long; Try again does it at once. */
    static final Duration RETRY_AFTER = Duration.ofHours(24);
    static final Duration PROBE_TIMEOUT = Duration.ofMinutes(4);

    /** Runs a profile's probe; the dashboard passes the real verifier, tests a stub. */
    public interface Verifier {
        ProfileVerifier.Probe probe(Profile profile, Path home) throws Exception;
    }

    private final Path home;
    private final Function<String, String> environment;
    private final Verifier verifier;

    public CliAutoSetup(Path home, Function<String, String> environment, Verifier verifier) {
        this.home = home;
        this.environment = environment;
        this.verifier = verifier;
    }

    /** The probe the CLI's own {@code oseer profiles --verify} runs. */
    public static Verifier realVerifier() {
        ProfileVerifier verifier = new ProfileVerifier(new ProcessRunner());
        return (profile, home) -> verifier.run(profile, home, PROBE_TIMEOUT, home);
    }

    static Path statusFile(Path home) {
        return home.resolve("vendors").resolve("cli-setup.json");
    }

    /** What the vendors page shows per CLI: state, profiles, and the message to act on. */
    @SuppressWarnings("unchecked")
    public static Map<String, Map<String, Object>> status(Path home) {
        try {
            Path file = statusFile(home);
            if (!Files.isRegularFile(file)) return Map.of();
            Map<String, Object> data = Json.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            Map<String, Map<String, Object>> out = new LinkedHashMap<>();
            if (data.get("clients") instanceof Map<?, ?> clients) {
                for (Map.Entry<?, ?> entry : clients.entrySet()) {
                    if (entry.getValue() instanceof Map<?, ?> row) {
                        out.put(String.valueOf(entry.getKey()), (Map<String, Object>) row);
                    }
                }
            }
            return out;
        } catch (Exception unreadable) {
            return Map.of();
        }
    }

    /**
     * Sets up every CLI that needs it. {@code only} limits it to one client (Try again), and
     * forces a retry of a recent failure. Returns the status rows it wrote.
     */
    public synchronized Map<String, Map<String, Object>> run(String only) throws Exception {
        Map<String, Map<String, Object>> status = new LinkedHashMap<>(status(home));
        UserConfig user = UserConfig.load(home);
        java.util.Set<String> used = new java.util.HashSet<>();
        for (Profile profile : user.profiles().values()) {
            // A starter `oseer setup` wrote and nobody touched is not a person's own profile:
            // counting it as "in use" meant a fresh installation never verified its CLIs.
            if (UserSetup.untouchedStarter(home, profile.name())) continue;
            used.add(ServiceBinding.client(profile.command()));
        }
        boolean changed = false;
        for (String client : CLIENTS) {
            if (only != null && !only.equals(client)) continue;
            if (VendorSettingsService.onPath(client, environment) == null) continue;
            Map<String, Object> previous = status.get(client);
            boolean ours = previous != null && previous.get("profiles") instanceof List<?> list && !list.isEmpty();
            // A person's own profile for this CLI is left alone, but it no longer hides the
            // starters that are missing: a logged-in Claude Code with a customised claude-review
            // never got claude-implement or claude-plan-review (PR #70 live review M1).
            // setUp installs only missing files and probes only what it installed.
            if (used.contains(client) && !ours && !missingStarter(client)) continue;
            boolean startersMissing = used.contains(client) && !ours && missingStarter(client);
            if (previous != null && only == null && !due(previous) && !newTemplate(client, previous)
                    && !startersMissing) continue;
            Map<String, Object> row = setUp(client, previous);
            status.put(client, row);
            changed = true;
        }
        if (only == null) {
            UserConfig latest = UserConfig.load(home);
            for (Profile profile : latest.profiles().values()) {
                if (!usableCli(profile, environment)) continue;
                List<String> replaced = preferCli(List.of(profile.name()), false);
                if (replaced.isEmpty()) continue;
                // Shown on the vendor card like a fresh setup's, not dropped: the person sees
                // which OpenRouter routes the CLI took over.
                LOG.warn("The verified CLI profile " + profile.name() + " replaced OpenRouter routes for the same vendor: "
                        + String.join(", ", replaced));
                String client = ServiceBinding.client(profile.command());
                // A CLI a person set up by hand has no row here; the log line is its notice.
                if (status.get(client) == null) continue;
                Map<String, Object> row = new LinkedHashMap<>(status.get(client));
                List<String> all = new ArrayList<>();
                if (row.get("replaced_api_profiles") instanceof List<?> earlier) {
                    for (Object name : earlier) all.add(String.valueOf(name));
                }
                for (String name : replaced) if (!all.contains(name)) all.add(name);
                row.put("replaced_api_profiles", all);
                status.put(client, row);
                changed = true;
            }
        }
        if (changed) write(status);
        return status;
    }

    /**
     * A release that ships a new starter for a CLI Overseer already set up (a Claude plan
     * reviewer, 2026-12-12) installs it on the next start; a "ready" client was otherwise never
     * looked at again. Only for clients Overseer set up, and only when the file is missing.
     */
    private boolean newTemplate(String client, Map<String, Object> previous) {
        if (!"ready".equals(String.valueOf(previous.get("state")))) return false;
        if (!(previous.get("profiles") instanceof List<?> ours) || ours.isEmpty()) return false;
        for (String name : UserSetup.profileTemplatesFor(client)) {
            if (!Files.exists(home.resolve("profiles").resolve(name + ".yaml"))) return true;
        }
        return false;
    }

    private boolean missingStarter(String client) {
        for (String name : UserSetup.profileTemplatesFor(client)) {
            if (!Files.exists(home.resolve("profiles").resolve(name + ".yaml"))) return true;
        }
        return false;
    }

    private static boolean due(Map<String, Object> previous) {
        String state = String.valueOf(previous.get("state"));
        if ("ready".equals(state) || "retired".equals(state)) return false;
        try {
            return Duration.between(Instant.parse(String.valueOf(previous.get("checked_at"))), Instant.now())
                    .compareTo(RETRY_AFTER) >= 0;
        } catch (RuntimeException unparsable) {
            return true;
        }
    }

    private Map<String, Object> setUp(String client, Map<String, Object> previous) throws Exception {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("client", client);
        row.put("checked_at", Instant.now().toString());
        if ("gemini".equals(client)) {
            // Google replaced Gemini CLI with Antigravity; its models reach Overseer through agy.
            row.put("state", "retired");
            row.put("message", "Gemini CLI is the old interface: Google replaced it with Antigravity (agy). "
                    + "Overseer reaches Gemini models through agy, so it sets up no gemini profile.");
            return row;
        }
        if (!UserSetup.hasTemplatesFor(client)) {
            row.put("state", "no_template");
            row.put("message", "Overseer has no starter profile for this CLI yet.");
            return row;
        }
        List<String> names = new ArrayList<>(UserSetup.installFor(home, client));
        for (String starter : UserSetup.profileTemplatesFor(client)) {
            if (!names.contains(starter) && UserSetup.untouchedStarter(home, starter)) names.add(starter);
        }
        if (previous != null && previous.get("profiles") instanceof List<?> earlier) {
            for (Object name : earlier) if (!names.contains(String.valueOf(name))) names.add(String.valueOf(name));
        }
        row.put("profiles", names);
        if (names.isEmpty()) {
            row.put("state", "ready");
            row.put("message", "Profiles for this CLI already exist.");
            return row;
        }
        List<String> verified = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        for (String name : names) {
            UserConfig user = UserConfig.load(home);
            Profile profile = user.profiles().get(name);
            if (profile == null) {
                problems.add(name + ": the profile does not load");
                continue;
            }
            if (profile.verified()) {
                verified.add(name);
                continue;
            }
            ProfileVerifier.Probe probe;
            try {
                probe = verifier.probe(profile, home);
            } catch (Exception failed) {
                problems.add(name + ": the probe could not start (" + failed.getMessage() + ")");
                continue;
            }
            if (!probe.ok()) {
                problems.add(name + ": " + explain(probe));
                continue;
            }
            Path file = home.resolve("profiles").resolve(name + ".yaml");
            String sha = ConfigFileStore.read(file).sha256();
            ProfileVerifier.Stamp stamp = new ProfileVerifier(new ProcessRunner())
                    .stamp(file, profile, LocalDate.now(), sha);
            if (stamp.written()) verified.add(name);
            else problems.add(name + ": " + stamp.message());
        }
        row.put("verified", verified);
        if (!verified.isEmpty()) {
            List<String> replaced = preferCli(verified, true);
            if (!replaced.isEmpty()) row.put("replaced_api_profiles", replaced);
        }
        if (problems.isEmpty()) {
            row.put("state", "ready");
            row.put("message", "Set up and verified: " + String.join(", ", verified) + ".");
        } else {
            row.put("state", verified.isEmpty() ? "failed" : "partial");
            row.put("message", String.join(" · ", problems));
        }
        return row;
    }

    /** The probe's own words first: a sign-in prompt or "command not found" is what a person acts on. */
    static String explain(ProfileVerifier.Probe probe) {
        String said = ((probe.stderrTail() == null ? "" : probe.stderrTail()) + " "
                + (probe.stdoutTail() == null ? "" : probe.stdoutTail())).strip().replaceAll("\\s+", " ");
        String lower = said.toLowerCase(java.util.Locale.ROOT);
        String hint;
        if (lower.contains("login") || lower.contains("log in") || lower.contains("sign in")
                || lower.contains("not authenticated") || lower.contains("unauthorized") || lower.contains("401")
                || lower.contains("api key")) {
            hint = "the CLI is not signed in. Sign in to your subscription in a terminal, then press Try again";
        } else if (probe.timedOut()) {
            hint = "the CLI did not answer in " + PROBE_TIMEOUT.toMinutes() + " minutes";
        } else {
            hint = ProfileVerifier.nextStep(probe);
        }
        if (said.length() > 300) said = said.substring(said.length() - 300);
        return said.isEmpty() ? hint : hint + " (it said: " + said + ")";
    }

    /**
     * Puts each verified CLI profile in its role's roster in place of an API profile for the same
     * model vendor (Claude Code instead of Claude through OpenRouter). With no such API profile,
     * the CLI profile joins the roster's end, so it is a choice on the board.
     */
    List<String> preferCli(List<String> verified) throws Exception {
        return preferCli(verified, true);
    }

    /**
     * Puts each verified CLI profile in its role's roster in place of an API profile for the same
     * model vendor (Claude Code instead of Claude through OpenRouter). When {@code addIfMissing}
     * is true and no such API profile is on the roster, the CLI profile joins the roster's end.
     */
    List<String> preferCli(List<String> verified, boolean addIfMissing) throws Exception {
        List<String> replaced = new ArrayList<>();
        for (String name : verified) {
            UserConfig user = UserConfig.load(home);
            Profile cli = user.profiles().get(name);
            if (cli == null || user.policy() == null || !user.policy().roles().containsKey(cli.role())) continue;
            // A stamp from another day is not a CLI that runs today: never trade a working route for it.
            if (!usableCli(cli, environment)) continue;
            List<String> roster = new ArrayList<>(user.policy().roles().get(cli.role()).profiles());
            boolean alreadyInRoster = roster.contains(name);
            String vendor = cli.independenceVendor();
            int at = -1;
            List<String> replacedHere = new ArrayList<>();
            for (int i = 0; i < roster.size(); i++) {
                Profile other = user.profiles().get(roster.get(i));
                if (other != null && "api".equals(other.runner()) && vendor != null
                        && vendor.equals(other.independenceVendor()) && throughOpenRouter(user, other)) {
                    if (at < 0) at = i;
                    replacedHere.add(roster.get(i));
                }
            }
            if (replacedHere.isEmpty() && (alreadyInRoster || !addIfMissing)) continue;
            replaced.addAll(replacedHere);
            List<String> next = new ArrayList<>();
            for (int i = 0; i < roster.size(); i++) {
                if (i == at && !alreadyInRoster) next.add(name);
                if (!replacedHere.contains(roster.get(i))) next.add(roster.get(i));
            }
            if (at < 0 && !alreadyInRoster) next.add(name);
            var outcome = new RosterCommand().run(home,
                    new String[] {"set", cli.role(), "--profiles", String.join(",", next)});
            if (!outcome.ok()) LOG.debug("Roster update for " + name + " refused: " + outcome.report());
        }
        return replaced;
    }

    /**
     * A verified subscription CLI whose executable is on this computer's PATH right now. The
     * board, the settings page and this pass all ask the same question before they let a CLI
     * stand in for a per-token route.
     */
    public static boolean usableCli(Profile profile, Function<String, String> environment) {
        if (profile == null || profile.connectionRef() != null || !profile.verified() || profile.harness() != null) return false;
        if (!"direct".equals(profile.runner()) && !"orca".equals(profile.runner())) return false;
        String client = ServiceBinding.client(profile.command());
        return client != null && CLIENTS.contains(client) && VendorSettingsService.onPath(client, environment) != null;
    }

    /**
     * Only the OpenRouter routes the settings page offers to replace. A route a person pointed
     * at their own endpoint (provider: custom, a loopback server) is theirs and stays.
     */
    public static boolean throughOpenRouter(UserConfig user, Profile profile) {
        if (profile.connectionRef() == null) return false;
        var connection = user.connections().get(profile.connectionRef());
        return connection != null && "openrouter".equals(connection.provider());
    }

    private void write(Map<String, Map<String, Object>> status) throws Exception {
        Path file = statusFile(home);
        Files.createDirectories(file.getParent());
        ModelCheck.atomicWrite(file, Json.write(Map.of("clients", status)));
    }
}
