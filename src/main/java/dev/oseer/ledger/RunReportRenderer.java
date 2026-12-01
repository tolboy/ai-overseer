package dev.oseer.ledger;

import dev.oseer.config.Profile;
import dev.oseer.core.Maps;
import dev.oseer.run.NextStep;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Renders {@link RunReport} maps into deterministic human-readable terminal tables.
 */
final class RunReportRenderer {

    private RunReportRenderer() {}

    static String render(Map<String, Object> report) {
        StringBuilder out = new StringBuilder();
        out.append("run      ").append(report.get("run_id")).append('\n');
        out.append("task     ").append(report.get("task_id"))
                .append("  risk=").append(report.get("risk")).append('\n');
        Object goal = report.get("goal");
        if (goal != null) out.append("goal     ").append(goal).append('\n');
        out.append("outcome  ").append(Boolean.TRUE.equals(report.get("ok")) ? "ok" : "STOPPED")
                .append("  ").append(report.get("reason"))
                .append("  next=").append(report.get("next_action"));
        if (report.get("budget_limit_hit") != null) {
            out.append("  limit=").append(report.get("budget_limit_hit"));
        }
        out.append('\n');

        appendHeaderSections(out, report);
        appendStages(out, report);
        appendVendors(out, report);
        appendFailovers(out, report);
        appendVisual(out, report);
        appendChangedAndTotals(out, report);
        return out.toString();
    }

    private static void appendHeaderSections(StringBuilder out, Map<String, Object> report) {
        if (report.get("acceptance_evidence") instanceof Map<?, ?> recorded) {
            out.append("accepted ");
            if (recorded.get("commands") instanceof List<?> list && !list.isEmpty()) {
                out.append(" commands=").append(list.size());
            }
            if (recorded.get("checks") instanceof List<?> list && !list.isEmpty()) {
                out.append(" checks=").append(list.size());
            }
            out.append('\n');
        }
        if (report.get("unverified_findings") instanceof List<?> unverified && !unverified.isEmpty()) {
            out.append("unverified ").append(unverified.size());
            for (Object item : unverified) {
                if (item instanceof Map<?, ?> row) {
                    out.append("\n          ").append(row.get("id")).append("  ")
                            .append(row.get("verification_reason")).append("  ")
                            .append(row.get("verification_detail"));
                }
            }
            out.append('\n');
        }
        if (report.get("candidate_review_passed") != null) {
            out.append("review   ").append(Boolean.TRUE.equals(report.get("candidate_review_passed"))
                            ? "the candidate passed every review that ran"
                            : "the candidate has not passed review")
                    .append("  open blockers=").append(text(report.get("open_blocking_findings")))
                    .append('\n');
        }
        List<Map<String, Object>> pending = Maps.mapListOf(report.get("pending_stages"));
        if (!pending.isEmpty()) {
            List<String> owed = new ArrayList<>();
            for (Map<String, Object> row : pending) {
                owed.add(row.get("stage") + " (" + row.get("reason") + ")");
            }
            out.append("owed     the workflow did not finish: ").append(String.join(", ", owed)).append('\n');
        }
        if (report.get("next_step") instanceof Map<?, ?> structured) {
            NextStep.render(out, structured);
        } else if (report.get("safe_next_step") instanceof String step) {
            out.append("do next  ").append(step).append('\n');
        }
        if (report.get("decision") instanceof Map<?, ?> map) {
            out.append("human    ").append(map.get("state"))
                    .append(map.get("decision") == null ? "" : " -> " + map.get("decision"))
                    .append("  options=").append(map.get("options")).append('\n');
        }
        if (report.get("contract_gap_waiver") instanceof Map<?, ?> waiver) {
            out.append("waived   contract_gap ").append(waiver.get("finding_id"))
                    .append("  also ").append(waiver.get("waived_findings"));
            Object note = waiver.get("note");
            if (note != null && !String.valueOf(note).isBlank()) out.append("  ").append(note);
            out.append('\n');
        }
    }

