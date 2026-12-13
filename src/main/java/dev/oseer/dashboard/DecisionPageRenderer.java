package dev.oseer.dashboard;

import dev.oseer.approval.ApprovalStore;
import dev.oseer.approval.HumanDecision;
import dev.oseer.config.RepoPath;
import dev.oseer.config.TaskSpec;
import dev.oseer.core.OseerLog;
import dev.oseer.git.GitRepository;
import dev.oseer.json.Json;
import dev.oseer.ledger.Findings;
import dev.oseer.process.ProcessRunner;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Pure HTML template rendering and evidence assembly for {@link DecisionPage}.
 */
final class DecisionPageRenderer {

    private static final OseerLog LOG = OseerLog.of(DecisionPageRenderer.class);

    private DecisionPageRenderer() {}

    static String render(Path root, String runId, BrowserEvidence browserEvidence, boolean hasPreviewer,
                         Map<String, Object> result, String notice) {
        HumanDecision decision = null;
        try {
            decision = new ApprovalStore(root).read(runId);
        } catch (Exception unreadable) {
            LOG.debug("Decision record unreadable for " + runId, unreadable);
        }
        Map<String, Object> summary = readSummary(root, runId);
        StringBuilder html = new StringBuilder();
        boolean pending = decision != null && decision.state() == HumanDecision.State.PENDING;
        html.append("<h1>").append(pending ? "{{t:decision.your_decision_is_needed}}" : "{{t:dash.decision}}")
                .append("</h1>");
        html.append("<p class=muted>run <code>").append(escape(runId)).append("</code>");
        Object taskId = summary.get("task_id");
        if (taskId != null) {
            html.append(" {{t:decision.task}} <code>").append(escape(String.valueOf(taskId))).append("</code>");
        }
        html.append("</p>");

        if (notice != null) html.append("<div class=note>").append(escape(notice)).append("</div>");
        appendDecisionResult(html, result);

        Object reason = decision != null && decision.reason() != null ? decision.reason() : summary.get("reason");
        Object why = summary.get("decision_reason");
        html.append("<h2>{{t:decision.run_outcome}}</h2><p><b>")
                .append(escape(outcomeLine(String.valueOf(reason)))).append("</b>");
        if (why != null && !String.valueOf(why).equals(String.valueOf(reason))) {
            html.append("<br><span class=muted>").append(escape(String.valueOf(why))).append("</span>");
        }
        html.append("</p>");

        html.append(findings(summary));
        html.append(stages(summary));

        BrowserEvidence.Sections evidence = browserEvidence.sections();
        html.append(evidence.checks());

        if (hasPreviewer && pending) {
            html.append("<h2>{{t:decision.verify_manually}}</h2><form method=post action=try>")
                    .append("<button>{{t:decision.open_candidate_in_orca_browser}}<small>{{t:decision.will_start_it_with_the}} "
                            + "{{t:decision.as_the_check_and_open}} "
                            + "{{t:decision.with_this_page}}</small></button></form>");
        }

        appendModelCheckFailure(html, summary);
        appendDecisionControls(html, decision, pending, gapIds(summary),
                pending ? DecisionAdvice.recommend(decision, summary) : null);

        String goalText = goal(root, summary);
        if (goalText != null) html.append(goalSection(goalText, operatorGoal(root, summary, goalText)));

        List<String> changed = changedFiles(root, summary);
        if (!changed.isEmpty()) {
            html.append("<h2>{{t:decision.changed_files}}</h2><ul>");
            for (String file : changed) html.append("<li><code>").append(escape(file)).append("</code></li>");
            html.append("</ul>");
        }

        html.append(evidence.screenshots());
        return page("{{t:decision.overseer_decision}}", html.toString());
    }

    private static void appendDecisionResult(StringBuilder html, Map<String, Object> result) {
        if (result == null) return;
        if (Boolean.TRUE.equals(result.get("ok"))) {
            Object recorded = result.get("decision") instanceof Map<?, ?> map ? map.get("decision") : null;
            Object note = result.get("decision") instanceof Map<?, ?> map ? map.get("note") : null;
            html.append("<div class=ok>{{t:decision.recorded}} <b>").append(escape(String.valueOf(recorded)))
                    .append("</b>{{t:decision.nothing_merged}}").append(". ")
                    .append(escape(afterDecision(String.valueOf(recorded),
                            note != null && !String.valueOf(note).isBlank())))
                    .append("</div>");
        } else {
            html.append("<div class=bad>{{t:decision.not_recorded}} <b>")
                    .append(escape(String.valueOf(result.get("code"))))
                    .append("</b> — ").append(escape(String.valueOf(result.get("message")))).append("</div>");
        }
    }

