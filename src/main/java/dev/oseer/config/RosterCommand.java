package dev.oseer.config;

import dev.oseer.core.OseerLog;
import dev.oseer.core.Platform;
import dev.oseer.yaml.Yaml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * {@code oseer roster}: see and change which profile fills which role, and a profile's
 * model/effort, without a YAML round-trip.
 *
 * <p>Delegates comment-preserving line-level YAML manipulation to {@link YamlLineEditor}.
 */
public final class RosterCommand {

    private static final OseerLog LOG = OseerLog.of(RosterCommand.class);

    public record Outcome(boolean ok, Map<String, Object> report, String text) {
        public int exitCode() { return ok ? 0 : 1; }
    }

    /** Split on the file's own newline so a rewrite can put the same one back. */
    static final class Document {
        final ConfigFileStore.Snapshot source;
        final String newline;
        final List<String> lines;

        Document(ConfigFileStore.Snapshot source, String newline, List<String> lines) {
            this.source = source;
            this.newline = newline;
            this.lines = lines;
        }

        static Document read(Path file) throws IOException {
            return from(ConfigFileStore.read(file));
        }

        static Document from(ConfigFileStore.Snapshot source) {
            String text = source.text();
            // PowerShell's Set-Content ends an LF text with one CRLF. Splitting such a file on CRLF
            // made it a single line, so no key was found. When endings are mixed, split on LF: a
            // stray CR stays on its own line and every untouched byte is written back.
            boolean everyLineCrlf = text.contains("\r\n") && !text.replace("\r\n", "").contains("\n");
            String newline = everyLineCrlf ? "\r\n" : "\n";
            String[] parts = text.split(Pattern.quote(newline), -1);
            List<String> lines = new ArrayList<>(parts.length);
            for (String part : parts) lines.add(part);
            return new Document(source, newline, lines);
        }

        String render() {
            return String.join(newline, lines);
        }
    }

    public Outcome run(Path home, String[] args) throws IOException {
        int index = 0;
        if (args.length > 0 && "roster".equals(args[index])) index++;
        if (index >= args.length || "--text".equals(args[index])) {
            boolean text = false;
            for (int i = index; i < args.length; i++) {
                if ("--text".equals(args[i])) {
                    text = true;
                } else if (args[i].startsWith("-")) {
                    return fail("usage", "roster: unknown flag '" + args[i] + "'",
                            home.resolve("policy.yaml"), null, null);
                } else {
                    return fail("usage", "roster: unknown argument '" + args[i] + "'",
                            home.resolve("policy.yaml"), null, null);
                }
            }
            return list(home, text);
        }
        return switch (args[index]) {
            case "set" -> set(home, args, index + 1);
            case "model" -> model(home, args, index + 1);
            default -> fail("usage", "roster: unknown subcommand '" + args[index] + "'",
                    home.resolve("policy.yaml"), null, null);
        };
    }

    public Outcome rewriteAndReparse(ConfigFileStore.Snapshot source, String edited, String parseKind,
                                     String successCode, List<String> before, List<String> after,
                                     Map<String, Object> extra) throws IOException {
        Path file = source.file();
        ConfigFileStore.Saved saved;
        try {
            saved = new ConfigFileStore().save(source, edited, candidate -> {
                if ("profile".equals(parseKind)) Profile.parse(candidate, file.toString());
                else Policy.parse(candidate, file.toString());
            }, "roster");
        } catch (ConfigFileStore.Refused refused) {
            return conflict(refused, file, extra);
        } catch (RuntimeException parseFailed) {
            Map<String, Object> extraFail = extra == null ? Map.of() : extra;
            return fail("reparse_failed", String.valueOf(parseFailed.getMessage()),
                    file, null, changed(before, after), extraFail);
        }
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("ok", true);
        report.put("code", successCode);
        report.put("file", file.toString());
        report.put("backup", saved.backup().toString());
        report.put("before_sha256", saved.beforeSha256());
        report.put("sha256", saved.sha256());
        report.put("changed", changed(before, after));
        if (extra != null) report.putAll(extra);
        return new Outcome(true, report, null);
    }

    static void unverify(List<String> lines, List<String> before, List<String> after) {
        YamlLineEditor.unverify(lines, before, after);
    }

    // ---------------------------------------------------------------- list