    private static void appendStages(StringBuilder out, Map<String, Object> report) {
        out.append('\n').append("stage           attempt  ok  vendor/model                    "
                + "cost      tokens        ms\n");
        for (Map<String, Object> stage : Maps.mapListOf(report.get("stages"))) {
            String who = "role".equals(stage.get("kind"))
                    ? Profile.modelLabel(text(stage.getOrDefault("vendor", "?")),
                            text(stage.getOrDefault("model", "?")))
                    : "-";
            Map<String, Object> tokens = Maps.copyMap(stage.get("tokens"));
            out.append(String.format(Locale.ROOT, "%-15s %7s  %-3s %-30s  %-8s  %-12s %8s%n",
                    // The harness and the visual_qa role are both recorded under the step
                    // `visual_qa`; the table listed it twice. The harness row is the browser.
                    clip("visual_harness".equals(stage.get("kind")) ? "browser" : text(stage.get("step")), 15),
                    text(stage.get("attempt")),
                    Boolean.TRUE.equals(stage.get("ok")) ? "ok"
                            : Boolean.FALSE.equals(stage.get("ok")) ? "NO" : "-",
                    clip(who, 30),
                    money(stage.get("cost_usd")),
                    text(tokens.get("input")) + "/" + text(tokens.get("output")),
                    text(stage.get("duration_millis"))));
            for (Map<String, Object> command : Maps.mapListOf(stage.get("commands"))) {
                if (command.get("attribution") == null) continue;
                out.append("  check ").append(text(command.get("command"))).append("  ")
                        .append(command.get("attribution"));
                if (command.get("failed_tests") instanceof List<?> tests) out.append("  tests=").append(tests);
                if (command.get("new_failed_tests") instanceof List<?> fresh) out.append("  new=").append(fresh);
                out.append('\n');
            }
        }
    }

    private static void appendVendors(StringBuilder out, Map<String, Object> report) {
        List<Map<String, Object>> vendors = Maps.mapListOf(report.get("vendors"));
        if (vendors.isEmpty()) return;
        out.append('\n').append("vendor/model                     calls  fail  "
                + "cost      in/out tokens        ms\n");
        for (Map<String, Object> row : vendors) {
            out.append(String.format(Locale.ROOT, "%-32s %5s %5s  %-8s  %-18s %8s%n",
                    clip(Profile.modelLabel(text(row.get("vendor")), text(row.get("model"))), 32),
                    text(row.get("calls")), text(row.get("failed_calls")),
                    money(row.get("cost_usd")),
                    text(row.get("input_tokens")) + "/" + text(row.get("output_tokens")),
                    text(row.get("duration_millis"))));
            long unknownCost = Maps.longOf(row.get("cost_unknown_calls"), 0L);
            long unknownTokens = Maps.longOf(row.get("tokens_unknown_calls"), 0L);
            if (unknownCost > 0 || unknownTokens > 0) {
                out.append("    not reported by this vendor: cost on ").append(unknownCost)
                        .append(" call(s), some token fields on ").append(unknownTokens).append(" call(s)\n");
            }
        }
    }

    private static void appendFailovers(StringBuilder out, Map<String, Object> report) {
        List<Map<String, Object>> switches = Maps.mapListOf(report.get("failovers"));
        if (!switches.isEmpty()) {
            out.append('\n').append("failover\n");
            for (Map<String, Object> row : switches) {
                out.append("  ").append(row.get("step")).append(": ")
                        .append(row.get("from_profile")).append(" (").append(row.get("from_vendor"))
                        .append(") ").append(row.get("from_code")).append(" -> ")
                        .append(row.get("to_profile")).append(" (").append(row.get("to_vendor"))
                        .append(")");
                if (row.get("cause") != null) out.append("  cause=").append(row.get("cause"));
                if (row.get("authorized_by") != null) {
                    out.append("  authorized_by=").append(row.get("authorized_by"));
                }
                out.append('\n');
            }
        }
        List<Map<String, Object>> blocked = Maps.mapListOf(report.get("failover_blocked"));
        if (!blocked.isEmpty()) {
            out.append('\n').append("failover refused\n");
            for (Map<String, Object> row : blocked) {
                out.append("  ").append(row.get("from")).append(" -> ").append(row.get("to"))
                        .append(" (").append(row.get("rule")).append(")\n");
            }
        }
    }

