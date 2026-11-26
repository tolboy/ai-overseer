package dev.oseer.run;

import dev.oseer.core.Preconditions;
import dev.oseer.gate.GateRunner;
import dev.oseer.gate.VisualQaRunner;
import dev.oseer.role.RoleRunner;

/**
 * Exhaustive algebraic result of executing one {@link dev.oseer.config.Workflow.Stage}.
 * Replaces raw {@code Object} outcomes and {@code null}-as-reused sentinels across
 * {@link WorkflowEngine}, {@link StageProgress}, and {@link RunFailurePolicy}.
 */
sealed interface StageOutcome
        permits StageOutcome.Reused, StageOutcome.Role, StageOutcome.Gate, StageOutcome.Visual {

    boolean ok();

    String code();

    default boolean failed() {
        return !ok();
    }

    static StageOutcome ofRole(RoleRunner.Outcome outcome) {
        return outcome == null ? Reused.INSTANCE : new Role(outcome);
    }

    static StageOutcome ofGate(GateRunner.Outcome outcome) {
        return outcome == null ? Reused.INSTANCE : new Gate(outcome);
    }

    static StageOutcome ofVisual(VisualQaRunner.Outcome outcome) {
        return outcome == null ? Reused.INSTANCE : new Visual(outcome);
    }

    /** Stage was satisfied by reusing a verified verdict from an earlier run (no dispatch). */
    record Reused() implements StageOutcome {
        static final Reused INSTANCE = new Reused();

        @Override public boolean ok() { return true; }

        @Override public String code() { return "reused"; }
    }

    record Role(RoleRunner.Outcome outcome) implements StageOutcome {
        public Role {
            Preconditions.requireNonNull(outcome, "outcome");
        }

        @Override public boolean ok() { return outcome.ok(); }

        @Override public String code() { return outcome.code(); }
    }

    record Gate(GateRunner.Outcome outcome) implements StageOutcome {
        public Gate {
            Preconditions.requireNonNull(outcome, "outcome");
        }

        @Override public boolean ok() { return outcome.ok(); }

        @Override public String code() { return outcome.code(); }
    }

    record Visual(VisualQaRunner.Outcome outcome) implements StageOutcome {
        public Visual {
            Preconditions.requireNonNull(outcome, "outcome");
        }

        @Override public boolean ok() { return outcome.ok(); }

        @Override public String code() { return outcome.code(); }
    }
}
