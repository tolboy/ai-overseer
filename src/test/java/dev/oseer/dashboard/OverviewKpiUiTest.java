package dev.oseer.dashboard;

import dev.oseer.json.Json;
import dev.oseer.process.ProcessRunner;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Executes the Overview's KPI functions in Node, without a browser. First live loop run findings:
 * L17 ("all calls priced" at $0 while a subscription call ran) and L7 ("0 agents" and
 * "no results" during model checks and the baseline), L8 (a skipped stage in the cast)
 * and L25 (a pending decision called "closed").
 */
public final class OverviewKpiUiTest implements Suite {
    @Override public String name() { return "overview-kpi-ui"; }

    @Override public void run(Check check) throws Exception {
        String shell = Messages.render(DashboardShell.SCRIPT, "en");
        String page;
        try (var in = DashboardShell.class.getResourceAsStream("/dev/oseer/dashboard/dashboard.html")) {
            page = Messages.render(new String(in.readAllBytes(), StandardCharsets.UTF_8), "en");
        }
        check.contains("the KPI block is marked for extraction", shell, "/*kpi:start*/");
        // PR #70 live M4: a review that failed with no findings is a stop, not "Review done · no findings".
        check.contains("a failed review is not shown as done", shell, "&&(d.ok===true||nFindings>0)");
        // Durations use the UI language's decimal separator.
        check.that("no hardcoded decimal comma", !shell.contains("replace('.',',')"));
        check.contains("codes are shown in words with the code beside them", shell, "window.oseerCodeText=window.oseerCodeText||");
        check.that("and rendered in the page language", !shell.contains("{{t:code."));
        check.that("Build this plan asks on the page, not in a browser dialog", !shell.contains("window.confirm('Build"));
        check.contains("with the cast listed", shell, "run-detail-plan-confirm");
        check.contains("a started run is listed while its pre-run checks run", shell, "window.oseerStartingRuns||{}");
        check.contains("the decision page opens beside the dashboard", page, "form.target='_blank'");
        check.that("every Open decision form is the one that opens a new tab",
                !page.contains("const form=document.createElement('form');form.method='post';form.action='/decide/'+encodeURIComponent(d.run_id)"));
        check.contains("the build question reads Trust once", shell, "const trusted=trust.checked;");
        check.contains("and draws only into the panel that asked", shell, "if(generation!==detailGeneration||forRun!==detailRun)return;");
        check.contains("and warns about profiles whose last check failed", shell, "for(const w of pv.check_warnings||[])confirmBox.append(");
        check.that("a changed plan is warned about on the page", !shell.contains("confirm('The task file is no longer"));
        check.contains("a running run can be stopped from its panel", shell, "window.oseerStopJob(job,d.run_id)");
        check.contains("opening a run clears the previous run's title and findings", shell,
                "el('run-detail-title').textContent=id;");
        check.contains("the every-column runs table shows codes in words", page, "codeText(r.reason)");
        check.contains("advice rewrites only codes the dictionary knows", page, "window.oseerCodeKnown(c)");
        // L25: a detached run exits at its gate; the question is still open and the dashboard
        // answers it. "closed" next to a Resume button read as the opposite.
        check.that("a pending decision is never called closed", !page.contains("no longer waiting"));
        check.contains("it says it is waiting for the person", page, "waiting for your answer");
        check.that("and the button is the ordinary one", !page.contains("Resume waiting and open"));
        ProcessRunner runner = new ProcessRunner();
        try {
            if (!runner.run(List.of("node", "--version"), Path.of("."), Duration.ofSeconds(5)).ok()) {
                System.out.println("skip  overview-kpi-ui execution: Node unavailable");
                return;
            }
        } catch (IOException missing) {
            System.out.println("skip  overview-kpi-ui execution: Node unavailable");
            return;
        }
        String costText = line(page, "function costText(");
        String kpi = between(shell, "/*kpi:start*/", "/*kpi:end*/");
        String script = "'use strict';\n" + costText + "\nconst money=v=>costText(v,0);\n" + kpi + """

                const out={};
                out.inflight=costKpi([{state:'running',total_cost_usd:0,unpriced_calls:0}],[]);
                out.attempt=costKpi([{state:'finished',ok:true,total_cost_usd:0,unpriced_calls:0}],[{view_state:'running'}]);
                out.unpriced=costKpi([{state:'finished',total_cost_usd:0,unpriced_calls:4}],[]);
                out.nothing=costKpi([{state:'finished',total_cost_usd:0,unpriced_calls:0}],[]);
                out.priced=costKpi([{state:'finished',total_cost_usd:0.42,unpriced_calls:0}],[]);
                out.none=costKpi([],[]);
                out.startingCost=costKpi([{state:'starting'}],[]);
                out.startingActive=activeKpi([],[{state:'starting',task_id:'s1-01-env-recorder'}]);
                out.idle=activeKpi([],[{state:'finished',ok:true}]);
                out.busy=activeKpi([{stage:'implement',vendor:'codex'}],[]);
                out.startingLabel=runLabel({state:'starting'});
                out.deadLabel=runLabel({state:'no_summary'});
                out.castSkip=castSkip([{skipped:'condition_not_met:visual_qa_required',skipped_for:'s1-01'},{skipped:'condition_not_met:visual_qa_required',skipped_for:'s1-01'}]);
                out.castLive=castSkip([{skipped:null},{skipped:'condition_not_met:visual_qa_required'}]);
                console.log(JSON.stringify(out));
                """;
        Path scratch = Files.createTempDirectory("oseer-kpi-ui-");
        Path file = scratch.resolve("kpi.cjs");
        try {
            Files.writeString(file, script);
            var result = runner.run(List.of("node", file.toAbsolutePath().toString()), scratch, Duration.ofSeconds(10));
            if (!result.ok()) throw new IllegalStateException(result.stderr() + result.stdout());
            Map<String, Object> data = Json.parseObject(result.stdout());
            check.contains("a running run at $0 is not 'all calls priced'", note(data, "inflight"), "calls in flight");
            check.that("and does not claim the calls are priced", !note(data, "inflight").contains("all calls priced"));
            check.eq("its cost is unknown, not $0", "cost unknown", value(data, "inflight"));
            check.contains("a running attempt counts as in flight too", note(data, "attempt"), "calls in flight");
            check.contains("unpriced calls are named", note(data, "unpriced"), "4 unpriced call(s)");
            check.contains("and the value is unknown", value(data, "unpriced"), "cost unknown");
            check.contains("$0 with nothing priced is not 'all calls priced'", note(data, "nothing"), "no call reported a price");
            check.contains("a priced run still says so", note(data, "priced"), "all calls priced");
            check.eq("no runs, no figure", "—", value(data, "none"));
            // L7: model checks and baseline, before any vendor.
            check.contains("a starting run is in flight for the cost card", note(data, "startingCost"), "calls in flight");
            check.contains("the active card says a run is starting", note(data, "startingActive"), "run starting");
            check.contains("and names its task", note(data, "startingActive"), "s1-01-env-recorder");
            check.eq("idle says no agents", "No agents running", note(data, "idle"));
            check.eq("a dispatched agent is listed", "implement · codex", note(data, "busy"));
            check.eq("a starting run is labelled starting", "starting", data.get("startingLabel"));
            check.eq("a dead reservation still has no results", "no results", data.get("deadLabel"));
            // L8: a stage the task skips is muted with why.
            check.eq("a skipped look stage says why", "skipped for s1-01 · visual QA not required", data.get("castSkip"));
            check.eq("a stage with any live profile is drawn as before", null, data.get("castLive"));
        } finally {
            Files.deleteIfExists(file);
            Files.deleteIfExists(scratch);
        }
    }

    @SuppressWarnings("unchecked")
    private static String note(Map<String, Object> data, String key) {
        return String.valueOf(((Map<String, Object>) data.get(key)).get("note"));
    }

    @SuppressWarnings("unchecked")
    private static String value(Map<String, Object> data, String key) {
        return String.valueOf(((Map<String, Object>) data.get(key)).get("value"));
    }

    static String between(String source, String start, String end) {
        int a = source.indexOf(start);
        int b = source.indexOf(end, a + start.length());
        if (a < 0 || b < 0) throw new IllegalStateException("missing UI extraction markers " + start);
        return source.substring(a + start.length(), b);
    }

    static String line(String source, String start) {
        int a = source.indexOf(start);
        if (a < 0) throw new IllegalStateException("missing " + start);
        int b = source.indexOf('\n', a);
        return source.substring(a, b < 0 ? source.length() : b);
    }
}