    private static void appendModelCheckFailure(StringBuilder html, Map<String, Object> summary) {
        if (!(summary.get("model_check") instanceof Map<?, ?> checked) || Boolean.TRUE.equals(checked.get("ok"))) {
            return;
        }
        html.append("<h2>{{t:decision.pre_run_check_stopped}}</h2><p><code>")
                .append(escape(String.valueOf(checked.get("code")))).append("</code></p>");
        html.append("<p>").append("check_strict_cost_unproven".equals(checked.get("code"))
                ? "{{t:decision.budget_reservations_for_diagnostic_requests}}"
                : "{{t:decision.restore_cli_sign_in_or}}")
                .append(" {{t:decision.no_new_execution_calls_were}}</p>");
        if (checked.get("results") instanceof List<?> rows) {
            for (Object row : rows) {
                if (row instanceof Map<?, ?> item && !Boolean.TRUE.equals(item.get("ok"))) {
                    html.append("<p class=bad>").append(escape(String.valueOf(item.get("profile"))))
                            .append(" · ").append(escape(String.valueOf(item.get("code")))).append("</p>");
                }
            }
        }
    }

    /**
     * The options a person is offered, everywhere a decision is shown (decision page, dashboard
     * cards, Advanced Launch): "Accept gap" only while a contract_gap is open, since with none it
     * could only be refused.
     */
    static List<Object> offeredOptions(List<?> options, Map<String, Object> summary) {
        List<Object> offered = new java.util.ArrayList<>(options == null ? List.of() : options);
        if (offered.contains("waive") && gapIds(summary == null ? Map.of() : summary).isEmpty()) offered.remove("waive");
        return offered;
    }

    /** Ids of the open contract-gap findings: the only ones "Accept gap" can clear. */
    static List<String> gapIds(Map<String, Object> summary) {
        List<String> ids = new java.util.ArrayList<>();
        for (Map<String, Object> finding : Findings.openByStage(summary)) {
            if ("contract_gap".equals(finding.get("category")) && finding.get("id") instanceof String id
                    && !id.isBlank() && !ids.contains(id)) ids.add(id);
        }
        return ids;
    }

    private static void appendDecisionControls(StringBuilder html, HumanDecision decision, boolean pending,
                                               List<String> gaps, DecisionAdvice advice) {
        if (pending) {
            html.append("<h2>{{t:decision.your_decision}}</h2>");
            if (advice != null && !advice.option().isEmpty()) {
                html.append("<div class=note><b>{{t:dash.coordinator_recommends}} ").append(escape(label(advice.option())))
                        .append("</b> — ").append(escape(advice.reason()));
                if (!advice.sure()) html.append(" {{t:dash.coordinator_unsure}}");
                html.append("</div>");
            }
            html.append("<form method=post action=decide>")
                    .append("<input type=hidden name=expected value='")
                    .append(escape(decision.updatedAt().toString())).append("'>")
                    .append("<label>")
                    .append(decision.options().contains("reject")
                            ? "{{t:decision.note_for_reject_what_to}}"
                            : "{{t:decision.note_optional}}")
                    .append("<textarea name=note rows=3>")
                    .append(advice != null && advice.sure() && !advice.note().isEmpty() ? escape(advice.note()) : "")
                    .append("</textarea></label>");
            // "Accept gap" clears only a contract_gap finding; with none open it could only fail.
            boolean waivable = decision.options().contains("waive") && !gaps.isEmpty();
            if (waivable) {
                // One open gap is the one to accept: the person should not have to copy its id.
                html.append("<label>{{t:decision.finding_id_for_accept_gap}}<input name=finding autocomplete=off");
                if (gaps.size() == 1) html.append(" value='").append(escape(gaps.get(0))).append("'");
                if (gaps.size() > 1) html.append(" list=gap-ids");
                html.append("></label>");
                if (gaps.size() > 1) {
                    html.append("<datalist id=gap-ids>");
                    for (String id : gaps) html.append("<option value='").append(escape(id)).append("'>");
                    html.append("</datalist>");
                }
            }
            html.append("<div class=buttons>");
            for (String option : decision.options()) {
                if ("waive".equals(option) && !waivable) continue;
                html.append("<button name=choice value='").append(escape(option)).append("' class='")
                        .append((advice != null ? option.equals(advice.option()) : "accept".equals(option)) ? "primary" : "").append("'>")
                        .append(escape(label(option))).append("<small>").append(escape(hint(option)))
                        .append("</small></button>");
            }
            html.append("</div></form>");
        } else if (decision != null) {
            html.append("<h2>{{t:decision.decision_recorded}}</h2><p><b>")
                    .append(escape(String.valueOf(decision.decision())))
                    .append("</b> · ").append(escape(String.valueOf(decision.actor()))).append(" · ")
                    .append(escape(String.valueOf(decision.updatedAt()))).append("</p>");
        } else {
            html.append("<p class=bad>{{t:decision.this_run_has_no_pending}}</p>");
        }
    }

