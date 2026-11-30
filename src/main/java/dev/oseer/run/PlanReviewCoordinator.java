package dev.oseer.run;

import dev.oseer.config.TaskDraft;
import dev.oseer.config.UserConfig;
import dev.oseer.core.Maps;
import dev.oseer.core.OseerLog;
import dev.oseer.json.Json;
import dev.oseer.role.RoleResolver;
import dev.oseer.role.RoleRunner;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Accounting, artifact loading, blocking-finding extraction, and plan-review summary helpers
 * shared across {@link Preparation}.
 */
final class PlanReviewCoordinator {

    private static final OseerLog LOG = OseerLog.of(PlanReviewCoordinator.class);

    private PlanReviewCoordinator() {}

    static String writableJudge(RoleRunner roles, UserConfig user, String stage, String role) {
        if (user == null || user.policy() == null || !user.policy().roles().containsKey(role)) return null;
        Map<String, String> refused = roles.explainFill(user, stage, role, RoleResolver.Writers.NONE, 0);
        if (refused == null) return null;
        List<String> writable = refused.entrySet().stream()
                .filter(entry -> RoleResolver.JUDGE_NOT_READ_ONLY.equals(entry.getValue()))
                .map(Map.Entry::getKey).toList();
        if (writable.isEmpty()) return null;
        return "stage '" + stage + "' judges as role '" + role + "', and profile"
                + (writable.size() == 1 ? " '" + writable.get(0) + "' declares" : "s " + writable + " declare")
                + " read_only: false. A judge that may write can change what it judges, and "
                + "whether its vendor is independent of the writer would go unchecked. Set "
                + "read_only: true in the profile and verify it again, or give the role a "
                + "read-only profile. Nothing was dispatched. Every candidate refused: " + refused;
    }

    static Map<String, Object> callStep(String role, int attempt, RoleRunner.Outcome outcome) {
        Map<String, Object> step = new LinkedHashMap<>();
        step.put("step", role);
        step.put("attempt", (long) attempt);
        step.put("ok", outcome.ok());
        step.put("code", outcome.code());
        if (outcome.profile() != null) step.put("profile", outcome.profile());
        if (outcome.vendor() != null) step.put("vendor", outcome.vendor());
        if (outcome.report() != null) step.put("report", outcome.report().toString());
        if (outcome.details() != null) {
            if (outcome.details().get("cost_usd") != null) step.put("cost_usd", outcome.details().get("cost_usd"));
            if (outcome.details().get("vendor_attempts") != null) {
                step.put("vendor_attempts", outcome.details().get("vendor_attempts"));
            }
        }
        return step;
    }

    static Map<String, Object> planReview(List<Map<String, Object>> rounds) {
        if (rounds == null || rounds.isEmpty()) return null;
        Map<String, Object> review = new LinkedHashMap<>();
        Map<String, Object> last = rounds.get(rounds.size() - 1);
        review.put("verdict", last.get("verdict"));
        review.put("rounds", (long) rounds.size());
        review.put("blocking_findings", last.get("blocking_findings"));
        review.put("history", List.copyOf(rounds));
        return review;
    }

    static List<Map<String, Object>> blockingFindings(Map<String, Object> verdict) {
        List<Map<String, Object>> blocking = new ArrayList<>();
        for (Map<String, Object> finding : Maps.mapListOf(verdict.get("findings"))) {
            if ("P1".equals(finding.get("severity"))) blocking.add(finding);
        }
        return blocking;
    }

    static String reviewMessage(List<Map<String, Object>> blocking, TaskDraft.Written written) {
        StringBuilder message = new StringBuilder("the plan reviewer still objects to the compiled "
                + "contract at " + written.file() + " after the planner's one redraft"
                + (written.existed() ? "; operator blocks from the pre-existing contract were kept" : "")
                + "; no writer was dispatched. Blocking findings:");
        for (Map<String, Object> finding : blocking) {
            message.append(" [").append(finding.get("category") == null ? "other" : finding.get("category"))
                    .append("] ").append(finding.get("message"));
            if (finding.get("suggestion") != null) {
                message.append(" (suggestion: ").append(finding.get("suggestion")).append(')');
            }
            message.append(';');
        }
        return message.toString();
    }

    static Preparation.Spend account(RoleRunner.Outcome outcome) {
        int runs = 0;
        double cost = 0;
        int unpriced = 0;
        long tokens = 0;
        int unmetered = 0;
        Object attempts = outcome.details() == null ? null : outcome.details().get("vendor_attempts");
        if (attempts instanceof List<?> list && !list.isEmpty()) {
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> map)) continue;
                if (Boolean.FALSE.equals(map.get("budget_charged"))) continue;
                runs++;
                Object usd = map.get("cost_usd");
                if (usd instanceof Number number) cost += number.doubleValue();
                else unpriced++;
                // As RunBudget.settleAttempt counts them, so a ceiling reads the same total.
                Long reported = RoleRunner.attemptTokens(map.get("tokens"));
                if (reported != null) tokens += Math.max(0, reported);
                else if (!(usd instanceof Number)) unmetered++;
            }
        } else if (outcome.details() != null) {
            if (Boolean.FALSE.equals(outcome.details().get("budget_charged"))) {
                return new Preparation.Spend(0, 0, 0);
            }
            runs = 1;
            Object usd = outcome.details().get("cost_usd");
            if (usd instanceof Number number) cost += number.doubleValue();
            else unpriced++;
            Long reported = RoleRunner.attemptTokens(outcome.details().get("tokens"));
            if (reported != null) tokens += Math.max(0, reported);
            else if (!(usd instanceof Number)) unmetered++;
        } else if (outcome.profile() != null) {
            runs = 1;
            unpriced = 1;
            unmetered = 1;
        }
        return new Preparation.Spend(runs, cost, unpriced, tokens, unmetered);
    }

    static Map<String, Object> artifactOf(RoleRunner.Outcome outcome, String role) {
        if (outcome.details() != null && outcome.details().get("artifact") instanceof Map<?, ?> map) {
            return Maps.copyMap(map);
        }
        Path report = outcome.report();
        if (report == null) return null;
        Path file = report.getParent().resolve("artifacts").resolve(role + ".json");
        try {
            if (Files.isRegularFile(file)) {
                return Json.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            }
        } catch (Exception unreadable) {
            LOG.debug("Ignoring unreadable preparation artifact " + file, unreadable);
        }
        return null;
    }
}
