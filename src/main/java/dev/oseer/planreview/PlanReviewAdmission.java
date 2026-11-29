package dev.oseer.planreview;

import dev.oseer.config.Profile;
import dev.oseer.json.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Local record that a direct CLI profile was checked for plan-review auto mode on this OS:
 * no unsafe permission flag, and an isolated command does not need the checkout path.
 * The record is arguments-specific. It is not a sandbox.
 */
public final class PlanReviewAdmission {

    public static final String DIRECTORY = "plan-review-admission";

    private PlanReviewAdmission() {}

    public static Path stampFile(Path home, String profileName) {
        return home.resolve(DIRECTORY).resolve(profileName + ".json");
    }

    public static void admit(Profile profile, Path home) throws IOException {
        String problem = staticProblem(profile);
        if (problem != null) throw new IllegalArgumentException(problem);
        Map<String, Object> stamp = new LinkedHashMap<>();
        stamp.put("schemaVersion", 1L);
        stamp.put("profile", profile.name());
        stamp.put("argsSha256", argsHash(profile));
        stamp.put("os", System.getProperty("os.name", ""));
        stamp.put("admittedOn", LocalDate.now().toString());
        stamp.put("pathSeparation", true);
        stamp.put("unsafeFlags", false);
        Path file = stampFile(home, profile.name());
        Files.createDirectories(file.getParent());
        Files.writeString(file, Json.writePretty(stamp) + "\n", StandardCharsets.UTF_8);
    }

    /** Null when this profile may enter auto mode. */
    public static String refusal(Profile profile, Path home) {
        String problem = staticProblem(profile);
        if (problem != null) return problem;
        Path file = stampFile(home, profile.name());
        if (!Files.isRegularFile(file)) {
            return "profile '" + profile.name() + "' has no plan-review admission on this machine; "
                    + "run oseer plan-review admit --profile " + profile.name();
        }
        try {
            Map<String, Object> stamp = Json.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            if (!argsHash(profile).equals(stamp.get("argsSha256"))) {
                return "plan-review admission for '" + profile.name() + "' does not match its current arguments";
            }
            String os = System.getProperty("os.name", "");
            if (!os.equals(String.valueOf(stamp.get("os")))) {
                return "plan-review admission for '" + profile.name() + "' was recorded on '"
                        + stamp.get("os") + "', not '" + os + "'";
            }
            return null;
        } catch (Exception invalid) {
            return "plan-review admission for '" + profile.name() + "' cannot be read";
        }
    }

    private static String staticProblem(Profile profile) {
        if (profile == null) return "profile is required";
        for (String arg : profile.args()) {
            if (arg == null) continue;
            String trimmed = arg.strip().toLowerCase(Locale.ROOT);
            for (String unsafe : PlanReviewCliAdapter.UNSAFE_PERMISSION_FLAGS) {
                if (trimmed.equals(unsafe) || trimmed.startsWith(unsafe + "=")) {
                    return "profile '" + profile.name() + "' declares unsafe permission flag '" + unsafe + "'";
                }
            }
        }
        return null;
    }

    private static String argsHash(Profile profile) {
        String joined = String.join("\n", profile.args());
        return PlanReviewBundle.sha256Hex(joined.getBytes(StandardCharsets.UTF_8));
    }
}