    static String findings(Map<String, Object> summary) {
        List<Map<String, Object>> open = Findings.openByStage(summary);
        if (open.isEmpty()) return "";
        StringBuilder html = new StringBuilder("<h2>{{t:decision.reviewer_findings}}").append(open.size())
                .append(")</h2><div class=note>{{t:decision.checks_passed_but_reviewers_left}} "
                        + "{{t:decision.that_did_not_stop_the}} "
                        + "{{t:decision.reject_with_a_note_sends}}</div>");
        for (Map<String, Object> finding : open) {
            html.append("<div class=finding><div><span class=sev>")
                    .append(escape(String.valueOf(finding.get("severity"))))
                    .append("</span> ").append(escape(category(finding.get("category")))).append(" · ")
                    .append(escape(String.valueOf(finding.get("_stage"))));
            if (finding.get("id") instanceof String id && !id.isBlank()) {
                html.append(" · <code>").append(escape(id)).append("</code>");
            }
            if (Boolean.TRUE.equals(finding.get("unverified"))) {
                html.append(" · <span class=sev>{{t:decision.unverified}}</span>");
            }
            html.append("</div><p>").append(escape(String.valueOf(finding.get("message")))).append("</p>");
            if (finding.get("verification_detail") instanceof String detail && !detail.isBlank()) {
                html.append("<p class=muted>").append(escape(detail)).append("</p>");
            }
            for (String[] field : List.of(
                    new String[] {"expected", "{{t:decision.expected}}"},
                    new String[] {"actual", "{{t:decision.actual}}"},
                    new String[] {"suggestion", "{{t:decision.suggestion}}"})) {
                Object value = finding.get(field[0]);
                if (value instanceof String text && !text.isBlank()) {
                    html.append("<p class=muted><b>").append(field[1]).append(":</b> ")
                            .append(escape(text)).append("</p>");
                }
            }
            html.append("</div>");
        }
        return html.toString();
    }

    static String stages(Map<String, Object> summary) {
        if (!(summary.get("steps") instanceof List<?> steps) || steps.isEmpty()) return "";
        StringBuilder rows = new StringBuilder("<h2>{{t:decision.stages}}</h2><table><tr>"
                + "<th>{{t:decision.stage}}</th><th>{{t:decision.who}}</th><th>{{t:decision.result}}</th></tr>");
        for (Object item : steps) {
            if (!(item instanceof Map<?, ?> step)) continue;
            Object stage = step.get("stage") != null ? step.get("stage") : step.get("step");
            String stageText = String.valueOf(stage);
            if (step.get("subtask_index") instanceof Number idx && step.get("subtasks_total") instanceof Number total
                    && total.longValue() > 1) {
                stageText += " (" + idx.longValue() + "/" + total.longValue() + ")";
            }
            String who = step.get("profile") == null ? "—"
                    : step.get("profile") + (step.get("vendor") == null ? "" : " · " + step.get("vendor"));
            long blockers = step.get("blocking_findings") instanceof Number count ? count.longValue() : 0;
            boolean failedVerdict = "fail".equals(step.get("verdict"));
            String outcome = blockers > 0 || failedVerdict ? "{{t:decision.failed}}"
                    : Boolean.TRUE.equals(step.get("ok")) ? "ok"
                    : Boolean.FALSE.equals(step.get("ok")) ? "{{t:decision.failed}}" : "—";
            if (step.get("code") != null && !"ok".equals(step.get("code")) && blockers == 0 && !failedVerdict) {
                outcome += " · " + step.get("code");
            }
            if (step.get("reused_from") != null) outcome += " {{t:decision.taken_from}} " + step.get("reused_from");
            if (blockers > 0) outcome += " {{t:decision.blocking_findings}} " + blockers;
            rows.append("<tr><td>").append(escape(stageText)).append("</td><td>")
                    .append(escape(who)).append("</td><td>").append(escape(outcome)).append("</td></tr>");
        }
        return rows.append("</table>").toString();
    }