    private static void appendVisual(StringBuilder out, Map<String, Object> report) {
        Map<String, Object> visual = Maps.copyMapOrNull(report.get("visual"));
        if (visual == null || !Boolean.TRUE.equals(visual.get("ran"))) return;
        int all = Maps.listOf(visual.get("screenshots")).size();
        long attempts = Maps.longOf(visual.get("attempts"), 1L);
        long count = visual.get("screenshot_count") instanceof Number number ? number.longValue() : all;
        out.append('\n').append("browser  ")
                .append(Boolean.TRUE.equals(visual.get("passed")) ? "passed" : "failed")
                .append("  ").append(count).append(" screenshot(s)");
        if (attempts > 1) {
            out.append("  (last of ").append(attempts).append(" attempts; ").append(all).append(" in all)");
        }
        out.append('\n');

        List<Map<String, Object>> scenarios = Maps.mapListOf(visual.get("scenarios"));
        boolean sharedA11y = true;
        String sharedLine = null;
        for (Map<String, Object> row : scenarios) {
            String line = a11yLine(Maps.mapListOf(row.get("a11y")));
            if (sharedLine == null) sharedLine = line;
            else if (!sharedLine.equals(line)) sharedA11y = false;
        }
        if (sharedLine == null || sharedLine.isEmpty()) sharedA11y = false;

        for (Map<String, Object> row : scenarios) {
            out.append("  ").append(Boolean.TRUE.equals(row.get("ok")) ? "ok  " : "FAIL")
                    .append("  ").append(row.get("scenario"));
            if (row.get("why") != null) out.append("  — ").append(row.get("why"));
            out.append('\n');
            for (Map<String, Object> one : Maps.mapListOf(row.get("steps"))) {
                if (one.get("screenshot_after") == null) continue;
                out.append("        after ").append(one.get("matcher"))
                        .append("  ").append(one.get("screenshot_after")).append('\n');
            }
            if (!sharedA11y) {
                String line = a11yLine(Maps.mapListOf(row.get("a11y")));
                if (!line.isEmpty()) out.append("        a11y  ").append(line).append('\n');
            }
        }
        if (sharedA11y) out.append("        a11y  ").append(sharedLine).append('\n');
        for (Map<String, Object> row : Maps.mapListOf(visual.get("screenshots"))) {
            out.append("        ").append(row.get("path")).append('\n');
        }
    }

    private static void appendChangedAndTotals(StringBuilder out, Map<String, Object> report) {
        List<Object> changed = Maps.listOf(report.get("changed_files"));
        out.append('\n').append("changed  ").append(changed.size()).append(" source file(s)");
        if (report.get("diff_base_commit") != null) {
            out.append(" since ").append(clip(text(report.get("diff_base_commit")), 12));
        }
        out.append('\n');
        for (Object path : changed) out.append("  ").append(path).append('\n');
        List<Object> contract = Maps.listOf(report.get("contract_files"));
        if (!contract.isEmpty()) {
            out.append("         plus ").append(contract.size())
                    .append(" Overseer contract file(s), unchanged since the run snapshot\n");
        }
        Map<String, Object> totals = Maps.copyMapOrNull(report.get("totals"));
        if (totals != null) {
            out.append('\n').append("totals   ").append(totals.get("role_runs"))
                    .append(" vendor call(s), ")
                    .append(Maps.longOf(totals.get("fix_rounds"), 0L)).append(" fix round(s)");
            if (totals.get("cost_usd_reported_by_loop") instanceof Number spent) {
                out.append(", $").append(money(spent));
                if (totals.get("budget_max_cost_usd") instanceof Number limit && limit.doubleValue() > 0) {
                    out.append(" of $").append(money(limit)).append(" budget");
                }
            }
            out.append('\n');
        }
    }

    private static String a11yLine(List<Map<String, Object>> names) {
        StringBuilder line = new StringBuilder();
        int shown = 0;
        for (Map<String, Object> node : names) {
            if (shown > 0) line.append(" | ");
            line.append(a11yLabel(node));
            shown++;
            if (shown >= 8) break;
        }
        return line.toString();
    }

    private static String a11yLabel(Map<String, Object> node) {
        String role = text(node.get("role"));
        Object name = node.get("name");
        String label = name instanceof String named && !named.isBlank() ? named : "(no accessible name)";
        return Boolean.TRUE.equals(node.get("ignored")) ? role + ":" + label + " [unreachable]" : role + ":" + label;
    }

    private static String text(Object value) {
        return value == null ? "?" : String.valueOf(value);
    }

    private static String money(Object value) {
        return value instanceof Number number ? String.format(Locale.ROOT, "%.4f", number.doubleValue()) : "?";
    }

    private static String clip(String value, int width) {
        return value.length() <= width ? value : value.substring(0, width - 1) + "…";
    }
}
