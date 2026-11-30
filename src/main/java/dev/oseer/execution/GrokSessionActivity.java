package dev.oseer.execution;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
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
        this.tree = new FileTreeActivity(sessionRoot(projectRoot, home));
    }

    public long activityNanos() { return tree.activityNanos(); }

    public long lastBytes() { return tree.lastBytes(); }

    public Path sessionRoot() { return tree.root(); }

    public static Path sessionRoot(Path projectRoot, Path grokHome) {
        Path sessions = grokHome.resolve("sessions");
        String want = projectRoot.toAbsolutePath().normalize().toString();
        Path encoded = sessions.resolve(encode(want));
        if (Files.isDirectory(encoded)) return encoded;
        if (Files.isDirectory(sessions)) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(sessions)) {
                for (Path candidate : stream) {
                    if (want.equals(decode(candidate.getFileName().toString()))) return candidate;
                }
            } catch (IOException ignored) { }
        }
        return encoded;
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
