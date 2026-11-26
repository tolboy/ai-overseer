package dev.oseer.run;

import dev.oseer.config.ConfigException;
import dev.oseer.config.PilotPrepareSpec;
import dev.oseer.config.Profile;
import dev.oseer.config.RepoPath;
import dev.oseer.config.TaskDraft;
import dev.oseer.config.UserConfig;
import dev.oseer.core.OseerLog;
import dev.oseer.core.Platform;
import dev.oseer.git.GitRepository;
import dev.oseer.json.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Copies isolated pilot profiles and nested schema/prompt resources safely (blocking symlinks,
 * path traversal, and secret files), writes generated YAML contracts, and hashes bundle trees
 * for {@link PilotPrepareCommand}.
 */
final class PilotBundleWriter {

    private static final OseerLog LOG = OseerLog.of(PilotBundleWriter.class);
    private static final int MAX_NESTED_RESOURCES = 32;
    private static final Pattern PROFILE_LINE = Pattern.compile("(?m)^profile:\\s*.*$");
    private static final Set<String> SECRET_NAMES = Set.of(
            ".env", ".env.local", ".env.production", "credentials", "credentials.json",
            "id_rsa", "id_dsa", "id_ecdsa", "id_ed25519");

    private PilotBundleWriter() {}

    static void copyProfile(UserConfig source, Profile profile, Path sourceHome, Path destHome,
                            String bundleName, Set<String> copiedResources, List<String> unresolved,
                            ConfigException.Collector issues) throws IOException {
        Path sourceFile = sourceHome.resolve("profiles").resolve(profile.name() + ".yaml");
        if (!Files.isRegularFile(sourceFile)) {
            issues.add("profile file missing: " + sourceFile);
            return;
        }
        if (Files.isSymbolicLink(sourceFile) || !contained(sourceHome, sourceFile)) {
            issues.add("profile file '" + sourceFile + "' is a symlink or escapes the source home");
            return;
        }
        String yaml = Files.readString(sourceFile, StandardCharsets.UTF_8);
        String remapped = PROFILE_LINE.matcher(yaml).replaceFirst("profile: " + bundleName);
        Path destFile = destHome.resolve("profiles").resolve(bundleName + ".yaml");
        Files.writeString(destFile, remapped, StandardCharsets.UTF_8);
        Profile copied = Profile.parse(remapped, destFile.toString());
        if (!bundleName.equals(copied.name())) {
            issues.add("failed to remap profile name to " + bundleName);
        }
        if (copied.readOnly() != profile.readOnly()
                || !String.valueOf(copied.model()).equals(String.valueOf(profile.model()))
                || !String.valueOf(copied.effort()).equals(String.valueOf(profile.effort()))
                || copied.verified() != profile.verified()
                || !copied.args().equals(profile.args())) {
            issues.add("copying profile '" + profile.name()
                    + "' would have changed model, effort, args, grants or verified_on");
        }
        copyResource(source, sourceHome, destHome, profile.promptTemplate(), copiedResources, unresolved, issues);
        copyResource(source, sourceHome, destHome, profile.jsonSchema(), copiedResources, unresolved, issues);
        copiedResources.add("profiles/" + bundleName + ".yaml");
    }

    static void writeProject(Path file, PilotPrepareSpec spec) throws IOException {
        StringBuilder yaml = new StringBuilder();
        yaml.append("version: 1\n");
        yaml.append("project: ").append(TaskDraft.quote(spec.project())).append('\n');
        yaml.append("base_ref: ").append(TaskDraft.quote(spec.base())).append("\n\n");
        yaml.append("checks:\n");
        if (!spec.baselineCommands().isEmpty()) {
            yaml.append("  ").append(PilotPrepareSpec.BASELINE_CHECK_NAME).append(":\n");
            for (String command : spec.baselineCommands()) {
                yaml.append("    - ").append(TaskDraft.quote(command)).append('\n');
            }
        }
        yaml.append("  ").append(PilotPrepareSpec.ACCEPTANCE_CHECK_NAME).append(":\n");
        for (String command : spec.acceptanceCommands()) {
            yaml.append("    - ").append(TaskDraft.quote(command)).append('\n');
        }
        yaml.append("\nscopes:\n  ").append(PilotPrepareSpec.SCOPE_NAME).append(":\n");
        for (String path : spec.scope()) {
            yaml.append("    - ").append(TaskDraft.quote(path)).append('\n');
        }
        yaml.append("\ndefaults:\n");
        yaml.append("  checks: ").append(PilotPrepareSpec.ACCEPTANCE_CHECK_NAME).append('\n');
        if (!spec.baselineCommands().isEmpty()) {
            yaml.append("  baseline_checks: ").append(PilotPrepareSpec.BASELINE_CHECK_NAME).append('\n');
        }
        yaml.append("  risk: ").append(spec.risk()).append('\n');
        yaml.append("  max_fix_attempts: ").append(spec.maxFixAttempts()).append('\n');
        yaml.append("  timeout_minutes: ").append(spec.timeoutMinutes()).append('\n');
        Files.writeString(file, yaml.toString(), StandardCharsets.UTF_8);
    }

