package dev.oseer.execution;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The Grok CLI's session tree for one working directory. Headless Grok writes nothing to
 * stdout, and the only progress is under {@code $GROK_HOME/sessions/<encoded-cwd>/}.
 */
public final class GrokSessionActivity {
    private final FileTreeActivity tree;

    public GrokSessionActivity(Path projectRoot) {
        this(projectRoot, System.getenv("GROK_HOME"));
    }

    public GrokSessionActivity(Path projectRoot, String grokHome) {
        Path home = grokHome == null || grokHome.isBlank()
                ? Path.of(System.getProperty("user.home"), ".grok")
                : Path.of(grokHome);
        boolean windows = dev.oseer.core.Platform.isWindows();
        // A fresh worktree has no session folder until Grok starts and makes one, so the
        // folder is looked up again on every poll until it exists.
        this.tree = new FileTreeActivity(sessionRoot(projectRoot, home, windows),
                () -> sessionRoot(projectRoot, home, windows));
    }

    public long activityNanos() { return tree.activityNanos(); }

    public long lastBytes() { return tree.lastBytes(); }

    public Path sessionRoot() { return tree.root(); }

    public static Path sessionRoot(Path projectRoot, Path grokHome) {
        return sessionRoot(projectRoot, grokHome, dev.oseer.core.Platform.isWindows());
    }

    /**
     * The session folder Grok keeps for {@code projectRoot}. Grok names it after the working
     * directory as it saw it, which may be the real path ({@code /var} is {@code /private/var}
     * on macOS; a symlinked checkout resolves) and, on Windows, may differ in drive-letter
     * case, separators or hex-escape case. Every spelling is tried; the encoded absolute path
     * is the answer while no folder exists yet.
     */
    public static Path sessionRoot(Path projectRoot, Path grokHome, boolean windows) {
        Path sessions = grokHome.resolve("sessions");
        List<String> wants = new ArrayList<>();
        String absolute = projectRoot.toAbsolutePath().normalize().toString();
        wants.add(absolute);
        try {
            String real = projectRoot.toRealPath().toString();
            if (!wants.contains(real)) wants.add(real);
        } catch (IOException | RuntimeException unresolved) {
            // Not there yet, or not readable: the absolute spelling is all there is.
        }
        for (String want : wants) {
            Path encoded = sessions.resolve(encode(want));
            if (Files.isDirectory(encoded)) return encoded;
        }
        if (Files.isDirectory(sessions)) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(sessions)) {
                for (Path candidate : stream) {
                    String decoded = decode(candidate.getFileName().toString());
                    for (String want : wants) {
                        if (samePath(want, decoded, windows) && Files.isDirectory(candidate)) return candidate;
                    }
                }
            } catch (IOException ignored) { }
        }
        return sessions.resolve(encode(absolute));
    }

    /** Equal paths; on Windows regardless of case, separators and a trailing separator. */
    public static boolean samePath(String want, String decoded, boolean windows) {
        if (want.equals(decoded)) return true;
        if (!windows) return false;
        return normalizeWindows(want).equals(normalizeWindows(decoded));
    }

    private static String normalizeWindows(String path) {
        String slashed = path.replace('\\', '/');
        while (slashed.length() > 3 && slashed.endsWith("/")) slashed = slashed.substring(0, slashed.length() - 1);
        return slashed.toLowerCase(Locale.ROOT);
    }

    /** Percent-encode the way Grok names a session folder: {@code /tmp} becomes {@code %2Ftmp}. */
    public static String encode(String path) {
        StringBuilder out = new StringBuilder();
        for (byte raw : path.getBytes(StandardCharsets.UTF_8)) {
            int value = raw & 0xff;
            if ((value >= 'A' && value <= 'Z') || (value >= 'a' && value <= 'z')
                    || (value >= '0' && value <= '9')
                    || value == '-' || value == '_' || value == '.' || value == '~') {
                out.append((char) value);
            } else {
                out.append(String.format(Locale.ROOT, "%%%02X", value));
            }
        }
        return out.toString();
    }

    public static String decode(String encoded) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < encoded.length(); ) {
            char c = encoded.charAt(i);
            if (c == '%' && i + 3 <= encoded.length()) {
                try {
                    out.write(Integer.parseInt(encoded.substring(i + 1, i + 3), 16));
                    i += 3;
                    continue;
                } catch (NumberFormatException ignored) { }
            }
            byte[] literal = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
            out.write(literal, 0, literal.length);
            i++;
        }
        return out.toString(StandardCharsets.UTF_8);
    }
}
