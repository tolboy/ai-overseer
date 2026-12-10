package dev.oseer.run;

import dev.oseer.testing.Check;
import dev.oseer.testing.Suite;

import java.util.List;
import java.util.Map;

/** Receipt rules that do not need a full task loop: writer subtasks and the gate fingerprint. */
public final class ReceiptCoverageTest implements Suite {
    @Override public String name() { return "receipt-coverage"; }

    @Override public void run(Check check) {
        check.that("an earlier failed subtask is not a passing dispatch",
                !KeptWriterTree.dispatched(List.of(
                        Map.of("stage", "implement", "ok", false, "subtask_index", 1L, "subtasks_total", 2L),
                        Map.of("stage", "implement", "ok", false, "subtask_index", 2L, "subtasks_total", 2L)),
                        "implement", 2));
        check.that("the last planned subtask may be the one that failed",
                KeptWriterTree.dispatched(List.of(
                        Map.of("stage", "implement", "ok", true, "subtask_index", 1L, "subtasks_total", 2L),
                        Map.of("stage", "implement", "ok", false, "subtask_index", 2L, "subtasks_total", 2L)),
                        "implement", 2));

        Map<String, Object> gates = Map.of("step", "gates", "ok", true, "candidate_fingerprint", "verified");
        check.eq("the success decision uses the fingerprint the gates checked", "verified",
                LoopSettlement.fingerprintForSuccess(List.of(gates), "live-and-different"));
        check.eq("a live fingerprint is used when no gates receipt recorded one", "live",
                LoopSettlement.fingerprintForSuccess(List.of(Map.of("step", "gates", "ok", true)), "live"));
        check.eq("a failing gates step does not supply the fingerprint", "live",
                LoopSettlement.fingerprintForSuccess(
                        List.of(Map.of("step", "gates", "ok", false, "candidate_fingerprint", "old")), "live"));
    }
}
