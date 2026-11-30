package dev.oseer.planreview;

import dev.oseer.config.Profile;
import dev.oseer.core.Platform;
import dev.oseer.execution.DirectCliExecutor;
import dev.oseer.json.Json;
import dev.oseer.json.JsonFile;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/** Local admission against a profile and its resolved launcher. It grants no OS isolation. */
public final class PlanReviewAdmission {

    public static final String DIRECTORY = "plan-review-admission";
    private static final long VERSION = 2L;
    private static final String SCOPE = "profile_configuration";

    private PlanReviewAdmission() {}

    public static Path stampFile(Path home, String profileName) {
        return home.resolve(DIRECTORY).resolve(profileName + ".json");
    }

    public record Admission(Path executable) {
        public String scope() {
            return executable == null ? SCOPE : "profile_and_launcher";
        }
    }

    private record Candidate(Admission admission, Map<String, Object> binding) {}

    public static Admission admit(Profile profile, Path home) throws IOException {
        Candidate current = inspect(profile);
        Map<String, Object> stamp = new LinkedHashMap<>(current.binding());
        stamp.put("admittedOn", LocalDate.now().toString());
        stamp.put("scope", current.admission().scope());
        stamp.put("osSandboxVerified", false);
        JsonFile.writeAtomically(stampFile(home, profile.name()), stamp);
        return current.admission();
    }

    /** Verify the stamp and return the same absolute launcher that dispatch must use. */
    public static Admission require(Profile profile, Path home) throws IOException {
        Path file = stampFile(home, profile.name());
        if (!Files.isRegularFile(file)) throw readmit(profile, "has no local plan-review admission");
        Map<String, Object> stamp;
        try {
            stamp = Json.parseObjectStrictUtf8(Files.readAllBytes(file));
        } catch (IOException | Json.JsonException invalid) {
            throw readmit(profile, "has an unreadable plan-review admission");
        }
        if (!Long.valueOf(VERSION).equals(stamp.get("schemaVersion"))) {
            throw readmit(profile, "uses an older plan-review admission format");
        }
        Candidate current = inspect(profile);
        for (var entry : current.binding().entrySet()) {
            if (!Objects.equals(entry.getValue(), stamp.get(entry.getKey()))) {
                throw readmit(profile, "changed since admission (profile, launcher or OS)");
            }
        }
        return current.admission();
    }

    private static IllegalArgumentException readmit(Profile profile, String reason) {
        return new IllegalArgumentException("profile '" + profile.name() + "' " + reason
                + "; run oseer plan-review admit --profile " + profile.name());
    }

    private static Candidate inspect(Profile profile) throws IOException {
        boolean direct = "direct".equals(profile.runner()) && profile.harness() == null;
        boolean api = "api".equals(profile.runner()) && profile.apiConnection() != null;
        if (!profile.readOnly() || (!direct && !api)) {
            throw new IllegalArgumentException("profile '" + profile.name()
                    + "' must use a read-only direct CLI or API runner for plan-review");
        }
        for (String arg : profile.args()) {
            if (arg == null) continue;
            String flag = arg.strip().toLowerCase(Locale.ROOT).split("=", 2)[0];
            if (PlanReviewCliAdapter.UNSAFE_PERMISSION_FLAGS.contains(flag)) {
                // The bundled agy-plan-review needs this one flag to read at all; it is
                // contained at dispatch (isolated-plan only, checkout fingerprinted around
                // the call). L2. Every other unsafe flag stays refused.
                if (PlanReviewCliAdapter.CONTAINED_PERMISSION_FLAG.equals(flag)
                        && PlanReviewCliAdapter.mayContainPermissionFlag(profile)) {
                    continue;
                }
                throw new IllegalArgumentException("profile '" + profile.name()
                        + "' declares unsafe permission flag '" + flag + "'");
            }
        }

        Path launcher = direct ? resolveLauncher(profile) : null;
        Map<String, Object> profileInputs = new LinkedHashMap<>();
        profileInputs.put("runner", profile.runner());
        profileInputs.put("command", profile.command());
        profileInputs.put("args", profile.args());
        profileInputs.put("model", profile.model());
        profileInputs.put("vendor", profile.independenceVendor());
        profileInputs.put("effort", profile.effort());
        profileInputs.put("authMode", profile.authMode());
        profileInputs.put("promptDelivery", profile.promptDelivery());
        profileInputs.put("mcpConfig", profile.mcpConfig());
        if (api) profileInputs.put("apiFingerprint", profile.apiFingerprint());

        Map<String, Object> binding = new LinkedHashMap<>();
        binding.put("schemaVersion", VERSION);
        binding.put("profile", profile.name());
        binding.put("os", System.getProperty("os.name", ""));
        binding.put("osVersion", System.getProperty("os.version", ""));
        binding.put("architecture", System.getProperty("os.arch", ""));
        if (PlanReviewCliAdapter.declaresContainedFlag(profile)) {
            binding.put("containedPermissionFlag", PlanReviewCliAdapter.CONTAINED_PERMISSION_FLAG);
        }
        binding.put("profileSha256", PlanReviewBundle.sha256Hex(PlanReviewBundle.canonicalJsonBytes(profileInputs)));
        if (launcher != null) {
            binding.put("launcher", launcher.toString());
            binding.put("launcherSha256", digest(launcher));
        }
        return new Candidate(new Admission(launcher), binding);
    }

    private static Path resolveLauncher(Profile profile) throws IOException {
        try {
            String command = profile.command();
            Path path = Path.of(command);
            if (path.isAbsolute() && isLauncher(path)) return canonicalLauncher(path);
            if (!command.contains("/") && !command.contains("\\")) {
                if (Platform.isWindows()) {
                    // Resolve in a stable directory, away from the project and the staged inputs.
                    Path javaBin = Path.of(System.getProperty("java.home"), "bin");
                    Path resolved = Path.of(DirectCliExecutor.resolveExecutable(command, javaBin));
                    if (resolved.isAbsolute() && isLauncher(resolved)) return canonicalLauncher(resolved);
                } else {
                    String search = System.getenv("PATH");
                    if (search != null) {
                        for (String directory : search.split(Pattern.quote(File.pathSeparator))) {
                            Path base = Path.of(directory);
                            if (base.isAbsolute() && isLauncher(base.resolve(command))) {
                                return canonicalLauncher(base.resolve(command));
                            }
                        }
                    }
                }
            }
        } catch (InvalidPathException invalid) {
            throw new IllegalArgumentException("invalid launcher path for profile '" + profile.name() + "'", invalid);
        }
        throw new IllegalArgumentException("executable not found for profile '" + profile.name()
                + "'; use a resolvable command name or an absolute executable path");
    }

    private static Path canonicalLauncher(Path launcher) throws IOException {
        try {
            return launcher.toRealPath();
        } catch (AccessDeniedException denied) {
            if (!Platform.isWindows()) throw denied;
            // Installed MSIX files can be readable and executable even when Windows denies
            // enumerating an ancestor. The caller still hashes the file through this path.
            return launcher.toAbsolutePath().normalize();
        }
    }

    private static boolean isLauncher(Path path) {
        return Files.isRegularFile(path) && Files.isExecutable(path)
                && (!Platform.isWindows() || Platform.WINDOWS_EXECUTABLE_SUFFIXES.stream()
                        .anyMatch(path.toString().toLowerCase(Locale.ROOT)::endsWith));
    }

    private static String digest(Path path) throws IOException {
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            try (var input = new DigestInputStream(Files.newInputStream(path), sha256)) {
                input.transferTo(OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(sha256.digest());
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }
}
