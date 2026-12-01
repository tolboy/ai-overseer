package dev.oseer.cli;

import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Round-3 follow-up to #67: the batch launcher's Ctrl-C sweep and hook lifecycle. */
public final class BatchLauncherTest implements Suite {
    @Override public String name() { return "batch-launcher"; }

    @Override public void run(Check check) throws Exception {
        Path dir = Files.createTempDirectory("oseer-batch-launcher-");
        try {
            BatchRuns.ProcessLauncher launcher = BatchRuns.processLauncher();
            check.that("a fresh launcher is not stopping", !launcher.stopping());
            launcher.stopAll(); // what the Ctrl-C hook runs
            check.that("after the sweep it is stopping", launcher.stopping());
            check.rejects("and refuses to start a run", "the batch is stopping",
                    () -> launcher.launch(dir, List.of("version"), dir.resolve("o"), dir.resolve("e")));
            check.that("nothing was started", !Files.exists(dir.resolve("o")));
            launcher.close();
            check.eq("closing removed its shutdown hook (nothing left to remove)", false,
                    Runtime.getRuntime().removeShutdownHook(hook(launcher)));
            launcher.close(); // twice is harmless
            check.that("closing twice is harmless", true);
        } finally {
            try (var walk = Files.walk(dir)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
            }
        }
    }

    private static Thread hook(BatchRuns.ProcessLauncher launcher) throws Exception {
        var field = BatchRuns.ProcessLauncher.class.getDeclaredField("hook");
        field.setAccessible(true);
        return (Thread) field.get(launcher);
    }
}