    private Outcome list(Path home, boolean text) throws IOException {
        Map<Path, ConfigFileStore.Snapshot> sources = new LinkedHashMap<>();
        UserConfig user = UserConfig.load(home, sources);
        Path policyFile = home.resolve("policy.yaml");
        Map<String, Object> report = new LinkedHashMap<>();
        boolean loaded = user.policy() != null;
        report.put("ok", loaded);
        report.put("code", loaded ? "roster" : (user.policyPresent() ? "policy_unreadable" : "policy_not_found"));
        report.put("file", policyFile.toString());
        report.put("backup", null);
        report.put("changed", null);
        report.put("home", home.toString());
        Map<String, String> versions = new LinkedHashMap<>();
        sources.forEach((path, source) -> versions.put(Platform.relativePortablePath(home, path), source.sha256()));
        report.put("file_versions", versions);

        List<Object> roles = new ArrayList<>();
        if (user.policy() != null) {
            for (Policy.RoleSpec spec : user.policy().roles().values()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("role", spec.role());
                row.put("strategy", spec.strategy());
                row.put("require_independent_vendor", spec.requireIndependentVendor());
                List<Object> profiles = new ArrayList<>();
                for (String name : spec.profiles()) profiles.add(profileRow(user, name, sources));
                row.put("profiles", profiles);
                roles.add(row);
            }
        }
        report.put("roles", roles);

        List<Object> workflow = new ArrayList<>();
        Workflow chain = user.policy() != null ? user.policy().workflow() : null;
        if (chain != null) {
            for (Workflow.Stage stage : chain.stages()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("stage", stage.name());
                row.put("run", stage.kind().jsonValue());
                if (stage.role() != null) {
                    row.put("role", stage.role());
                    row.put("fills", wouldFill(user, chain, stage));
                }
                row.put("when", stage.when());
                workflow.add(row);
            }
        }
        report.put("workflow", workflow);
        report.put("problems", user.problems());
        report.put("dangling_policy_references", user.danglingProfileReferences());
        return new Outcome(loaded, report, text ? renderText(report) : null);
    }

    private static String wouldFill(UserConfig user, Workflow chain, Workflow.Stage stage) {
        Policy.RoleSpec spec = user.policy() == null ? null : user.policy().roles().get(stage.role());
        if (spec == null) return null;
        List<String> eligible = new ArrayList<>();
        for (String name : spec.profiles()) {
            Profile profile = user.profiles().get(name);
            if (profile != null && profile.role().equals(stage.role())) eligible.add(name);
        }
        if (eligible.isEmpty()) return null;
        List<String> starters = eligible.stream().filter(name -> !spec.standby(name)).toList();
        if (!starters.isEmpty()) eligible = new ArrayList<>(starters);
        if ("first".equals(spec.strategy())) return eligible.get(0);
        return eligible.get(Math.floorMod(chain.rotationPositionOf(stage), eligible.size()));
    }

