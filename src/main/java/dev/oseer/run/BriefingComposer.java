package dev.oseer.run;

import dev.oseer.config.TaskSpec;
import dev.oseer.config.Workflow;
import dev.oseer.core.Maps;
import dev.oseer.json.Json;
import dev.oseer.ledger.Findings;

import java.util.List;
import java.util.Map;

/**
 * Composes Markdown briefing packages handed to repair implementers and re-reading reviewers.
 */
final class BriefingComposer {

    private final TaskSpec.ResolvedTask task;
    private final RunBudget budget;
    private final ReviewTracker reviews;

    BriefingComposer(TaskSpec.ResolvedTask task, RunBudget budget, ReviewTracker reviews) {
        this.task = task;
        this.budget = budget;
        this.reviews = reviews;
    }

    String repairPackage(Workflow.Stage stage, int attempt, String failure) {
        StringBuilder out = new StringBuilder();
        out.append("# The goal, unchanged\n\n").append(task.goal()).append("\n\n");
        if (!task.nonGoals().isEmpty()) {
            out.append("Explicitly not part of it:\n");
            for (String no : task.nonGoals()) out.append("- ").append(no).append('\n');
            out.append('\n');
        }

        Map<String, Object> last = reviews.lastFindingRound(stage.name());
        List<String> alreadyClosed = last == null ? List.of() : Maps.stringListOf(last.get("closed_ids"));
        if (!alreadyClosed.isEmpty()) {
            out.append("# Already closed by an earlier round — keep them closed\n\n");
            for (String id : alreadyClosed) out.append("- ").append(id).append('\n');
            out.append(Json.writePretty(last.get("finding_registry"))).append("\n");
            out.append("\nA repair that reopens one of these has not made progress; it has "
                    + "traded one finding for another.\n\n");
        }
        Map<String, Object> lastRepair = reviews.lastRepair();
        if (lastRepair != null) {
            out.append("# What the previous repair reported doing\n\n")
                    .append("- summary: ").append(lastRepair.get("summary")).append('\n');
            List<String> touched = Maps.stringListOf(lastRepair.get("files_changed"));
            if (!touched.isEmpty()) {
                out.append("- files it said it changed: ")
                        .append(String.join(", ", touched)).append('\n');
            }
            out.append("- the candidate ")
                    .append(Boolean.TRUE.equals(lastRepair.get("moved_candidate"))
                            ? "did change as a result" : "did not change at all")
                    .append("\n\n");
        }

        out.append(failure);

        out.append("\n# What you may not do\n\n")
                .append("- Files outside ").append(String.join(", ", task.scopePaths()))
                .append(" are outside this task's blast radius and a change to one fails the run.\n")
                .append("- The `.oseer` contract is hashed. Editing the task, the acceptance "
                        + "commands or the scenarios to make a check agree aborts the run.\n")
                .append("- Authority for this task: workspace_write=")
                .append(task.authority().workspaceWrite())
                .append(", network=").append(task.authority().network())
                .append(", land=").append(task.authority().land()).append(".\n");

        int remaining = budget.remaining();
        out.append("\n# What is left\n\n")
                .append("- This is fix round ").append(attempt).append(" of ")
                .append(task.maxFixAttempts()).append(".\n");
        if (remaining != Integer.MAX_VALUE) {
            out.append("- Vendor calls remaining after this one: ")
                    .append(Math.max(0, remaining - 1)).append(".\n");
        }
        out.append("- Nothing is landed by this loop; a person decides at the end.\n");
        return out.toString();
    }

    /**
     * What one subtask dispatch is told (#27): the whole goal for orientation, which step this
     * is, what earlier dispatches already did, and that the gates judge only at the end.
     */
    static String subtaskPackage(dev.oseer.config.TaskSpec.ResolvedTask task,
                                 List<dev.oseer.config.TaskSpec.Subtask> plan, int index) {
        dev.oseer.config.TaskSpec.Subtask current = plan.get(index);
        StringBuilder brief = new StringBuilder();
        brief.append("# Subtask ").append(index + 1).append(" of ").append(plan.size())
                .append(": ").append(current.id()).append("\n\n");
        brief.append("This dispatch implements only this step of the task goal:\n\n")
                .append(current.goal().strip()).append("\n\n");
        if (index > 0) {
            brief.append("Already done by earlier dispatches in this worktree (build on it, do not redo it):\n");
            for (int earlier = 0; earlier < index; earlier++) {
                brief.append("- ").append(plan.get(earlier).id()).append(": ")
                        .append(firstLine(plan.get(earlier).goal())).append('\n');
            }
            brief.append('\n');
        }
        if (index < plan.size() - 1) {
            brief.append("Later dispatches will do (leave them for later):\n");
            for (int later = index + 1; later < plan.size(); later++) {
                brief.append("- ").append(plan.get(later).id()).append(": ")
                        .append(firstLine(plan.get(later).goal())).append('\n');
            }
            brief.append('\n');
        }
        brief.append("The acceptance checks and reviewers judge the whole candidate after the last "
                + "subtask, so do not spend turns building your own end-to-end check of the full goal.\n");
        return brief.toString();
    }

    private static String firstLine(String text) {
        String line = text.strip().lines().findFirst().orElse("");
        return line.length() > 160 ? line.substring(0, 157) + "..." : line;
    }

