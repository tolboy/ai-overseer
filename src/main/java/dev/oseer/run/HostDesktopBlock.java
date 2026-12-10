package dev.oseer.run;

import dev.oseer.approval.HumanDecision;
import dev.oseer.role.RoleRunner;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * A writer that stopped itself as blocked when the only thing it could not get past was a
 * test that needs the host's desktop: a screen capture (BitBlt, CopyFromScreen, a Robot
 * screenshot), a Win32 handle the sandbox does not hand out (error 6, invalid handle), or
 * a display that is not there. The sandbox it writes in has no interactive desktop; the
 * baseline gate ran the same suite on the host and passed. That is an environment stop,
 * not a verdict on the work, and another writer call would hit the same wall.
 *
 * <p>Deliberately narrow. The cause has to be the environment (a capture API, a Win32
 * handle, a missing display or desktop session), not the name of a screenshot test.
 * At least one clause must name both that cause and a failure, and every clause that
 * names a failure — including one recorded in {@code commands_run} — must also name
 * that cause. The baseline gate must have passed, and the tree must hold a change. A
 * green reused baseline counts: that receipt is a checksum-verified host run on the
 * same fingerprint and contract, the same proof as running the suite again. Anything
 * else, including an account that was truncated before it was stored, stays a writer
 * failure and is handled as before.</p>
 */
final class HostDesktopBlock {
    private HostDesktopBlock() {}

    static final String REASON = HumanDecision.WRITER_BLOCKED_BY_HOST_DESKTOP;

    /**
     * A positive environmental diagnostic. The API name alone (BitBlt, CopyFromScreen) is not
     * one: an assertion mismatch that mentions the API is still a failure of the work.
     */
    private static final Pattern POSITIVE = Pattern.compile(
            "win32 error 6\\b|\\berror[ _]?(code )?6\\b|invalid[ _]handle|error_invalid_handle"
                    + "|headless|no display|cannot open display|display (is )?not set"
                    + "|no desktop|desktop unavailable|interactive desktop"
                    + "|screen[ -]?capture[^\\n.]{0,48}(unavailable|not supported|unsupported)",
            Pattern.CASE_INSENSITIVE);