    static String goalSection(String goal, String operatorGoal) {
        String whole = goal.strip();
        String own;
        String added;
        String said = operatorGoal == null ? "" : operatorGoal.strip();
        if (startsWithGoal(whole, said)) {
            own = said;
            added = whole.substring(own.length()).strip();
        } else {
            String[] split = whole.split("\\R\\s*\\R", 2);
            own = split[0].strip();
            added = split.length > 1 ? split[1].strip() : "";
        }
        StringBuilder html = new StringBuilder("<h2>{{t:decision.goal}}</h2><p>").append(lines(own)).append("</p>");
        if (added.isEmpty()) return html.toString();
        List<String> paragraphs = new ArrayList<>();
        for (String paragraph : added.split("\\R\\s*\\R")) {
            if (!paragraph.isBlank()) paragraphs.add(paragraph.strip());
        }
        boolean deliverable = paragraphs.stream().anyMatch(paragraph -> paragraph.startsWith("Deliverable:"));
        html.append("<details><summary>")
                .append(deliverable
                        ? "{{t:decision.goal_details_and_expected_outcome}}"
                        : "{{t:decision.more_about_the_goal}}")
                .append("</summary>");
        for (String paragraph : paragraphs) {
            if (paragraph.startsWith("Deliverable:")) {
                html.append("<p><b>{{t:decision.result_2}}</b> ")
                        .append(lines(paragraph.substring("Deliverable:".length()).strip())).append("</p>");
            } else {
                html.append(clauses(paragraph));
            }
        }
        return html.append("</details>").toString();
    }

    static String outcomeLine(String reason) {
        if (reason == null) return "";
        String prefix = "every stage that ran passed";
        if (!reason.startsWith(prefix)) return reason;
        return "{{t:decision.all_stages_that_ran_passed}}" + reason.substring(prefix.length())
                .replace("project baseline reused from ", "{{t:decision.project_baseline_check_taken_from}} ")
                .replace(" were not re-run: they passed this exact tree on run ",
                        " {{t:decision.were_not_rerun_they_already}} ")
                .replace(" and neither the source nor the contract has changed since",
                        "{{t:decision.source_files_and_contract_have}}")
                .replace(". WARNING: ", "{{t:decision.warning}} ")
                .replace(" last judged an earlier tree; code changed after that and was not judged again",
                        " {{t:decision.last_reviewed_an_earlier_tree}}")
                .replace(". Review assurance: ", "{{t:decision.review_independence}} ")
                .replace(". The declared workflow did not finish: ", "{{t:decision.declared_workflow_is_incomplete}} ")
                .replace(" never completed", " {{t:decision.never_completed}}");
    }

    static String label(String option) {
        return switch (option) {
            case "accept" -> "{{t:decision.accept}}";
            case "reject" -> "{{t:decision.reject}}";
            case "retry" -> "{{t:decision.retry}}";
            case "abort" -> "{{t:decision.stop}}";
            case "advance" -> "{{t:decision.continue}}";
            case "waive" -> "{{t:decision.accept_gap}}";
            case "switch" -> "{{t:decision.switch_vendor}}";
            case "apply" -> "{{t:decision.apply_change}}";
            case "replan" -> "{{t:decision.replan}}";
            case "proceed" -> "{{t:decision.continue_with_this_plan}}";
            case "advance-to-gates" -> "{{t:decision.advance_to_gates}}";
            default -> option;
        };
    }

    static String hint(String option) {
        return switch (option) {
            case "accept" -> "{{t:decision.candidate_accepted_nothing_is_merged}}";
            case "reject" -> "{{t:decision.with_a_note_return_to}}";
            case "retry" -> "{{t:decision.run_again_verdicts_for_the}}";
            case "abort" -> "{{t:decision.close_the_task_without_continuing}}";
            case "advance" -> "{{t:decision.cause_resolved_start_the_next}}";
            case "advance-to-gates" -> "{{t:decision.advance_to_gates_hint}}";
            case "waive" -> "{{t:decision.clear_a_stop_where_only}}";
            case "switch" -> "{{t:decision.switch_to_the_suggested_vendor}}";
            case "apply" -> "{{t:decision.apply_the_suggested_contract_change}}";
            case "replan" -> "{{t:decision.rerun_the_planner_writers_do}}";
            case "proceed" -> "{{t:decision.accept_this_contract_despite_the}}";
            default -> "";
        };
    }

