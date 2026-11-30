package dev.oseer.run;

import java.util.Map;

/** The token side of a run summary. Written only when the task declared {@code max_tokens}. */
final class RunBudgetSummary {
    private RunBudgetSummary() { }

    static void tokens(Map<String, Object> summary, RunBudget budget) {
        if (budget.maxTokens() == null) return;
        summary.put("max_tokens", budget.maxTokens());
        summary.put("tokens_counted", budget.tokens());
        summary.put("unmetered_calls", (long) budget.unmetered());
        summary.put("token_ceiling_binding", budget.tokenCeilingBinding());
    }
}