    static void writeTask(Path file, PilotPrepareSpec spec) throws IOException {
        List<String> nonGoals = new ArrayList<>(spec.nonGoals());
        if (nonGoals.isEmpty()) {
            nonGoals.add("Do not modify Overseer, the frozen task contract, or the acceptance checker");
        }
        StringBuilder yaml = new StringBuilder();
        yaml.append("version: 1\n");
        yaml.append("id: ").append(spec.taskId()).append('\n');
        yaml.append("goal: ").append(TaskDraft.quote(spec.goal())).append('\n');
        yaml.append("non_goals:\n");
        for (String item : nonGoals) yaml.append("  - ").append(TaskDraft.quote(item)).append('\n');
        yaml.append("risk: ").append(spec.risk()).append('\n');
        yaml.append("scope: ").append(PilotPrepareSpec.SCOPE_NAME).append('\n');
        yaml.append("checks: ").append(PilotPrepareSpec.ACCEPTANCE_CHECK_NAME).append('\n');
        if (spec.reproductionCommand() != null) {
            yaml.append("reproduce: [").append(TaskDraft.quote(spec.reproductionCommand())).append("]\n");
        }
        yaml.append("authority:\n");
        yaml.append("  workspace_write: true\n");
        yaml.append("  network: false\n");
        yaml.append("  land: false\n");
        yaml.append("visual_qa:\n");
        yaml.append("  required: false\n");
        yaml.append("  scenarios: []\n");
        yaml.append("budgets:\n");
        yaml.append("  max_role_runs: ").append(spec.maxRoleRuns()).append('\n');
        yaml.append("  max_cost_usd: ").append(spec.maxCostUsd()).append('\n');
        if (spec.maxElapsedMinutes() != null) {
            yaml.append("  max_elapsed_minutes: ").append(spec.maxElapsedMinutes()).append('\n');
        }
        yaml.append("max_fix_attempts: ").append(spec.maxFixAttempts()).append('\n');
        yaml.append("timeout_minutes: ").append(spec.timeoutMinutes()).append('\n');
        Files.writeString(file, yaml.toString(), StandardCharsets.UTF_8);
    }

    static Map<String, String> hashTree(Path root) throws IOException {
        Map<String, String> hashes = new TreeMap<>();
        try (var paths = Files.walk(root)) {
            for (Path file : paths.filter(Files::isRegularFile).toList()) {
                hashes.put(Platform.relativePortablePath(root, file), GitRepository.contentSha256(file));
            }
        }
        return hashes;
    }

