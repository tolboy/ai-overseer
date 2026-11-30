package dev.oseer;

import dev.oseer.execution.GrokSessionActivity;
import dev.oseer.process.ProcessRunner;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A silent Grok pipe is not a hang if the session file is still growing; a frozen session is.
 */
public final class VendorStallTest implements Suite {
    @Override public String name() { return "vendor stall"; }

    @Override public void run(Check check) throws Exception {
        check.eq("Grok encodes /tmp the way session folders are named",
                "%2Ftmp", GrokSessionActivity.encode("/tmp"));
        check.eq("and decodes it back", "/tmp", GrokSessionActivity.decode("%2Ftmp"));

        Path sandbox = Files.createTempDirectory("oseer-vendor-stall-");
        Path grokHome = sandbox.resolve("grok-home");
        Path project = sandbox.resolve("project");
        Files.createDirectories(project);
        Path session = GrokSessionActivity.sessionRoot(project, grokHome);
        check.eq("the session folder is under an encoded cwd",
                grokHome.resolve("sessions").resolve(GrokSessionActivity.encode(
                        project.toAbsolutePath().normalize().toString())),
                session);

        Path updates = session.resolve("sid").resolve("updates.jsonl");
        Files.createDirectories(updates.getParent());
        Files.writeString(updates, "{}\n");
        GrokSessionActivity growing = new GrokSessionActivity(project, grokHome.toString());
        long started = growing.activityNanos();
        Thread.sleep(30);
        Files.writeString(updates, "{}\n{}\n");
        check.that("a growing session file counts as activity", growing.activityNanos() > started);

        Path stdout = sandbox.resolve("out.txt");
        Path stderr = sandbox.resolve("err.txt");
        List<String> silent = stub("sleep-brief");

        AtomicBoolean keepWriting = new AtomicBoolean(true);
        GrokSessionActivity live = new GrokSessionActivity(project, grokHome.toString());
        Thread writer = Thread.ofVirtual().start(() -> {
            try {
                int n = 0;
                while (keepWriting.get()) {
                    Files.writeString(updates, "{\"n\":" + (n++) + "}\n", java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
                    Thread.sleep(200);
                }
            } catch (Exception ignored) { }
        });
        try {
            ProcessRunner.Result busy = new ProcessRunner().runVendor(
                    silent, sandbox, Duration.ofSeconds(6), 1024, null,
                    stdout, stderr, 1024, Duration.ofSeconds(1), live::activityNanos);
            check.that("a silent stdout with a growing session is not a stall", !busy.stalled());
            check.that("and is not a wall-clock timeout either", !busy.timedOut());
        } finally {
            keepWriting.set(false);
            writer.join(Duration.ofSeconds(2));
        }

        GrokSessionActivity frozen = new GrokSessionActivity(project, grokHome.toString());
        frozen.activityNanos();
        ProcessRunner.Result quiet = new ProcessRunner().runVendor(
                silent, sandbox, Duration.ofSeconds(6), 1024, null,
                stdout, stderr, 1024, Duration.ofSeconds(1), frozen::activityNanos);
        check.that("a silent stdout and a frozen session is a stall", quiet.stalled());
        check.that("and is not labelled a wall-clock timeout", !quiet.timedOut());
    }

    private static List<String> stub(String mode) {
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        Path java = Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java");
        List<String> command = new ArrayList<>();
        command.add(java.toString());
        command.add("-cp");
        command.add(absoluteClassPath());
        command.add("dev.oseer.testing.StubVendor");
        command.add(mode);
        return command;
    }

    private static String absoluteClassPath() {
        String separator = java.io.File.pathSeparator;
        String[] entries = System.getProperty("java.class.path").split(java.util.regex.Pattern.quote(separator));
        StringBuilder builder = new StringBuilder();
        for (String entry : entries) {
            if (entry.isBlank()) continue;
            if (builder.length() > 0) builder.append(separator);
            builder.append(Path.of(entry).toAbsolutePath().normalize());
        }
        return builder.toString();
    }
}
