package dev.oseer.config;

import dev.oseer.BundledResources;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.Properties;

/** Installs starter profiles, prompts, schemas, and policy in the operator's home. */
public final class UserSetup {
    private static final String TEMPLATE_DIRECTORY = "/dev/oseer/config/setup/";
    private static final String POLICY = "policy.yaml";
    private static final String PLANNER_SCHEMA = "schemas/planner.json";
    private static final String PLAN_REVIEWER_SCHEMA = "schemas/plan-reviewer.json";
    private static final List<String> TEMPLATES = List.of(
            POLICY,
            "profiles/grok-review.yaml",
            "profiles/claude-review.yaml",
            "profiles/codex-implement.yaml",
            "profiles/codex-visual-qa.yaml",
            "profiles/agy-plan-review.yaml",
            "profiles/claude-visual-qa-mcp.yaml",
            "profiles/claude-implement.yaml",
            "profiles/claude-plan-review.yaml",
            "prompts/reviewer.md",
            "prompts/implementer.md",
            "prompts/visual-qa.md",
            "prompts/planner.md",
            "prompts/plan-reviewer.md",
            "schemas/reviewer.json",
            "schemas/implementer.json",
            "schemas/visual-qa.json",
            PLANNER_SCHEMA,
            PLAN_REVIEWER_SCHEMA);

    /** Where setup notes the digest of each prompt and schema it wrote, to know an untouched copy. */
    static final String SHIPPED = "prompts/.shipped.properties";

    /**
     * SHA-256 of every earlier shipped text of a shared prompt or schema, from the repository's
     * history. A home set up before {@link #SHIPPED} existed has no record of what setup wrote,
     * so without these an untouched old planner prompt (no browser scenario grammar, the cause
     * of the live failure on 2026-12-12) read as a person's edit and was kept for good.
     * Add the old digest here whenever a shared template changes.
     */
    private static final Map<String, Set<String>> SHIPPED_BEFORE = Map.of(
            "prompts/planner.md", Set.of(
                    "aa6421abd37936c6f48fc14746d01a154c7d78dbf6b1382fd205722e737f0979",
                    "cee20268bb510defacb38ad23e5bd6cfa1282d7cb43bb2a0cb8b48811943cc18",
                    "a7bd1ed23148cb2cafe2ebc5258b7a1920bc8e88e9631d20f73522cf0ed44bd5",
                    "28339cf84445191716e8f7dccf454eb61d58caff6fa0bd7144f3c8e5265ee704"),
            "prompts/plan-reviewer.md", Set.of(
                    "3169e5400c403765d605ec8558535427dacfd7c5f4d12d20edf2ce4e00b54afb",
                    "9a68e95dc881063f1c619cbdab45839a167777a05041491af3abf8228e17fa11"),
            // Before the browser grammar gained `style=PROPERTY:VALUE`.
            "prompts/reviewer.md", Set.of(
                    "ee15b28d361ca27d16360676d7e0cdf0553b156d1683bba2fda9c076436a5e27"));

    /** Whether {@code sha256} is a text an earlier release shipped as {@code filename}. */
    public static boolean shippedBefore(String filename, String sha256) {
        return SHIPPED_BEFORE.getOrDefault(filename, Set.of()).contains(sha256);
    }

    public record Result(Path home, List<String> created, List<String> skipped) {}

    /**
     * What a prompt and schema refresh did. {@code updated} were replaced with the shipped
     * text; {@code kept} differ from it and were left alone because a person may have edited
     * them; {@code backups} are the copies a forced refresh kept of what it replaced.
     */
    public record Refresh(List<String> updated, List<String> kept, List<String> backups) {}

    /**
     * Brings the shared prompts and schemas up to the shipped text. Setup never overwrote them,
     * so a home set up months ago kept a planner prompt that said subtasks are not executed and
     * named none of the browser scenario grammar (live 2026-12-12: the planner then wrote
     * scenarios the harness refused). A copy setup wrote and nobody changed is replaced; a copy
     * that differs and was never recorded is kept unless {@code force}, which first saves it
     * next to itself as {@code .bak-<time>}.
     */
    public static Refresh refreshShared(Path home, boolean force) throws IOException {
        Files.createDirectories(home.resolve("prompts"));
        Files.createDirectories(home.resolve("schemas"));
        Properties shipped = shipped(home);
        List<String> updated = new ArrayList<>();
        List<String> kept = new ArrayList<>();
        List<String> backups = new ArrayList<>();
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"));
        for (String filename : TEMPLATES) {
            if (!shared(filename)) continue;
            String text = template(filename);
            Path target = home.resolve(filename);
            if (!Files.exists(target)) {
                Files.writeString(target, text, StandardCharsets.UTF_8);
                shipped.setProperty(filename, digest(text));
                updated.add(filename);
                continue;
            }
            String current = Files.readString(target, StandardCharsets.UTF_8);
            if (current.equals(text)) {
                shipped.setProperty(filename, digest(text));
                continue;
            }
            String currentDigest = digest(current);
            boolean untouched = currentDigest.equals(shipped.getProperty(filename))
                    || shippedBefore(filename, currentDigest);
            if (!untouched && !force) {
                kept.add(filename);
                continue;
            }
            if (!untouched) {
                Path backup = target.resolveSibling(target.getFileName() + ".bak-" + stamp);
                Files.writeString(backup, current, StandardCharsets.UTF_8);
                backups.add(home.relativize(backup).toString().replace('\\', '/'));
            }
            Files.writeString(target, text, StandardCharsets.UTF_8);
            shipped.setProperty(filename, digest(text));
            updated.add(filename);
        }
        saveShipped(home, shipped);
        return new Refresh(updated, kept, backups);
    }

