package dev.oseer.ledger;

import dev.oseer.gate.VisualQaRunner;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** #39: the narration and `oseer report` count screenshots the same way; the harness row is `browser`. */
public final class ScreenshotCountTest implements Suite {
    @Override public String name() { return "screenshot-count"; }

    @Override public void run(Check check) {
        List<Map<String, Object>> evidence = List.of(
                Map.of("path", "/r/a.png"), Map.of("path", "/r/b.png"), Map.of("path", "/r/a.png"));
        check.eq("a repeated path is one screenshot", 2, VisualQaRunner.screenshotCount(evidence));
        check.eq("no evidence is zero", 0, VisualQaRunner.screenshotCount(null));

        Map<String, Object> visual = new LinkedHashMap<>();
        visual.put("ran", true);
        visual.put("passed", true);
        visual.put("scenarios", List.of());
        visual.put("screenshots", List.of(Map.of("path", "/r/0/a.png"), Map.of("path", "/r/1/a.png"),
                Map.of("path", "/r/1/b.png")));
        visual.put("screenshot_count", 2L);
        visual.put("attempts", 2L);
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("run_id", "r");
        report.put("stages", List.of(
                Map.of("kind", "visual_harness", "step", "visual_qa", "attempt", 0L, "ok", true),
                Map.of("kind", "role", "step", "visual_qa", "attempt", 0L, "ok", true,
                        "vendor", "google", "model", "m")));
        report.put("visual", visual);
        String text = RunReport.render(report);
        check.contains("the header counts the attempt it reports", text, "browser  passed  2 screenshot(s)");
        check.contains("and says there were more attempts", text, "(last of 2 attempts; 3 in all)");
        check.that("the harness row is named browser", text.lines().anyMatch(line -> line.startsWith("browser ")
                && line.contains("-")));
        check.eq("and visual_qa is listed once, for the role", 1L,
                text.lines().filter(line -> line.startsWith("visual_qa ")).count());
    }
}