    /** A code defect vetoes the account even when the same clause names a desktop token. */
    private static final Pattern CODE_DEFECT = Pattern.compile(
            "\\bassertion\\b|\\bmismatch\\b|\\bcompile|\\bpanic\\b|syntax error|not implemented",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern FAILURE = Pattern.compile(
            "fail|error|exception|cannot|can't|can not|could not|couldn't|unable|broken"
                    + "|does not pass|doesn't pass|\\bblocked\\b|\\baborted\\b|timed out|timeout"
                    + "|\\bcrash|\\bincomplete\\b|\\bunfinished\\b|\\bmissing\\b|\\bcompile"
                    + "|\\bunresolved\\b|\\bmismatch\\b|not implemented",
            Pattern.CASE_INSENSITIVE);

    /** A non-zero exit the prose words above do not name. {@code exit 0} and {@code rc=0} are not. */
    private static final Pattern COMMAND_FAILURE = Pattern.compile(
            "\\bexit(?:ed)?(?:\\s+(?:code|status|with))?\\s*[:=]?\\s*(?:-\\d+|[1-9]\\d*)\\b"
                    + "|\\brc\\s*[:=]\\s*(?:-\\d+|[1-9]\\d*)\\b"
                    + "|\\bnon-?zero\\b|\\bpanic\\b|\\bassertion\\b",
            Pattern.CASE_INSENSITIVE);

    /** Commas and the words and/but start a new claim, so one sentence can carry two failures. */
    private static final Pattern CLAUSE = Pattern.compile(
            "\\s*,\\s*|\\s+\\band\\b\\s+|\\s+\\bbut\\b\\s+", Pattern.CASE_INSENSITIVE);

    /** "0 failed", "no other failures": a count of nothing is not a failure. */
    private static final Pattern NOTHING_FAILED = Pattern.compile(
            "\\b0 (tests? )?(failures?|failed|errors?)\\b|\\bno (other )?(failures?|errors?)\\b"
                    + "|\\bwithout (failures?|errors?)\\b|\\b(failures?|errors?): 0\\b",
            Pattern.CASE_INSENSITIVE);

    private static final int MAX_QUOTED = 6;

    /**
     * The evidence that the stop was the sandbox's missing desktop, or null when it was not.
     *
     * @param outcome          the implementer's failed outcome
     * @param summary          this run's summary, which carries the baseline receipt
     * @param candidatePresent whether the tree differs from the diff base
     */
    static Map<String, Object> classify(RoleRunner.Outcome outcome, Map<String, Object> summary,
                                        boolean candidatePresent) {
        if (outcome == null || outcome.ok() || !"role_reported_blocked".equals(outcome.code())) return null;
        if (!"implementer".equals(outcome.role())) return null;
        if (summary == null || !Boolean.TRUE.equals(summary.get("baseline_ok"))) return null;
        if (!candidatePresent) return null;
        if (outcome.details() == null || !(outcome.details().get("blocked_account") instanceof Map<?, ?> account)) {
            return null;
        }
        // A cut account can hide the failure that was not a desktop problem. Fail closed.
        if (Boolean.TRUE.equals(account.get("truncated"))) return null;
        List<String> clauses = new ArrayList<>();
        addClauses(clauses, account.get("summary"));
        if (account.get("remaining_risks") instanceof List<?> risks) {
            for (Object risk : risks) addClauses(clauses, risk);
        }
        // A command the account ran is evidence too. A failing check it names that is not
        // a desktop cause means the stop was not "only the desktop".
        List<String> failingCommands = new ArrayList<>();
        addCommands(clauses, account.get("commands_run"));
        collectFailing(failingCommands, account.get("commands_run"));
        if (outcome.details() != null && outcome.details().get("commands_run") != account.get("commands_run")) {
            addCommands(clauses, outcome.details().get("commands_run"));
            collectFailing(failingCommands, outcome.details().get("commands_run"));
        }
        List<String> desktop = new ArrayList<>();
        for (String clause : clauses) {
            boolean positive = POSITIVE.matcher(clause).find();
            boolean defect = CODE_DEFECT.matcher(clause).find();
            String withoutNothing = NOTHING_FAILED.matcher(clause).replaceAll(" ");
            boolean fails = FAILURE.matcher(withoutNothing).find()
                    || COMMAND_FAILURE.matcher(clause).find();
            if (defect && fails) return null;
            if (fails && !positive) return null;
            // A desktop mention on its own is not evidence. The clause has to name the failure too.
            if (positive && fails) desktop.add(clause.length() > 240 ? clause.substring(0, 240) + "…" : clause);
        }
        if (desktop.isEmpty()) return null;
        // The green baseline has to be a run of the check that failed. An empty command
        // list, or a list that never ran that check, is not that receipt.
        if (!baselineCovers(summary, failingCommands)) return null;
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("cause", "host_desktop");
        evidence.put("stage_role", "implementer");
        evidence.put("profile", outcome.profile());
        evidence.put("vendor", outcome.vendor());
        evidence.put("writer_said", desktop.size() > MAX_QUOTED ? desktop.subList(0, MAX_QUOTED) : desktop);
        Object receipt = summary.get("baseline_receipt_run");
        if (receipt != null) evidence.put("baseline_green_on", receipt);
        if (account.get("files_changed") instanceof List<?> files) evidence.put("files_changed", files.size());
        evidence.put("verdict_on_the_work", false);
        evidence.put("options", "advance-to-gates keeps this tree and runs the machine gates and the "
                + "readers on the host without paying the writer again; retry dispatches the writer again");
        return evidence;
    }

    private static boolean baselineCovers(Map<String, Object> summary, List<String> failingCommands) {
        List<String> baseline = new ArrayList<>();
        if (summary.get("baseline_commands") instanceof List<?> commands) {
            for (Object command : commands) {
                if (command instanceof String text) {
                    String body = commandBody(text);
                    if (!body.isEmpty()) baseline.add(body);
                }
            }
        }
        if (baseline.isEmpty() || failingCommands.isEmpty()) return false;
        java.util.Set<String> recorded = new java.util.LinkedHashSet<>(baseline);
        for (String failing : failingCommands) {
            String body = commandBody(failing);
            if (body.isEmpty() || !recorded.contains(body)) return false;
        }
        return true;
    }

    /** The command itself, without the exit note that follows it. */
    private static String commandBody(String raw) {
        String text = raw == null ? "" : raw.strip();
        int exit = text.toLowerCase(Locale.ROOT).indexOf("exit");
        if (exit > 0) text = text.substring(0, exit);
        return text.replaceAll("[():,]", " ").replaceAll("\\s+", " ").strip().toLowerCase(Locale.ROOT);
    }

    private static void collectFailing(List<String> into, Object commands) {
        if (commands instanceof String text) {
            if (commandFailed(text)) into.add(text);
        } else if (commands instanceof List<?> list) {
            for (Object command : list) {
                if (command instanceof String text && commandFailed(text)) into.add(text);
            }
        }
    }

    private static boolean commandFailed(String text) {
        String withoutNothing = NOTHING_FAILED.matcher(text).replaceAll(" ");
        return FAILURE.matcher(withoutNothing).find() || COMMAND_FAILURE.matcher(text).find();
    }

    private static void addCommands(List<String> into, Object commands) {
        if (commands instanceof String text) {
            addClauses(into, text);
        } else if (commands instanceof List<?> list) {
            for (Object command : list) addClauses(into, command);
        }
    }

    private static void addClauses(List<String> into, Object text) {
        if (!(text instanceof String value) || value.isBlank()) return;
        for (String line : value.split("\\r?\\n")) {
            for (String sentence : line.split("(?<=[.;!?])\\s+")) {
                for (String clause : CLAUSE.split(sentence)) {
                    String trimmed = clause.strip();
                    if (!trimmed.isEmpty()) into.add(trimmed);
                }
            }
        }
    }
}