    String reviewerPackage(Workflow.Stage stage) {
        if (task.reviewOnly()) return null;
        Map<String, Object> own = reviews.lastFindingRound(stage.name());
        Map<String, Object> last = own != null ? own : reviews.lastInheritedFindingRound(stage.name());
        if (last == null) return null;
        boolean firstReadingOfThisStage = own == null;
        Map<String, Object> lastRepair = reviews.lastRepair();
        List<Map<String, Object>> history = reviews.findingHistory();

        StringBuilder out = new StringBuilder();
        if (firstReadingOfThisStage) {
            out.append("# A previous stage has already read this candidate\n\n");
            out.append("This is your first reading of this task. Another reviewer already "
                    + "read this candidate");
            if (lastRepair != null) {
                out.append(" and an implementer has since been given what they filed");
            }
            out.append(". Their verdict is not yours — read the code. The registry below is "
                    + "so you can reuse ids, check closures, and not raise a closed "
                    + "requirement as a new one without new evidence.\n\n");
        } else {
            out.append("# You have already read this candidate\n\n");
            out.append("This is not a fresh review. You looked at this task on an earlier round "
                    + "and filed the findings below");
            if (lastRepair != null) {
                out.append("; an implementer has since been given them.\n\n");
            } else {
                out.append(". No repair has run since. This is a resumed run and the reading "
                        + "below was restored from the run before it; the candidate itself ")
                        .append(reviews.movedSince(last) ? "has changed since that reading."
                                : "**has not changed at all** since that reading.")
                        .append("\n\n");
            }
        }

        out.append("## Cumulative finding registry (including closed findings)\n\n")
                .append(Json.writePretty(Findings.registryOf(history))).append("\n\n")
                .append("Reuse IDs. Link renamed findings with supersedes. Reopening or a new "
                        + "P1 after a closure requires new evidence_refs; bare verdicts stop the run.\n\n");
        out.append(firstReadingOfThisStage
                ? "## What they filed\n\n" : "## What you filed last time\n\n");
        Object listed = firstReadingOfThisStage
                ? Findings.registryOf(history) : last.get("findings");
        if (listed instanceof List<?> rows && !rows.isEmpty()) {
            for (Object row : rows) {
                if (!(row instanceof Map<?, ?> finding)) continue;
                out.append("- `").append(finding.get("id")).append("` (")
                        .append(finding.get("severity")).append(", ")
                        .append(finding.get("category"));
                if (finding.get("status") instanceof String status && !status.isBlank()) {
                    out.append(", ").append(status);
                }
                out.append(") ").append(finding.get("path")).append(" — ")
                        .append(finding.get("message"));
                if (finding.get("recorded_at_stage") instanceof String filed
                        && !filed.isBlank()) {
                    out.append(" [stage ").append(filed).append(']');
                }
                out.append('\n');
            }
        } else {
            out.append("- (nothing)\n");
        }

        if (lastRepair != null) {
            out.append("\n## What the implementer says it did\n\n")
                    .append(lastRepair.get("summary")).append('\n');
            List<String> touched = Maps.stringListOf(lastRepair.get("files_changed"));
            if (!touched.isEmpty()) {
                out.append("\nFiles it reports changing: ")
                        .append(String.join(", ", touched)).append('\n');
            }
            out.append("\nThe candidate itself ")
                    .append(Boolean.TRUE.equals(lastRepair.get("moved_candidate"))
                            ? "did change since " + (firstReadingOfThisStage
                                    ? "the last reading." : "your last reading.")
                            : "**did not change at all** since "
                                    + (firstReadingOfThisStage
                                            ? "the last reading." : "your last reading."))
                    .append('\n');
        }

        if (firstReadingOfThisStage) {
            out.append("""

                    ## What is being asked of you now

                    Your verdict is independent of theirs. Two extra obligations come with
                    the registry: a finding they closed stays closed unless you have new
                    evidence, and a new P1 after a closure needs new evidence too. A
                    regression is a new finding, not a footnote.

                    Reuse the finding ids above for the same defect, so the run can tell a
                    surviving objection from a fresh one. Give a new id only to something
                    genuinely new.

                    Do not lower a severity to let the run pass, and do not drop a P1 you
                    filed to let it pass either. If a P1 was wrong, say it was wrong and why;
                    a P1 that quietly becomes a P2, or vanishes, on a candidate that did not
                    change is refused by the controller, not believed.
                    """);
        } else {
            out.append("""

                    ## What is being asked of you now

                    Two questions, in this order. Is each finding above actually closed, judged
                    against the code rather than against the implementer's account of it? And did
                    the repair break something that was working — a regression is a new finding,
                    not a footnote.

                    Reuse the finding ids above for anything still open, so the run can tell a
                    surviving objection from a fresh one. Give a new id only to something genuinely
                    new.

                    Do not lower a severity to let the run pass, and do not drop a P1 you
                    filed to let it pass either. If a P1 was wrong, say it was wrong and why;
                    a P1 that quietly becomes a P2, or vanishes, on a candidate that did not
                    change is refused by the controller, not believed.

                    You do not have to repeat the whole investigation to answer those two
                    questions. You do have to repeat it if the scope, the acceptance commands or
                    the contract have changed since your last reading, or if your earlier verdict
                    rested on an observation that can go stale — a live page, a deployment, a
                    network call. Say which of those applies in your summary.
                    """);
        }
        return out.toString();
    }
}