    private static boolean shared(String filename) {
        return filename.startsWith("prompts/") || filename.startsWith("schemas/");
    }

    private static Properties shipped(Path home) throws IOException {
        Properties properties = new Properties();
        Path file = home.resolve(SHIPPED);
        if (Files.isRegularFile(file)) {
            try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                properties.load(reader);
            }
        }
        return properties;
    }

    private static void saveShipped(Path home, Properties properties) throws IOException {
        Path file = home.resolve(SHIPPED);
        Files.createDirectories(file.getParent());
        try (var writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            properties.store(writer, "Digests of the prompts and schemas oseer setup wrote; an unchanged copy is refreshed");
        }
    }

    private static String digest(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public Result run(Path home) throws IOException {
        Files.createDirectories(home.resolve("profiles"));
        Files.createDirectories(home.resolve("prompts"));
        Files.createDirectories(home.resolve("schemas"));

        List<String> created = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        for (String filename : TEMPLATES) {
            if (install(home.resolve(filename), filename)) {
                created.add(filename);
            } else {
                skipped.add(filename);
            }
        }
        return new Result(home, created, skipped);
    }

    /**
     * The starter profiles for one vendor CLI, plus any prompt or schema they need that is
     * missing. Existing files are never overwritten. Returns the profile names created.
     */
    public static List<String> installFor(Path home, String client) throws IOException {
        Files.createDirectories(home.resolve("profiles"));
        Files.createDirectories(home.resolve("prompts"));
        Files.createDirectories(home.resolve("schemas"));
        List<String> created = new ArrayList<>();
        for (String filename : TEMPLATES) {
            boolean shared = filename.startsWith("prompts/") || filename.startsWith("schemas/");
            boolean ours = filename.startsWith("profiles/" + client + "-");
            if (!shared && !ours) continue;
            // A profile that needs something only a person can provide (an MCP server, a
            // screenshot to show a visual reader) is not set up unattended: its probe passing
            // proves nothing about it.
            if (ours && needsAPerson(filename)) continue;
            if (install(home.resolve(filename), filename) && ours) {
                created.add(filename.substring("profiles/".length(), filename.length() - ".yaml".length()));
            }
        }
        return created;
    }

    /** The starter profiles unattended setup installs for this vendor CLI (none needing an MCP server). */
    public static List<String> profileTemplatesFor(String client) {
        List<String> names = new ArrayList<>();
        for (String filename : TEMPLATES) {
            if (!filename.startsWith("profiles/" + client + "-")) continue;
            if (needsAPerson(filename)) continue;
            names.add(filename.substring("profiles/".length(), filename.length() - ".yaml".length()));
        }
        return names;
    }

    /**
     * An MCP server, or a visual reader whose probe needs an image and a person to confirm
     * what the CLI saw: neither can be verified by an unattended setup pass.
     */
    private static boolean needsAPerson(String filename) {
        String text = template(filename);
        return text.lines().anyMatch(line -> line.startsWith("mcp:") || line.strip().equals("role: visual_qa"));
    }

    /**
     * Whether {@code profiles/<name>.yaml} is still exactly the starter setup wrote: never
     * verified and never edited. Such a profile is Overseer's to set up, not the person's.
     */
    public static boolean untouchedStarter(Path home, String name) {
        String filename = "profiles/" + name + ".yaml";
        if (!TEMPLATES.contains(filename)) return false;
        try {
            Path file = home.resolve(filename);
            return Files.isRegularFile(file) && Files.readString(file, StandardCharsets.UTF_8).equals(template(filename));
        } catch (IOException | RuntimeException unreadable) {
            return false;
        }
    }

    /** True when Overseer ships starter profiles for this vendor CLI. */
    public static boolean hasTemplatesFor(String client) {
        return TEMPLATES.stream().anyMatch(f -> f.startsWith("profiles/" + client + "-"));
    }

    private static boolean install(Path target, String filename) throws IOException {
        if (Files.exists(target)) {
            return false;
        }
        try {
            String text = template(filename);
            Files.writeString(target, text, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            if (shared(filename)) {
                Path home = target.getParent().getParent();
                Properties shipped = shipped(home);
                shipped.setProperty(filename, digest(text));
                saveShipped(home, shipped);
            }
            return true;
        } catch (FileAlreadyExistsException existing) {
            return false;
        }
    }

    /** The starter policy validated by the project configuration suite. */
    public static String policyTemplate() {
        return template(POLICY);
    }

    /** The schema used to validate planner drafts before Overseer compiles them. */
    public static String plannerSchema() {
        return template(PLANNER_SCHEMA);
    }

    /** The schema used to validate the plan reviewer's findings. */
    public static String planReviewerSchema() {
        return template(PLAN_REVIEWER_SCHEMA);
    }

    private static String template(String filename) {
        return BundledResources.readText(TEMPLATE_DIRECTORY + filename);
    }
}
