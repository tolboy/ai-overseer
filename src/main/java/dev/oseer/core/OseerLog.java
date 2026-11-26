package dev.oseer.core;

import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * Lightweight, zero-dependency structured diagnostic logger for AI Overseer.
 *
 * <p>Overseer's CLI contract keeps {@code stdout} strictly to a single JSON object and
 * {@code stderr} to operator narration. Diagnostic logging is therefore {@link Level#OFF}
 * by default and activates only when {@code oseer.log.level} (system property) or
 * {@code OSEER_LOG_LEVEL} (environment variable) is configured, or when a custom {@link Sink}
 * is installed. Output never touches {@code stdout}, and obvious credential patterns are
 * redacted before emission.
 */
public final class OseerLog {

    public enum Level {
        TRACE(0),
        DEBUG(1),
        INFO(2),
        WARN(3),
        ERROR(4),
        OFF(5);

        private final int priority;

        Level(int priority) {
            this.priority = priority;
        }

        public boolean allows(Level messageLevel) {
            return this != OFF && messageLevel.priority >= this.priority;
        }

        public static Level parse(String raw, Level fallback) {
            if (raw == null || raw.isBlank()) return fallback;
            return switch (raw.strip().toUpperCase(Locale.ROOT)) {
                case "TRACE" -> TRACE;
                case "DEBUG", "FINE", "FINEST" -> DEBUG;
                case "INFO" -> INFO;
                case "WARN", "WARNING" -> WARN;
                case "ERROR", "SEVERE" -> ERROR;
                case "OFF", "NONE" -> OFF;
                default -> fallback;
            };
        }
    }

    public record Record(Instant timestamp, Level level, String logger, String message, Throwable cause) {
        public Record {
            timestamp = Objects.requireNonNull(timestamp, "timestamp");
            level = Objects.requireNonNull(level, "level");
            logger = Objects.requireNonNull(logger, "logger");
            message = Objects.requireNonNullElse(message, "");
        }

        public String format() {
            StringBuilder line = new StringBuilder(96);
            line.append(timestamp).append(" [").append(level).append("] ")
                    .append(logger).append(" - ").append(message);
            if (cause != null) {
                line.append(" (").append(cause.getClass().getSimpleName());
                if (cause.getMessage() != null && !cause.getMessage().isBlank()) {
                    line.append(": ").append(redact(cause.getMessage()));
                }
                line.append(')');
            }
            return line.toString();
        }
    }

    @FunctionalInterface
    public interface Sink {
        void accept(Record record);
    }

    private static final Pattern SECRET_PATTERN = Pattern.compile(
            "(?i)(sk-[A-Za-z0-9_-]{8,}|xai-[A-Za-z0-9_-]{8,}|gh[pousr]_[A-Za-z0-9]{8,}"
                    + "|bearer\\s+[A-Za-z0-9._-]{8,}"
                    + "|(api[_-]?key|token|secret|password)\\s*[=:]\\s*\\S+)");

    private static final Sink STDERR_SINK = record -> System.err.println(record.format());
    private static final AtomicReference<Level> LEVEL = new AtomicReference<>(resolveDefaultLevel());
    private static final AtomicReference<Sink> SINK = new AtomicReference<>(STDERR_SINK);

    private final String name;

    private OseerLog(String name) {
        this.name = name;
    }

    public static OseerLog of(Class<?> owner) {
        Objects.requireNonNull(owner, "owner");
        return new OseerLog(owner.getSimpleName().isEmpty() ? owner.getName() : owner.getSimpleName());
    }

    public static OseerLog of(String name) {
        return new OseerLog(Preconditions.requireNonBlank(name, "name"));
    }

    public static Level level() {
        return LEVEL.get();
    }

    public static void setLevel(Level level) {
        LEVEL.set(Objects.requireNonNull(level, "level"));
    }

    public static void setSink(Sink sink) {
        SINK.set(sink == null ? STDERR_SINK : sink);
    }

    public static void resetDefaults() {
        LEVEL.set(resolveDefaultLevel());
        SINK.set(STDERR_SINK);
    }

    public boolean isEnabled(Level messageLevel) {
        return LEVEL.get().allows(Objects.requireNonNull(messageLevel, "messageLevel"));
    }

    public void trace(String message) {
        log(Level.TRACE, message, null);
    }

    public void debug(String message) {
        log(Level.DEBUG, message, null);
    }

    public void debug(String message, Throwable cause) {
        log(Level.DEBUG, message, cause);
    }

    public void info(String message) {
        log(Level.INFO, message, null);
    }

    public void warn(String message) {
        log(Level.WARN, message, null);
    }

    public void warn(String message, Throwable cause) {
        log(Level.WARN, message, cause);
    }

    public void error(String message, Throwable cause) {
        log(Level.ERROR, message, cause);
    }

    public void log(Level messageLevel, String message, Throwable cause) {
        if (!LEVEL.get().allows(messageLevel)) return;
        String safeMessage = redact(Objects.requireNonNullElse(message, ""));
        Record record = new Record(Instant.now(), messageLevel, name, safeMessage, cause);
        try {
            SINK.get().accept(record);
        } catch (RuntimeException ignored) {
            // Diagnostic logging must never disrupt business execution.
        }
    }

    public static String redact(String text) {
        if (text == null || text.isEmpty()) return "";
        return SECRET_PATTERN.matcher(text).replaceAll("[redacted]");
    }

    private static Level resolveDefaultLevel() {
        String configured = System.getProperty("oseer.log.level");
        if (configured == null || configured.isBlank()) {
            configured = System.getenv("OSEER_LOG_LEVEL");
        }
        return Level.parse(configured, Level.OFF);
    }
}
