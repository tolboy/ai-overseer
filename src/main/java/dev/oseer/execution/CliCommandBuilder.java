package dev.oseer.execution;

import dev.oseer.config.Profile;
import dev.oseer.core.OseerLog;
import dev.oseer.core.Platform;
import dev.oseer.core.Preconditions;
import dev.oseer.json.Json;
import dev.oseer.process.ProcessRunner;
import dev.oseer.role.PromptRenderer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Expands vendor CLI command templates, resolves Windows executables safely, attaches
 * image/evidence paths, and validates argument deliverability before process launch.
 */
public final class CliCommandBuilder {

    private static final OseerLog LOG = OseerLog.of(CliCommandBuilder.class);
    private static final java.util.Set<String> AGY_EFFORT_SUFFIXES =
            java.util.Set.of("none", "low", "medium", "high", "xhigh", "max");

    /** Minimal standalone CLI launch inputs decoupled from {@link RoleExecutor.Request}. */
    public record StandaloneRequest(
            Profile profile,
            Path workingDirectory,
            Path promptFile,
            Path schemaFile,
            Path repoRoot,
            Path evidenceDirectory,
            String runId,
            String taskId) {}

    public record BuiltCommand(
            List<String> command,
            List<String> attached,
            List<String> attachmentsOffered,
            List<String> sanitizedCommand,
            String stdinText,
            Map<String, Object> deliverabilityCheck) {

        public boolean deliverable() {
            return !Boolean.FALSE.equals(deliverabilityCheck.get("deliverable"));
        }
    }

    private CliCommandBuilder() {}

    /** Build a standalone CLI invocation without tying the caller to a task checkout or RoleRunner. */
    public static BuiltCommand buildStandalone(StandaloneRequest request) throws Exception {
        Preconditions.requireNonNull(request, "request");
        Preconditions.requireNonNull(request.profile(), "profile");
        return buildStandalone(request, null, request.profile().args());
    }

    public static BuiltCommand buildStandalone(StandaloneRequest request, Path admittedLauncher,
                                               List<String> arguments) throws Exception {
        Preconditions.requireNonNull(request, "request");
        Preconditions.requireNonNull(request.profile(), "profile");
        Preconditions.requireNonNull(request.workingDirectory(), "workingDirectory");
        Preconditions.requireNonNull(request.promptFile(), "promptFile");
        Path workDir = request.workingDirectory().toAbsolutePath().normalize();
        Path repoRoot = request.repoRoot() == null ? workDir : request.repoRoot().toAbsolutePath().normalize();
        Path evidenceDir = request.evidenceDirectory() == null
                ? workDir : request.evidenceDirectory().toAbsolutePath().normalize();
        return buildCore(request.profile(), workDir, request.promptFile(), request.schemaFile(),
                repoRoot, evidenceDir, request.runId() == null ? "" : request.runId(),
                request.taskId() == null ? "" : request.taskId(), List.of(), admittedLauncher, arguments);
    }

    static BuiltCommand build(RoleExecutor.Request request, Path runDirectory) throws Exception {
        return buildCore(request.profile(), request.projectRoot(), request.promptFile(), request.schemaFile(),
                request.projectRoot(), runDirectory.resolve("screenshots"),
                request.runId(), request.task().id(),
                request.attachments() == null ? List.of() : request.attachments(), null, request.profile().args());
    }

    private static BuiltCommand buildCore(
            Profile profile, Path workingDirectory, Path promptFile, Path schemaFile,
            Path repoRoot, Path evidenceDirectory, String runId, String taskId,
            List<Path> attachments, Path admittedLauncher, List<String> arguments) throws Exception {
        String schemaJson = "";
        if (schemaFile != null && Files.isRegularFile(schemaFile)) {
            schemaJson = Json.write(Json.parse(Files.readString(schemaFile)));
        }
        Map<String, String> argumentValues = new LinkedHashMap<>();
        argumentValues.put("prompt_file", promptFile.toAbsolutePath().toString());
        argumentValues.put("prompt", Files.readString(promptFile));
        argumentValues.put("schema_json", schemaJson);
        argumentValues.put("repo_root", repoRoot.toAbsolutePath().normalize().toString());
        argumentValues.put("run_id", runId);
        argumentValues.put("task_id", taskId);
        argumentValues.put("model", effectiveCliModel(profile));
        argumentValues.put("effort", profile.effort() == null ? "" : profile.effort());
        argumentValues.put("mcp_config", profile.mcpConfig() == null ? "" : profile.mcpConfig());
        argumentValues.put("evidence_dir", evidenceDirectory.toAbsolutePath().normalize().toString());

        List<String> command = new ArrayList<>();
        command.add(admittedLauncher == null
                ? resolveExecutable(profile.command(), workingDirectory, Duration.ofSeconds(10))
                : admittedLauncher.toString());
        for (String argument : arguments) {
            command.add(PromptRenderer.render(argument, argumentValues, "profile " + profile.name() + " args"));
        }

        List<String> attached = new ArrayList<>();
        if (profile.attachmentFlag() != null && attachments != null) {
            for (Path attachment : attachments) {
                if (!Files.isRegularFile(attachment)) continue;
                command.add(profile.attachmentFlag());
                command.add(attachment.toAbsolutePath().toString());
                attached.add(attachment.toAbsolutePath().toString());
            }
        }
        List<String> offered = attachments == null ? List.of()
                : attachments.stream().map(path -> path.toAbsolutePath().toString()).toList();
        String promptText = argumentValues.get("prompt");
        List<String> sanitized = command.stream()
                .map(part -> part.equals(promptText) ? "<prompt>" : part).toList();
        String stdinText = "stdin".equals(profile.promptDelivery()) ? promptText : null;
        Map<String, Object> deliverability = deliverabilityCheck(command);
        return new BuiltCommand(command, attached, offered, sanitized, stdinText, deliverability);
    }

