package dev.oseer;

import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** `oseer dashboard --help` prints usage and exits; it used to start a server that never returned. */
public final class DashboardHelpTest implements Suite {
    @Override public String name() { return "dashboard-help"; }

    @Override public void run(Check check) throws Exception {
        for (List<String> args : List.of(List.of("dashboard", "--help"), List.of("dashboard", "--port", "0", "-h"),
                List.of("settings", "--help"))) {
            Path project = Files.createTempDirectory("oseer-dashboard-help");
            Path home = Files.createTempDirectory("oseer-dashboard-help-home");
            List<String> command = new ArrayList<>();
            boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
            command.add(Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java").toString());
            command.add("-cp");
            command.add(classPath());
            command.add("dev.oseer.Main");
            command.addAll(args);
            ProcessBuilder builder = new ProcessBuilder(command).directory(project.toFile())
                    .redirectError(ProcessBuilder.Redirect.DISCARD);
            builder.environment().put("OSEER_CONFIG_HOME", home.toString());
            Process process = builder.start();
            boolean exited = process.waitFor(30, TimeUnit.SECONDS);
            if (!exited) process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            String label = String.join(" ", args);
            check.that(label + " exits instead of serving", exited);
            check.eq(label + " exits 0", 0, exited ? process.exitValue() : -1);
            check.contains(label + " prints usage", stdout, "usage: oseer dashboard");
            check.that(label + " starts no server", !stdout.contains("\"url\""));
        }
    }

    private static String classPath() {
        List<String> absolute = new ArrayList<>();
        for (String entry : System.getProperty("java.class.path").split(java.util.regex.Pattern.quote(java.io.File.pathSeparator))) {
            absolute.add(Path.of(entry).toAbsolutePath().toString());
        }
        return String.join(java.io.File.pathSeparator, absolute);
    }
}