    static void deleteQuietly(Path root) {
        if (root == null || !Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException failure) {
                    LOG.debug("Failed to delete staging entry " + path, failure);
                }
            }
        } catch (IOException failure) {
            LOG.debug("Failed to walk staging directory for cleanup " + root, failure);
        }
    }

    private static void copyResource(UserConfig source, Path sourceHome, Path destHome, String reference,
                                     Set<String> copiedResources, List<String> unresolved,
                                     ConfigException.Collector issues) throws IOException {
        if (reference == null || reference.isBlank()) return;
        Path resolved = source.resolve(reference);
        if (Path.of(reference).isAbsolute()) {
            unresolved.add("absolute resource left in place, not copied: " + reference);
            return;
        }
        copyRelative(sourceHome, destHome, reference, resolved, copiedResources, unresolved, issues, 0);
    }

    private static void copyRelative(Path sourceHome, Path destHome, String declared, Path resolved,
                                     Set<String> copiedResources, List<String> unresolved,
                                     ConfigException.Collector issues, int depth) throws IOException {
        if (depth > MAX_NESTED_RESOURCES) {
            issues.add("too many nested resources starting from '" + declared
                    + "'; refuse rather than copy a directory tree");
            return;
        }
        String relative = relativeInside(sourceHome, resolved);
        if (relative == null) {
            issues.add("resource '" + declared + "' is not a safe path inside the source configuration home");
            return;
        }
        if (isSecretName(relative)) {
            issues.add("refusing to copy secret or environment file '" + relative + "'");
            return;
        }
        if (copiedResources.contains(relative)) return;
        if (Files.isSymbolicLink(resolved)) {
            issues.add("resource '" + relative + "' is a symlink; refuse rather than copy it");
            return;
        }
        if (!Files.isRegularFile(resolved, LinkOption.NOFOLLOW_LINKS)) {
            issues.add("resource '" + relative + "' is missing or not a regular file");
            return;
        }
        Path destination = destHome.resolve(relative).normalize();
        if (!contained(destHome, destination)) {
            issues.add("resource '" + relative + "' would escape the destination configuration home");
            return;
        }
        Files.createDirectories(destination.getParent());
        Files.copy(resolved, destination);
        copiedResources.add(relative);
        followNestedJsonRefs(sourceHome, destHome, destination, resolved, copiedResources,
                unresolved, issues, depth + 1);
    }

    private static void followNestedJsonRefs(Path sourceHome, Path destHome, Path copied, Path sourceFile,
                                             Set<String> copiedResources, List<String> unresolved,
                                             ConfigException.Collector issues, int depth) throws IOException {
        String name = copied.getFileName().toString().toLowerCase(Locale.ROOT);
        if (!name.endsWith(".json")) return;
        Object parsed;
        try {
            parsed = Json.parse(Files.readString(copied, StandardCharsets.UTF_8));
        } catch (RuntimeException notJson) {
            LOG.debug("Ignoring non-JSON file during nested $ref scan: " + copied, notJson);
            return;
        }
        List<String> refs = new ArrayList<>();
        collectRefs(parsed, refs);
        for (String ref : refs) {
            if (ref.startsWith("http://") || ref.startsWith("https://")) {
                unresolved.add("external schema $ref left unresolved: " + ref);
                continue;
            }
            int fragment = ref.indexOf('#');
            String file = fragment < 0 ? ref : ref.substring(0, fragment);
            if (file.isBlank()) continue;
            if (file.matches("[A-Za-z][A-Za-z0-9+.-]+:.*")) {
                unresolved.add("schema $ref with a URI scheme left unresolved: " + ref);
                continue;
            }
            Path nested = sourceFile.getParent().resolve(file).normalize();
            copyRelative(sourceHome, destHome, file, nested, copiedResources, unresolved, issues, depth);
        }
    }

    private static void collectRefs(Object node, List<String> refs) {
        if (node instanceof Map<?, ?> map) {
            Object ref = map.get("$ref");
            if (ref instanceof String value && !value.isBlank()) refs.add(value);
            for (Object value : map.values()) collectRefs(value, refs);
        } else if (node instanceof List<?> list) {
            for (Object value : list) collectRefs(value, refs);
        }
    }

    private static String relativeInside(Path home, Path candidate) {
        Path base = home.toAbsolutePath().normalize();
        Path file = candidate.toAbsolutePath().normalize();
        if (!contained(base, file)) return null;
        String relative = Platform.relativePortablePath(base, file);
        if (relative.startsWith("../") || relative.equals("..") || relative.startsWith("..\\")) return null;
        return RepoPath.normalize(relative);
    }

    private static boolean contained(Path home, Path candidate) {
        return candidate.toAbsolutePath().normalize().startsWith(home.toAbsolutePath().normalize());
    }

    private static boolean isSecretName(String relative) {
        String name = Path.of(relative).getFileName().toString().toLowerCase(Locale.ROOT);
        if (SECRET_NAMES.contains(name)) return true;
        if (name.endsWith(".pem") || name.endsWith(".pfx") || name.endsWith(".key")) return true;
        return name.startsWith(".env");
    }
}