    static Map<String, Object> deliverabilityCheck(List<String> command) {
        Preconditions.requireNonNull(command, "command");
        boolean shim = !command.isEmpty() && Platform.isBatchShim(command.get(0));
        boolean windows = Platform.isWindows();
        List<String> undeliverable = new ArrayList<>();
        for (int index = 1; index < command.size(); index++) {
            String argument = command.get(index);
            if (shim && (argument.contains("\n") || argument.contains("\r"))) {
                undeliverable.add("argv[" + index + "] is multi-line ("
                        + argument.length() + " chars) and goes through cmd.exe");
            } else if (windows && argument.indexOf('"') >= 0 && hasWhitespace(argument)) {
                undeliverable.add("argv[" + index + "] contains both whitespace and a double "
                        + "quote (" + argument.length() + " chars)");
            }
        }
        Map<String, Object> check = new LinkedHashMap<>();
        check.put("executable_is_batch_shim", shim);
        check.put("covers", windows
                ? "multi-line arguments through cmd.exe, and Windows arguments carrying both "
                        + "whitespace and a double quote, which the JVM quotes but does not escape"
                : "multi-line arguments passed through cmd.exe, which truncates them at the "
                        + "first newline and drops every argument after it");
        check.put("does_not_cover", "cmd.exe expansion of %NAME% inside an argument");
        check.put("deliverable", undeliverable.isEmpty());
        if (!undeliverable.isEmpty()) {
            check.put("undeliverable_arguments", undeliverable);
            check.put("resolution", "set prompt_delivery: stdin on this profile, or pass "
                    + "{{prompt_file}} to a vendor flag that reads the prompt from a path");
        }
        return check;
    }

    static String resolveExecutable(String command, Path workingDirectory, Duration lookupTimeout) {
        Preconditions.requireNonNull(command, "command");
        if (command.contains("/") || command.contains("\\")) return command;
        if (!Platform.isWindows()) return command;
        try {
            ProcessRunner.Result lookup = new ProcessRunner()
                    .run(List.of("where.exe", command), workingDirectory, lookupTimeout);
            if (lookup.ok()) {
                List<String> candidates = new ArrayList<>();
                for (String line : lookup.stdout().split("\\R")) {
                    if (!line.isBlank()) candidates.add(line.strip());
                }
                for (String suffix : Platform.WINDOWS_EXECUTABLE_SUFFIXES) {
                    for (String candidate : candidates) {
                        if (candidate.toLowerCase(Locale.ROOT).endsWith(suffix)) return candidate;
                    }
                }
                if (!candidates.isEmpty()) return candidates.get(0);
            }
        } catch (IOException | InterruptedException failure) {
            Preconditions.restoreInterrupt(failure);
            LOG.debug("where.exe lookup failed for command " + command, failure);
        }
        return command;
    }

    /**
     * Model string rendered into {@code {{model}}} for a CLI launch.
     *
     * <p>Antigravity's {@code agy models} lists effort-suffixed ids (such as
     * {@code gemini-4-neon-high}), and {@code agy} refuses a command whose
     * {@code --model <base>-<effortA>} conflicts with {@code --effort <effortB>}.
     * When a profile binds {@code {{effort}}} and an override or Jev selects a
     * different effort, stripping the conflicting effort suffix lets {@code agy}
     * honour the chosen effort cleanly without altering the profile's identity.
     */
    public static String effectiveCliModel(Profile profile) {
        String model = profile.model();
        if (model == null) return "";
        String effort = profile.effort();
        if (effort == null || effort.isBlank()) return model;
        if (!"agy".equals(dev.oseer.config.ServiceBinding.client(profile.command()))) return model;
        if (profile.args().stream().noneMatch(arg -> arg.contains("{{effort}}"))) return model;
        int dash = model.lastIndexOf('-');
        if (dash <= 0 || dash >= model.length() - 1) return model;
        String suffix = model.substring(dash + 1).toLowerCase(Locale.ROOT);
        if (AGY_EFFORT_SUFFIXES.contains(suffix) && !suffix.equalsIgnoreCase(effort)) {
            return model.substring(0, dash);
        }
        return model;
    }

    private static boolean hasWhitespace(String argument) {
        for (int index = 0; index < argument.length(); index++) {
            if (Character.isWhitespace(argument.charAt(index))) return true;
        }
        return false;
    }
}
