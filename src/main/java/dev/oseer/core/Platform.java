package dev.oseer.core;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Single source of truth for host OS detection, shell command framing, and portable path formatting.
 * Always uses {@link Locale#ROOT} to prevent locale-dependent case-folding bugs.
 */
public final class Platform {

    /** Extensions Windows can start directly as processes, most specific first. */
    public static final List<String> WINDOWS_EXECUTABLE_SUFFIXES =
            List.of(".exe", ".cmd", ".bat", ".com");

    private Platform() {}

    public static boolean isWindows() {
        return isWindowsOs(System.getProperty("os.name", ""));
    }

    public static boolean isWindowsOs(String osName) {
        return osName != null && osName.toLowerCase(Locale.ROOT).contains("win");
    }

    public static boolean isBatchShim(String executable) {
        if (executable == null) return false;
        String lower = executable.trim().toLowerCase(Locale.ROOT);
        if (lower.endsWith("\"")) lower = lower.substring(0, lower.length() - 1);
        return lower.endsWith(".cmd") || lower.endsWith(".bat");
    }

    /** Wraps a shell command string in the platform's standard non-interactive shell argv. */
    public static List<String> shellCommand(String command) {
        Objects.requireNonNull(command, "command");
        return isWindows()
                ? List.of("cmd.exe", "/d", "/s", "/c", command)
                : List.of("/bin/sh", "-lc", command);
    }

    /** Relativizes {@code target} under {@code root} with forward slashes for portable evidence records. */
    public static String relativePortablePath(Path root, Path target) {
        Objects.requireNonNull(root, "root");
        Objects.requireNonNull(target, "target");
        return normalizeSeparators(root.relativize(target).toString());
    }

    public static String normalizeSeparators(String path) {
        return path == null ? "" : path.replace('\\', '/');
    }
}
