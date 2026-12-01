package dev.oseer.config;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Profile settings that load fine and still make a run less predictable than it looks (#39).
 *
 * <p>Not errors: each of these runs. A profile with no {@code model} runs whatever the CLI
 * defaults to that day, and every report then shows the model as unknown ({@code google/?}),
 * so two runs of "the same" profile cannot be compared. A bare {@code command} is resolved on
 * the PATH of whichever process starts the run; when that process cannot find it — the
 * dashboard started from a shortcut, a scheduler — the profile fails at dispatch, after the
 * baseline has already been paid for.</p>
 */
public final class ProfileWarnings {
    private ProfileWarnings() {}

    /**
     * @param commandFound whether this process can start a bare command (the same probe the
     *                     roster's availability check uses); asked only for bare commands
     */
    public static List<Map<String, Object>> of(Collection<Profile> profiles, Predicate<Profile> commandFound) {
        List<Map<String, Object>> warnings = new ArrayList<>();
        for (Profile profile : profiles) {
            boolean cli = profile.harness() == null && !"api".equals(profile.runner())
                    && !"local".equals(profile.runner());
            if (cli && (profile.model() == null || profile.model().isBlank())) {
                warnings.add(warning(profile, "model_unset",
                        "no model is pinned, so the CLI's current default runs and reports show the "
                                + "model as unknown; set model: in the profile"));
            }
            String command = profile.command();
            boolean bare = command != null && !command.isBlank()
                    && !command.contains("/") && !command.contains("\\");
            if (cli && !"orca".equals(profile.runner()) && bare && !commandFound.test(profile)) {
                warnings.add(warning(profile, "command_not_on_path",
                        "command '" + command + "' is resolved on PATH and this process cannot find it; "
                                + "a run started from here stops at dispatch. Use an absolute path, "
                                + "or start Overseer from a shell whose PATH has it"));
            }
        }
        return warnings;
    }

    private static Map<String, Object> warning(Profile profile, String code, String message) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("profile", profile.name());
        row.put("code", code);
        row.put("message", message);
        return row;
    }
}