    private static Map<String, Object> profileRow(UserConfig user, String name,
                                                  Map<Path, ConfigFileStore.Snapshot> sources) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("profile", name);
        Profile profile = user.profiles().get(name);
        if (profile == null) {
            row.put("vendor", null);
            row.put("model", null);
            row.put("effort", null);
            row.put("runner", null);
            row.put("read_only", null);
            row.put("verified", null);
            return row;
        }
        row.put("vendor", profile.vendor());
        row.put("model", profile.model());
        row.put("effort", profile.effort());
        row.put("runner", profile.runner());
        row.put("read_only", profile.readOnly());
        ConfigFileStore.Snapshot source = sources.get(user.home().resolve("profiles").resolve(name + ".yaml"));
        row.put("verified", source == null ? null : verifiedOn(source.text()));
        return row;
    }

    private static String verifiedOn(String text) {
        try {
            Object parsed = Yaml.parse(text);
            if (!(parsed instanceof Map<?, ?> root)) return null;
            Object verification = root.get("verification");
            if (!(verification instanceof Map<?, ?> map)) return null;
            Object date = map.get("verified_on");
            return date == null ? null : String.valueOf(date);
        } catch (RuntimeException unreadable) {
            LOG.debug("Unable to read verification.verified_on from profile YAML", unreadable);
            return null;
        }
    }

    private static String renderText(Map<String, Object> report) {
        StringBuilder out = new StringBuilder();
        out.append("ROLE            STRATEGY  INDEPENDENT  PROFILES\n");
        if (report.get("roles") instanceof List<?> list) {
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> row)) continue;
                out.append(pad(String.valueOf(row.get("role")), 16));
                out.append(pad(String.valueOf(row.get("strategy")), 10));
                out.append(pad(String.valueOf(row.get("require_independent_vendor")), 13));
                out.append(renderProfileCells(row.get("profiles")));
                out.append('\n');
            }
        }
        out.append("\nWORKFLOW\n");
        if (report.get("workflow") instanceof List<?> list) {
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> row)) continue;
                out.append("  ").append(row.get("stage"));
                out.append("  run=").append(row.get("run"));
                if (row.get("role") != null) out.append("  role=").append(row.get("role"));
                if (row.get("fills") != null) out.append("  fills=").append(row.get("fills"));
                Object when = row.get("when");
                out.append("  when=").append(when instanceof List<?> w && w.isEmpty() ? "always" : when);
                out.append('\n');
            }
        }
        out.append("\nPROBLEMS\n");
        if (report.get("problems") instanceof Map<?, ?> map && !map.isEmpty()) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                out.append("  ").append(entry.getKey()).append(": ").append(entry.getValue()).append('\n');
            }
        } else {
            out.append("  (none)\n");
        }
        out.append("\nDANGLING_POLICY_REFERENCES\n");
        if (report.get("dangling_policy_references") instanceof List<?> list && !list.isEmpty()) {
            for (Object item : list) out.append("  ").append(item).append('\n');
        } else {
            out.append("  (none)\n");
        }
        return out.toString();
    }

    private static String renderProfileCells(Object profiles) {
        if (!(profiles instanceof List<?> list) || list.isEmpty()) return "-";
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) out.append(" | ");
            if (!(list.get(i) instanceof Map<?, ?> row)) continue;
            out.append(row.get("profile"))
                    .append(" vendor=").append(row.get("vendor"))
                    .append(" model=").append(row.get("model"))
                    .append(" effort=").append(row.get("effort"))
                    .append(" runner=").append(row.get("runner"))
                    .append(" read_only=").append(row.get("read_only"))
                    .append(" verified=").append(row.get("verified"));
        }
        return out.toString();
    }

    private static String pad(String value, int width) {
        return value.length() >= width ? value + " " : value + " ".repeat(width - value.length());
    }

    // ---------------------------------------------------------------- set

    private Outcome set(Path home, String[] args, int from) throws IOException {
        Path policyFile = home.resolve("policy.yaml");
        String role = null;
        String profilesRaw = null;
        String strategy = null;
        String expectedSha256 = null;
        boolean allowMissing = false;
        for (int i = from; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "--expected-sha256" -> {
                    if (i + 1 >= args.length || !args[i + 1].matches("(?i)[a-f0-9]{64}")) {
                        return fail("usage", "--expected-sha256 needs a 64-character SHA-256", policyFile, null, null);
                    }
                    expectedSha256 = args[++i];
                }
                case "--profiles" -> {
                    if (i + 1 >= args.length) {
                        return fail("usage", "roster set --profiles needs a value", policyFile, null, null);
                    }
                    profilesRaw = args[++i];
                }
                case "--strategy" -> {
                    if (i + 1 >= args.length) {
                        return fail("usage", "roster set --strategy needs a value", policyFile, null, null);
                    }
                    strategy = args[++i];
                }
                case "--allow-missing" -> allowMissing = true;
                default -> {
                    if (arg.startsWith("-")) {
                        return fail("usage", "roster set: unknown flag '" + arg + "'", policyFile, null, null);
                    }
                    if (role != null) {
                        return fail("usage", "roster set: unexpected argument '" + arg + "'", policyFile, null, null);
                    }
                    role = arg;
                }
            }
        }
        if (role == null || profilesRaw == null) {
            return fail("usage", "roster set <role> --profiles a,b[,c] [--strategy first|rotate]",
                    policyFile, null, null);
        }
        if (!Profile.ROLES.contains(role)) {
            return fail("role_unknown", "role '" + role + "' is not a known role; expected one of "
                    + Profile.ROLES, policyFile, null, null);
        }
        if (strategy != null && !Policy.STRATEGIES.contains(strategy)) {
            return fail("strategy_unknown", "strategy must be one of " + Policy.STRATEGIES + ", got " + strategy,
                    policyFile, null, null);
        }
        List<String> names = splitNames(profilesRaw);
        if (names.isEmpty()) {
            return fail("usage", "roster set --profiles must list at least one profile", policyFile, null, null);
        }

        for (String name : names) {
            Path profileFile = home.resolve("profiles").resolve(name + ".yaml");
            if (!Files.isRegularFile(profileFile)) {
                if (allowMissing) continue;
                return fail("profile_not_found", "profile '" + name + "' does not exist under profiles/",
                        policyFile, null, null);
            }
            Profile profile;
            try {
                profile = Profile.parse(Files.readString(profileFile, StandardCharsets.UTF_8), profileFile.toString());
            } catch (RuntimeException unreadable) {
                return fail("profile_unreadable", String.valueOf(unreadable.getMessage()), profileFile, null, null);
            }
            if (!role.equals(profile.role())) {
                return fail("profile_role_mismatch", "profile '" + name + "' has role '"
                        + profile.role() + "', not '" + role + "'", policyFile, null, null);
            }
        }

        if (!Files.isRegularFile(policyFile)) {
            return fail("policy_not_found", "no policy.yaml under " + home, policyFile, null, null);
        }
        Document document = Document.read(policyFile);
        try {
            ConfigFileStore.expect(document.source, expectedSha256);
        } catch (ConfigFileStore.Refused refused) {
            return conflict(refused, policyFile, Map.of());
        }
        List<String> before = new ArrayList<>();
        List<String> after = new ArrayList<>();
        String editError = YamlLineEditor.applySet(document.lines, role, names, strategy, before, after);
        if (editError != null) {
            return fail("policy_line_not_found", editError, policyFile, null, null);
        }
        return rewriteAndReparse(document.source, document.render(), "policy", "roster_set",
                before, after, Map.of());
    }

    // ---------------------------------------------------------------- model

    private Outcome model(Path home, String[] args, int from) throws IOException {
        Path profilesDir = home.resolve("profiles");
        String name = null;
        String model = null;
        String effort = null;
        boolean keepVerified = false;
        String expectedSha256 = null;
        for (int i = from; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "--expected-sha256" -> {
                    if (i + 1 >= args.length || !args[i + 1].matches("(?i)[a-f0-9]{64}")) {
                        return fail("usage", "--expected-sha256 needs a 64-character SHA-256", profilesDir, null, null);
                    }
                    expectedSha256 = args[++i];
                }
                case "--model" -> {
                    if (i + 1 >= args.length) {
                        return fail("usage", "roster model --model needs a value", profilesDir, null, null);
                    }
                    model = args[++i];
                }
                case "--effort" -> {
                    if (i + 1 >= args.length) {
                        return fail("usage", "roster model --effort needs a value", profilesDir, null, null);
                    }
                    effort = args[++i];
                }
                case "--keep-verified" -> keepVerified = true;
                default -> {
                    if (arg.startsWith("-")) {
                        return fail("usage", "roster model: unknown flag '" + arg + "'", profilesDir, null, null);
                    }
                    if (name != null) {
                        return fail("usage", "roster model: unexpected argument '" + arg + "'", profilesDir, null, null);
                    }
                    name = arg;
                }
            }
        }
        if (name == null || model == null) {
            return fail("usage", "roster model <profile> --model X [--effort Y] [--keep-verified]",
                    profilesDir, null, null);
        }
        Path file = profilesDir.resolve(name + ".yaml");
        if (!Files.isRegularFile(file)) {
            return fail("profile_not_found", "profile '" + name + "' does not exist under profiles/",
                    file, null, null);
        }
        Document document = Document.read(file);
        try {
            ConfigFileStore.expect(document.source, expectedSha256);
        } catch (ConfigFileStore.Refused refused) {
            return conflict(refused, file, Map.of());
        }
        Profile profile;
        try {
            profile = Profile.parse(document.source.text(), file.toString());
        } catch (RuntimeException unreadable) {
            return fail("profile_unreadable", String.valueOf(unreadable.getMessage()), file, null, null);
        }
        if (effort != null) {
            Outcome refused = refuseEffort(effort, model, profile, file);
            if (refused != null) return refused;
        }
        Outcome unforwarded = refuseUnforwardedModel(profile, file);
        if (unforwarded != null) return unforwarded;

        List<String> before = new ArrayList<>();
        List<String> after = new ArrayList<>();
        String editError = YamlLineEditor.applyModel(document.lines, model, effort, keepVerified, before, after);
        if (editError != null) {
            return fail("policy_line_not_found", editError, file, null, null);
        }
        if ("direct".equals(profile.runner()) && profile.model() != null) {
            YamlLineEditor.forwardModel(document.lines, profile.model(), before, after);
            String unreached = unreachedModel(document.render(), file, profile.model());
            if (unreached != null) return fail("model_not_forwarded", unreached, file, null, null);
        }
        if (!keepVerified && stillVerified(document.render(), file)) {
            return fail("verification_not_cleared", "profile '" + name + "' would still read as "
                    + "verified after the model change: roster could not find verification.verified_on "
                    + "in the layout this file uses, and the new model has not been checked. Nothing "
                    + "was written. Remove verified_on by hand, or pass --keep-verified if the stamp "
                    + "really covers the new model", file, null, null);
        }
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("verify_with", "oseer profiles --verify " + name);
        extra.put("profile", name);
        String probeWarning = YamlLineEditor.probeWarning(document.lines, profile.verificationProbe() != null);
        if (probeWarning != null) extra.put("probe_warning", probeWarning);
        return rewriteAndReparse(document.source, document.render(), "profile", "roster_model",
                before, after, extra);
    }

    private static Outcome refuseUnforwardedModel(Profile profile, Path file) {
        if (!"direct".equals(profile.runner())) return null;
        boolean placeholder = profile.args().stream().anyMatch(a -> a.contains("{{model}}"));
        boolean literal = profile.model() != null && profile.args().contains(profile.model());
        if (placeholder || literal) return null;
        return fail("model_not_forwarded", "profile '" + profile.name() + "' passes no model to "
                + "the vendor: its args carry neither {{model}} nor the current model"
                + (profile.model() == null ? "" : " '" + profile.model() + "'")
                + ", so a new name would only be a label and the vendor would keep its default. "
                + "Add the vendor's model flag followed by \"{{model}}\" to args, then run this again",
                file, null, null);
    }

    private static String unreachedModel(String rewritten, Path file, String oldModel) {
        Profile parsed;
        try {
            parsed = Profile.parse(rewritten, file.toString());
        } catch (RuntimeException unreadable) {
            return null;
        }
        boolean placeholder = parsed.args().stream().anyMatch(a -> a.contains("{{model}}"));
        if (placeholder && !parsed.args().contains(oldModel)) return null;
        return "profile '" + parsed.name() + "' spells the model '" + oldModel + "' in args in "
                + "a way roster could not rewrite, so the vendor would still be asked for it; "
                + "nothing was written. Replace that args item with \"{{model}}\" by hand, then run "
                + "this again";
    }

    private static boolean stillVerified(String rewritten, Path file) {
        try {
            return Profile.parse(rewritten, file.toString()).verified();
        } catch (RuntimeException unreadable) {
            return false;
        }
    }

    private static Outcome refuseEffort(String effort, String model, Profile profile, Path file) {
        if (!effort.matches("[a-z][a-z0-9_-]*")) {
            return fail("effort_invalid",
                    "effort must be a provider effort level, not a command or blank value", file, null, null);
        }
        if ("local".equals(profile.runner()) || "api".equals(profile.runner())) {
            return fail("effort_invalid",
                    "runner: local does not support effort; it cannot silently drop it", file, null, null);
        }
        String effectiveModel = model != null ? model : profile.model();
        if ("orca".equals(profile.runner()) && (effectiveModel == null || effectiveModel.isBlank())) {
            return fail("effort_invalid", "runner: orca effort requires an explicit model", file, null, null);
        }
        if ("direct".equals(profile.runner())
                && profile.args().stream().noneMatch(a -> a.contains("{{effort}}"))) {
            return fail("effort_invalid",
                    "runner: direct effort requires {{effort}} in args; replace the literal effort value",
                    file, null, null);
        }
        return null;
    }

    private static Outcome conflict(ConfigFileStore.Refused refused, Path file, Map<String, Object> extra) {
        Map<String, Object> details = new LinkedHashMap<>();
        if (extra != null) details.putAll(extra);
        details.put("sha256", refused.actualSha256());
        return fail(refused.code(), refused.getMessage(), file, null, null, details);
    }

    private static Map<String, Object> changed(List<String> before, List<String> after) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("before", List.copyOf(before));
        value.put("after", List.copyOf(after));
        return value;
    }

    private static Outcome fail(String code, String message, Path file, Path backup,
                                Map<String, Object> changed) {
        return fail(code, message, file, backup, changed, Map.of());
    }

    private static Outcome fail(String code, String message, Path file, Path backup,
                                Map<String, Object> changed, Map<String, Object> extra) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("ok", false);
        report.put("code", code);
        report.put("message", message);
        report.put("file", file == null ? null : file.toString());
        report.put("backup", backup == null ? null : backup.toString());
        report.put("changed", changed);
        report.putAll(extra);
        return new Outcome(false, report, null);
    }

    private static List<String> splitNames(String raw) {
        List<String> names = new ArrayList<>();
        for (String part : raw.split(",")) {
            String name = part.strip();
            if (!name.isEmpty()) names.add(name);
        }
        return names;
    }
}