    static String escape(String text) {
        if (text == null) return "";
        StringBuilder out = new StringBuilder(text.length());
        for (char c : text.toCharArray()) {
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&#39;");
                default -> out.append(c);
            }
        }
        return out.toString();
    }

    static String page(String title, String body) {
        return "<!doctype html><html lang={{t:meta.html_lang}}><meta charset=utf-8>"
                + "<meta name=viewport content='width=device-width,initial-scale=1'><title>" + escape(title) + "</title>"
                + "<style>:root{color-scheme:dark;font:15px/1.5 system-ui;background:#11171d;color:#e5edf4}"
                + "body{max-width:1100px;margin:28px auto;padding:0 20px}h1{font-size:28px;margin:0 0 4px}"
                + "h2{font-size:18px;margin:26px 0 8px}.muted{color:#9caebd}code{font-size:13px}"
                + "table{border-collapse:collapse;width:100%}th,td{text-align:left;padding:8px 10px;border-bottom:1px solid #263541}"
                + "th{color:#9fb4c6;font-weight:500}.shots{display:flex;flex-wrap:wrap;gap:14px}"
                + "figure{margin:0;max-width:440px}img{max-width:100%;border:1px solid #30404d;border-radius:8px;background:#fff}"
                + "details{margin:8px 0}summary{cursor:pointer;color:#9fb4c6}details>:not(summary){color:#c9d6e2}"
                + "ol{padding-left:24px}li{margin:4px 0}a{color:#8cc4ff}.pass{color:#8fdcb4}"
                + "figcaption{color:#9caebd;font-size:12px}textarea,input[name=finding]{width:100%;background:#19232c;color:inherit;"
                + "border:1px solid #405363;border-radius:6px;padding:8px;margin-top:6px}label{display:block}"
                + ".buttons{display:flex;flex-wrap:wrap;gap:10px;margin-top:14px}button{background:#233240;color:#e5edf4;"
                + "border:1px solid #405363;border-radius:8px;padding:10px 16px;font:inherit;cursor:pointer;text-align:left}"
                + "button small{display:block;color:#9caebd;font-size:12px}button.primary{background:#1d5c43;border-color:#2f8a64}"
                + ".note{background:#1f2e3d;border:1px solid #3d6a91;border-radius:8px;padding:10px 14px;margin:14px 0}"
                + ".bad-inline{color:#ffae94}.finding{border:1px solid #5a4a2a;background:#2a2518;border-radius:8px;padding:8px 14px;margin:10px 0}"
                + ".finding p{margin:6px 0}.sev{background:#6b4f1d;color:#ffd79a;border-radius:4px;padding:1px 6px;font-weight:600}"
                + ".ok{background:#1b3a2e;border:1px solid #2f8a64;border-radius:8px;padding:10px 14px;margin:14px 0}"
                + ".bad{background:#3d2320;border:1px solid #a4574a;border-radius:8px;padding:10px 14px;margin:14px 0}"
                + "</style>" + body + "</html>";
    }

    private static Map<String, Object> readSummary(Path root, String runId) {
        Path file = root.resolve(".oseer/runs").resolve(runId).resolve("task-run.json");
        try {
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) <= 4L * 1024 * 1024) {
                return Json.parseObject(Files.readString(file));
            }
        } catch (Exception unreadable) {
            LOG.debug("Run summary unreadable for decision page " + runId, unreadable);
        }
        return Map.of();
    }

    private static String goal(Path root, Map<String, Object> summary) {
        if (!(summary.get("task_id") instanceof String id) || !RepoPath.isSlug(id)) return null;
        Path file = root.resolve(".oseer/tasks").resolve(id + ".yaml");
        try {
            return TaskSpec.parse(Files.readString(file), file.toString()).goal();
        } catch (Exception unreadable) {
            LOG.debug("Task spec unreadable for decision page task " + id, unreadable);
            return null;
        }
    }

    private static String operatorGoal(Path root, Map<String, Object> summary, String goal) {
        if (!(summary.get("chain") instanceof Map<?, ?> chain) || !(chain.get("runs") instanceof List<?> runs)) {
            return null;
        }
        for (int index = runs.size() - 1; index >= 0; index--) {
            Object run = runs.get(index);
            try {
                Path file = DecisionPage.runFile(root, String.valueOf(run), "artifacts").resolve("planner.json");
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 1024 * 1024) continue;
                if (Json.parseObject(Files.readString(file)).get("operator_goal") instanceof String said
                        && startsWithGoal(goal.strip(), said.strip())) {
                    return said;
                }
            } catch (Exception unreadable) {
                LOG.debug("Ignoring unreadable planner artifact for run " + run, unreadable);
            }
        }
        return null;
    }

    private static List<String> changedFiles(Path root, Map<String, Object> summary) {
        if (!(summary.get("diff_base_commit") instanceof String base)) return List.of();
        try {
            Set<String> sorted = new TreeSet<>();
            for (String path : new GitRepository(root, new ProcessRunner()).changedPaths(base)) {
                if (!path.startsWith(".oseer/")) sorted.add(path);
            }
            return new ArrayList<>(sorted).subList(0, Math.min(sorted.size(), 50));
        } catch (Exception unreadable) {
            LOG.debug("Unable to compute changed files for decision page", unreadable);
            return List.of();
        }
    }

    private static String category(Object category) {
        return switch (String.valueOf(category)) {
            case "product_defect" -> "{{t:decision.product_defect}}";
            case "contract_gap" -> "{{t:decision.gap_in_task_acceptance_criteria}}";
            case "evidence_gap" -> "{{t:decision.insufficient_evidence}}";
            default -> String.valueOf(category);
        };
    }

    private static String afterDecision(String choice, boolean withNote) {
        if ("reject".equals(choice) && withNote) {
            return "{{t:decision.overseer_returns_work_to_the}}";
        }
        return switch (choice) {
            case "retry", "advance", "switch", "apply", "replan", "proceed", "advance-to-gates" ->
                    "{{t:decision.overseer_continues_the_loop_progress}}";
            case "accept" -> "{{t:decision.next_check_the_diff_and}} `oseer land`.";
            case "waive" -> "{{t:decision.contract_gap_accepted_nothing_has}}";
            default -> "{{t:decision.you_can_close_this_tab}}";
        };
    }

    private static boolean startsWithGoal(String whole, String said) {
        return !said.isEmpty() && whole.startsWith(said)
                && (whole.length() == said.length() || Character.isWhitespace(whole.charAt(said.length())));
    }

    private static String clauses(String text) {
        List<int[]> marks = new ArrayList<>();
        int from = 0;
        for (int number = 1; number < 100; number++) {
            String marker = "(" + number + ")";
            int at = text.indexOf(marker, from);
            while (at >= 0 && !standsAlone(text, at, marker.length())) at = text.indexOf(marker, at + 1);
            if (at < 0) break;
            marks.add(new int[] {at, at + marker.length()});
            from = at + marker.length();
        }
        if (marks.size() < 2) return "<p>" + lines(text) + "</p>";
        StringBuilder html = new StringBuilder();
        String lead = text.substring(0, marks.get(0)[0]).strip();
        if (!lead.isEmpty()) html.append("<p>").append(lines(lead)).append("</p>");
        html.append("<ol>");
        for (int index = 0; index < marks.size(); index++) {
            int end = index + 1 < marks.size() ? marks.get(index + 1)[0] : text.length();
            String clause = text.substring(marks.get(index)[1], end).strip();
            int colon = clause.indexOf(": ");
            if (colon > 0 && colon <= 40 && clause.substring(0, colon).indexOf('.') < 0) {
                html.append("<li><b>").append(escape(clause.substring(0, colon))).append("</b>: ")
                        .append(lines(clause.substring(colon + 2))).append("</li>");
            } else {
                html.append("<li>").append(lines(clause)).append("</li>");
            }
        }
        return html.append("</ol>").toString();
    }

    private static boolean standsAlone(String text, int at, int length) {
        return (at == 0 || Character.isWhitespace(text.charAt(at - 1)))
                && (at + length == text.length() || Character.isWhitespace(text.charAt(at + length)));
    }

    private static String lines(String text) {
        return escape(text).replaceAll("\\R", "<br>");
    }
}
