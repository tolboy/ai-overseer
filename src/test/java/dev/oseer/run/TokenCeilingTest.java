package dev.oseer.run;

import dev.oseer.role.RoleRunner;
import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import dev.oseer.json.Json;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * L27 / GitHub #41: a $25 ceiling held nothing while four subscription calls
 * printed no price and one Codex implement call read 1.86M tokens. A token ceiling binds
 * those calls; the dollar ceiling keeps doing what it did.
 */
public final class TokenCeilingTest implements Suite {
    @Override public String name() { return "token-ceiling"; }

    @Override public void run(Check check) throws Exception {
        check.eq("total wins when the vendor reports it", 1_883_251L,
                RoleRunner.attemptTokens(Map.of("input", 1_863_134L, "output", 20_117L, "total", 1_883_251L)));
        check.eq("otherwise input plus output", 1_883_251L,
                RoleRunner.attemptTokens(Map.of("input", 1_863_134L, "output", 20_117L)));
        check.eq("a call that reported no tokens is not zero", null, RoleRunner.attemptTokens(Map.of()));
        check.eq("nor is a missing body", null, RoleRunner.attemptTokens(null));

        long[] clock = {0};
        RunBudget budget = new RunBudget(6, 25.0, null, 1_000_000L, () -> clock[0]);
        budget.requireRoleRun();
        budget.settleAttempt(null, null, 1_883_251L);
        check.that("an unpriced Codex call over the token ceiling leaves no room", !budget.hasRoom());
        check.rejects("and the next dispatch stops on max_tokens", "max_tokens of 1000000 reached",
                budget::requireRoleRun);
        try {
            budget.requireRoleRun();
        } catch (RunBudget.ExceededException exceeded) {
            check.eq("the limit is carried, not parsed from the sentence", "max_tokens", exceeded.limit());
        }
        check.eq("the dollar ceiling saw nothing, as before", 0.0, budget.spent());
        check.eq("the call is still counted as unpriced", 1, budget.unpriced());
        check.that("every charged call reported tokens, so the ceiling binds", budget.tokenCeilingBinding());

        RunBudget blind = new RunBudget(6, 25.0, null, 1_000_000L, () -> clock[0]);
        blind.requireRoleRun();
        blind.settleAttempt(null, null, null);
        check.eq("a call with neither price nor tokens is unmetered", 1, blind.unmetered());
        check.that("and the token ceiling says it did not see everything", !blind.tokenCeilingBinding());
        blind.settleAttempt(1.5, null, null);
        check.eq("a priced call without tokens is metered by dollars", 1, blind.unmetered());

        RunBudget none = new RunBudget(6, 25.0, null, () -> clock[0]);
        none.requireRoleRun();
        none.settleAttempt(null, null, 50_000_000L);
        check.that("without max_tokens, tokens never stop a run", none.hasRoom());
        Map<String, Object> summary = new LinkedHashMap<>();
        RunBudgetSummary.tokens(summary, none);
        check.that("and the summary gains no token keys", summary.isEmpty());
        RunBudgetSummary.tokens(summary, budget);
        check.eq("with it, the summary names the ceiling", 1_000_000L, summary.get("max_tokens"));
        check.eq("and what was counted", 1_883_251L, summary.get("tokens_counted"));

        RunBudget continued = new RunBudget(6, 25.0, null, 2_000_000L, () -> clock[0]);
        continued.inherit(new RunChain(List.of("run-a"), 1, 0, 1, 0, 0, true, 0, 0, 0, 1_900_000L));
        continued.requireRoleRun();
        continued.settleAttempt(null, null, 200_000L);
        check.eq("a continued chain counts the tokens it inherited", 2_100_000L, continued.chainTokens());
        check.rejects("and stops across the chain", "across this run and run-a", continued::requireRoleRun);

        // Review finding R12: what the earlier runs, the planner and an amendment spent in
        // tokens is the chain's, and a call any of them could not count is outside the ceiling.
        RunBudget afterBlind = new RunBudget(6, 25.0, null, 2_000_000L, () -> clock[0]);
        afterBlind.inherit(new RunChain(List.of("run-a"), 1, 0, 1, 0, 0, true, 0, 0, 0, 0L, 1L));
        afterBlind.requireRoleRun();
        afterBlind.settleAttempt(null, null, 10_000L);
        check.that("an earlier run's uncounted call keeps the ceiling from claiming it bound",
                !afterBlind.tokenCeilingBinding());
        check.eq("and the chain carries the count on", 1L, afterBlind.chainUnmetered());

        RunBudget prepared = new RunBudget(6, 25.0, null, 1_000_000L, () -> clock[0]);
        prepared.alreadySpent(1, 0.0, 1, 950_000L, 0);
        prepared.requireRoleRun();
        prepared.settleAttempt(null, null, 60_000L);
        check.that("the planner's tokens count against the loop's ceiling", !prepared.hasRoom());

        Map<String, Object> reservation = new LinkedHashMap<>();
        reservation.put("prepare", "always");
        reservation.put("preparation_role_runs", 1L);
        reservation.put("preparation_tokens", 950_000L);
        reservation.put("preparation_unmetered", 1L);
        TaskLoop.Preparation fromDisk = TaskLoop.Preparation.fromReservation(reservation);
        check.eq("a second process reads the planner's tokens back", 950_000L, fromDisk.tokens());
        check.eq("and its uncounted calls", 1, fromDisk.unmetered());

        Preparation.Spend spend = new Preparation.Spend(1, 0, 1, 40_000L, 0)
                .plus(new Preparation.Spend(1, 0, 1, 0L, 1));
        check.eq("preparation adds up tokens across calls", 40_000L, spend.tokens());
        check.eq("and counts the call that reported none", 1, spend.unmetered());

        Path dir = Files.createTempDirectory("oseer-token-chain");
        Path receipt = dir.resolve(RunChain.AMENDMENT_RECEIPT);
        Files.writeString(receipt, Json.write(Map.of("run_id", "run-a-amend", "role_runs", 2L,
                "tokens", 300_000L, "unmetered_calls", 1L)));
        RunChain amended = new RunChain(List.of("run-a"), 1, 0, 0, 0, 0, true, 0, 0, 0, 100_000L)
                .withAmendment(receipt);
        check.eq("an amendment's tokens join the chain", 400_000L, amended.tokens());
        check.eq("and so do its uncounted calls", 1L, amended.unmeteredCalls());

        Map<String, Object> moved = new LinkedHashMap<>();
        moved.put("prior_max_role_runs", 4L);
        moved.put("now_max_role_runs", 4);
        moved.put("prior_max_tokens", 1_000_000L);
        moved.put("now_max_tokens", 2_000_000L);
        check.eq("a raised token ceiling is named as such, not as a call ceiling",
                "token ceiling 1000000 -> 2000000", LoopSettlement.budgetMoves(moved));

        Map<String, Object> stop = new LinkedHashMap<>();
        stop.put("budget_limit_hit", "max_tokens");
        check.eq("a token stop asks for a token edit", "raise_token_budget",
                NextStep.kindOf("budget_exhausted", stop));

        // PR review round 2: a continuation reserves no audit and no later subtasks it will
        // never dispatch; forgoing them frees the strict cap without charging anything.
        RunBudget strict = new RunBudget(6, 10.0, null, () -> clock[0]);
        strict.strictBounds(Map.of("implement", 4.0, "implement#subtask-2", 4.0, "audit", 3.0));
        strict.dispatching("implement");
        check.rejects("phantom audit and subtask bounds block a strict continuation", "strict cap",
                strict::requireRoleRun);
        strict.forgo("audit");
        strict.forgo("implement#subtask-2");
        strict.forgo("not-reserved");
        strict.dispatching("implement");
        strict.requireRoleRun();
        check.eq("forgone bounds are not owed", 4.0, strict.outstandingBounds());
        check.eq("and nothing was charged for them", 0.0, strict.spent());
    }
}
