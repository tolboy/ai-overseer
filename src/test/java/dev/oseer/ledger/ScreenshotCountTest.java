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

        // Review m9c: the aggregation itself, across two browser attempts.
        Map<String, Object> aggregated = RunReport.visual(List.of(
                Map.of("kind", "visual_harness", "ok", false, "scenarios", List.of(Map.of("name", "first")),
                        "screenshots", List.of(Map.of("path", "/r/0/a.png"), Map.of("path", "/r/0/b.png"),
                                Map.of("path", "/r/0/c.png"))),
                Map.of("kind", "role", "step", "visual_qa"),
                Map.of("kind", "visual_harness", "ok", true, "scenarios", List.of(Map.of("name", "second")),
                        "screenshots", List.of(Map.of("path", "/r/1/a.png"), Map.of("path", "/r/1/a.png")))));
        check.eq("two browser attempts are counted", 2L, aggregated.get("attempts"));
        check.eq("passed describes the last attempt", Boolean.TRUE, aggregated.get("passed"));
        check.eq("and the count is that attempt's, deduplicated", 1L, aggregated.get("screenshot_count"));
        check.eq("while every attempt's distinct files are kept", 4, ((List<?>) aggregated.get("screenshots")).size());
        check.eq("and every attempt's scenarios", 2, ((List<?>) aggregated.get("scenarios")).size());
        check.eq("no browser stage means it did not run", false, RunReport.visual(List.of()).get("ran"));

        // A report written before #39 has neither screenshot_count nor attempts.
        Map<String, Object> legacy = new LinkedHashMap<>();
        legacy.put("ran", true);
        legacy.put("passed", false);
        legacy.put("scenarios", List.of());
        legacy.put("screenshots", List.of(Map.of("path", "/r/a.png"), Map.of("path", "/r/b.png")));
        Map<String, Object> old = new LinkedHashMap<>();
        old.put("run_id", "old");
        old.put("stages", List.of());
        old.put("visual", legacy);
        String legacyText = RunReport.render(old);
        check.contains("a pre-#39 report still renders its screenshot count", legacyText,
                "browser  failed  2 screenshot(s)");
        check.that("without an attempts note", !legacyText.contains("last of"));
    }
}
