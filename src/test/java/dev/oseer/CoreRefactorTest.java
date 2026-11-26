package dev.oseer;

import dev.oseer.core.Maps;
import dev.oseer.core.OseerLog;
import dev.oseer.core.Platform;
import dev.oseer.core.Preconditions;
import dev.oseer.run.Workspace;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Verifies core architectural foundations introduced during refactoring:
 * {@link OseerLog}, {@link Platform}, {@link Maps}, {@link Preconditions}, and
 * {@link Workspace#guarded(Workspace)} fatal-error boundaries.
 */
public final class CoreRefactorTest implements Suite {

    @Override
    public String name() {
        return "core-refactor";
    }

    @Override
    public void run(Check check) {
        loggingChecks(check);
        platformChecks(check);
        mapsChecks(check);
        preconditionsChecks(check);
        workspaceGuardChecks(check);
    }

    private void loggingChecks(Check check) {
        OseerLog.Level originalLevel = OseerLog.level();
        try {
            OseerLog.resetDefaults();
            String configuredLevel = System.getProperty("oseer.log.level");
            if (configuredLevel == null || configuredLevel.isBlank()) configuredLevel = System.getenv("OSEER_LOG_LEVEL");
            check.eq("reset applies the configured level, defaulting to OFF",
                    OseerLog.Level.parse(configuredLevel, OseerLog.Level.OFF), OseerLog.level());

            List<OseerLog.Record> records = new ArrayList<>();
            OseerLog.setSink(records::add);
            OseerLog.setLevel(OseerLog.Level.DEBUG);

            OseerLog log = OseerLog.of(CoreRefactorTest.class);
            log.trace("trace should be filtered");
            log.debug("debug message with sk-1234567890abcdef and Bearer tok_abcdefgh1234");
            log.warn("auth failure", new IOException("api_key=supersecret999 token:xyz123456",
                    new IOException("nested-secret-value")));
            log.debug("auth response {\"api_key\":\"custom key with spaces and \\\"quotes\\\"\",\"ok\":false}");
            log.debug("escaped {\\\"api_key\\\":\\\"nested secret with \\\\\\\"quotes\\\\\\\"\\\",\\\"ok\\\":false}");
            log.debug("truncated {\"api_key\":\"partial secret without closing quote");
            log.warn("anonymous cause", new IOException("anon-boom") {});

            check.eq("trace filtered and debug+warn captured", 6, records.size());
            String first = records.get(0).format();
            check.that("sk key redacted", !first.contains("sk-1234567890abcdef") && first.contains("[redacted]"));
            check.that("bearer token redacted", !first.contains("tok_abcdefgh1234"));

            String second = records.get(1).format();
            check.that("cause api_key redacted", !second.contains("supersecret999"));
            check.that("cause token redacted", !second.contains("xyz123456"));
            check.that("cause type preserved", second.contains("IOException"));
            String rawRecord = records.get(1).toString();
            check.that("structured sink records contain only sanitized cause data",
                    !rawRecord.contains("supersecret999") && !rawRecord.contains("xyz123456")
                            && !rawRecord.contains("nested-secret-value"));
            String fields = records.get(2).message();
            check.that("JSON field redaction masks the whole quoted value without eating the next field",
                    !fields.contains("custom key") && !fields.contains("quotes")
                            && fields.contains("\"ok\":false"));
            String escaped = records.get(3).message();
            check.that("escaped JSON field redaction masks nested secret without eating next field",
                    !escaped.contains("nested secret") && !escaped.contains("quotes")
                            && escaped.contains("\\\"ok\\\":false"));
            String truncated = records.get(4).message();
            check.that("truncated quoted secret is masked to end of input",
                    !truncated.contains("partial") && !truncated.contains("closing quote"));
            OseerLog.Record anon = records.get(5);
            check.that("anonymous exception subclass gets a non-blank cause type",
                    anon.cause() != null && !anon.cause().type().isBlank());

            // Throwing sink must never crash caller
            OseerLog.setSink(record -> {
                throw new IllegalStateException("broken sink");
            });
            boolean survived = true;
            try {
                log.error("must not propagate sink exception", new RuntimeException("boom"));
            } catch (RuntimeException leaked) {
                survived = false;
            }
            check.that("throwing log sink is isolated from callers", survived);

            check.eq("level parse handles aliases", OseerLog.Level.DEBUG, OseerLog.Level.parse("FINE", OseerLog.Level.OFF));
            check.eq("level parse falls back on garbage", OseerLog.Level.WARN, OseerLog.Level.parse("bogus", OseerLog.Level.WARN));
        } finally {
            OseerLog.resetDefaults();
            OseerLog.setLevel(originalLevel);
        }
    }

    private void platformChecks(Check check) {
        Locale previous = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            check.that("Turkish locale still recognizes WINDOWS", Platform.isWindowsOs("WINDOWS 11"));
            check.that("Linux is not Windows", !Platform.isWindowsOs("Linux"));
            check.that("null OS name is not Windows", !Platform.isWindowsOs(null));

            check.that("cmd shim detected", Platform.isBatchShim("C:\\tools\\codex.CMD"));
            check.that("quoted bat shim detected", Platform.isBatchShim("\"tool.bat\""));
            check.that("exe is not a batch shim", !Platform.isBatchShim("node.exe"));
            check.that("null is not a batch shim", !Platform.isBatchShim(null));
        } finally {
            Locale.setDefault(previous);
        }

        check.eq("normalizeSeparators converts backslashes", "a/b/c.txt", Platform.normalizeSeparators("a\\b\\c.txt"));
        check.eq("normalizeSeparators handles null", "", Platform.normalizeSeparators(null));
        Path base = Path.of("project").toAbsolutePath();
        check.eq("relativePortablePath uses forward slashes", "sub/file.json",
                Platform.relativePortablePath(base, base.resolve("sub").resolve("file.json")));
        List<String> shell = Platform.shellCommand("echo hi");
        check.that("shellCommand ends with command argument", !shell.isEmpty() && "echo hi".equals(shell.getLast()));
    }

    private void mapsChecks(Check check) {
        Map<Object, Object> raw = new LinkedHashMap<>();
        raw.put("name", "alpha");
        raw.put("blank", "   ");
        raw.put("count", 42L);
        raw.put("ratio", 1.5);
        raw.put("nan", Double.NaN);
        raw.put("flag", Boolean.TRUE);
        raw.put(123, "numeric-key");

        check.eq("optionalString reads non-blank", Optional.of("alpha"), Maps.optionalString(raw, "name"));
        check.eq("optionalString rejects blank", Optional.empty(), Maps.optionalString(raw, "blank"));
        check.eq("optionalString handles null map", Optional.empty(), Maps.optionalString(null, "name"));
        check.eq("nonBlankString trims check", null, Maps.nonBlankString("  "));
        check.eq("stringOrNull strips", "hi", Maps.stringOrNull("  hi  "));
        check.eq("stringOrDefault falls back on non-string", "def", Maps.stringOrDefault(42, "def"));
        check.eq("longOf parses number", 42L, Maps.longOf(raw.get("count"), -1L));
        check.eq("longOf falls back on string", -1L, Maps.longOf("42", -1L));
        check.eq("intOf parses number", 42, Maps.intOf(raw.get("count"), -1));
        check.eq("doubleOf parses finite number", 1.5, Maps.doubleOf(raw.get("ratio"), 0.0));
        check.eq("doubleOf rejects NaN", 9.0, Maps.doubleOf(raw.get("nan"), 9.0));
        check.that("boolOf true", Maps.boolOf(raw.get("flag")));
        check.that("boolOf false on non-boolean", !Maps.boolOf("true"));

        Map<String, Object> copy = Maps.copyMap(raw);
        check.eq("copyMap stringifies non-string keys", "numeric-key", copy.get("123"));
        check.eq("copyMapOrNull returns null for non-map", null, Maps.copyMapOrNull("not-a-map"));
        check.eq("stringListOf converts items and skips nulls", List.of("a", "2"),
                Maps.stringListOf(java.util.Arrays.asList("a", null, 2)));
        check.eq("mapListOf filters non-maps safely", 1,
                Maps.mapListOf(List.of("skip", Map.of("k", "v"), 7)).size());

        Map<String, Object> target = new LinkedHashMap<>();
        Maps.putIfNonNull(target, "present", "yes");
        Maps.putIfNonNull(target, "absent", null);
        check.that("putIfNonNull omits nulls", target.containsKey("present") && !target.containsKey("absent"));
        check.eq("firstNonNull finds first available key", "alpha", Maps.firstNonNull(raw, "missing", "name", "flag"));
    }

    private void preconditionsChecks(Check check) {
        check.eq("requireNonNull returns value", "ok", Preconditions.requireNonNull("ok", "v"));
        assertThrows(check, "requireNonNull throws NPE", NullPointerException.class,
                () -> Preconditions.requireNonNull(null, "v"));
        assertThrows(check, "requireNonBlank rejects blank", IllegalArgumentException.class,
                () -> Preconditions.requireNonBlank("   ", "v"));
        assertThrows(check, "requirePositive rejects zero", IllegalArgumentException.class,
                () -> Preconditions.requirePositive(0, "n"));
        check.eq("requireNonNegative accepts zero", 0L, Preconditions.requireNonNegative(0, "n"));
        assertThrows(check, "requireNonNegative rejects negative", IllegalArgumentException.class,
                () -> Preconditions.requireNonNegative(-1, "n"));

        // Non-fatal AssertionError is allowed through rethrowIfFatal; VirtualMachineError is rethrown
        boolean assertionAllowed = true;
        try {
            Preconditions.rethrowIfFatal(new AssertionError("non-fatal"));
        } catch (Error e) {
            assertionAllowed = false;
        }
        check.that("rethrowIfFatal allows non-VM Error", assertionAllowed);
        assertThrows(check, "rethrowIfFatal rethrows OutOfMemoryError", OutOfMemoryError.class,
                () -> Preconditions.rethrowIfFatal(new OutOfMemoryError("oom")));

        // Interrupt restoration
        Thread.interrupted(); // clear
        Preconditions.restoreInterrupt(new IOException("not an interrupt"));
        check.that("restoreInterrupt ignores non-InterruptedException", !Thread.currentThread().isInterrupted());
        Preconditions.restoreInterrupt(new InterruptedException("cancelled"));
        check.that("restoreInterrupt sets thread interrupt flag", Thread.interrupted());
    }

    private void workspaceGuardChecks(Check check) {
        check.that("guarded(null) returns NONE", Workspace.guarded(null) == Workspace.NONE);

        Workspace runtimeFailing = new Workspace() {
            @Override public void state(State state) {
                throw new IllegalStateException("board down");
            }
            @Override public void note(String text) {
                throw new AssertionError("assertion inside board");
            }
            @Override public void stage(String name) {
                throw new OutOfMemoryError("fatal oom");
            }
        };
        Workspace guarded = Workspace.guarded(runtimeFailing);
        check.that("guarded is idempotent", Workspace.guarded(guarded) == guarded);

        boolean contained = true;
        try {
            guarded.state(Workspace.State.RUNNING);
            guarded.note("hello");
        } catch (Throwable leaked) {
            contained = false;
        }
        check.that("guarded workspace contains RuntimeException and non-fatal Error", contained);
        assertThrows(check, "guarded workspace propagates VirtualMachineError", OutOfMemoryError.class,
                () -> guarded.stage("implement"));
    }

    private static void assertThrows(Check check, String description, Class<? extends Throwable> type,
                                     Check.ThrowingRunnable body) {
        try {
            body.run();
            check.that(description + " (nothing thrown)", false);
        } catch (Throwable thrown) {
            check.that(description + " (got " + thrown.getClass().getSimpleName() + ")", type.isInstance(thrown));
        }
    }
}
