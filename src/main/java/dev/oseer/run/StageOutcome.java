package dev.oseer.run;

import dev.oseer.core.Preconditions;
import dev.oseer.gate.GateRunner;
import dev.oseer.gate.VisualQaRunner;
import dev.oseer.role.RoleRunner;

/**
 * Result of visiting one {@link dev.oseer.config.Workflow.Stage}.
 */
sealed interface StageOutcome
        permits StageOutcome.Reused, StageOutcome.Preview, StageOutcome.Role,
                StageOutcome.Gate, StageOutcome.Visual {

    boolean ok();

    String code();

    default boolean failed() {
        return !ok();
    }

    /** Stage was satisfied by reusing a verified verdict from an earlier run (no dispatch). */
    record Reused() implements StageOutcome {
        static final Reused INSTANCE = new Reused();

        @Override public boolean ok() { return true; }

        @Override public String code() { return "reused"; }
    }

    /** The dry run recorded the stage without producing a verdict. */
    record Preview() implements StageOutcome {
        static final Preview INSTANCE = new Preview();

        @Override public boolean ok() { return false; }
        @Override public String code() { return "preview"; }
    }

    record Role(RoleRunner.Outcome outcome) implements StageOutcome {
        public Role {
            Preconditions.requireNonNull(outcome, "role outcome");
        }

        @Override public boolean ok() { return outcome.ok(); }

        @Override public String code() { return outcome.code(); }
    }

    record Gate(GateRunner.Outcome outcome) implements StageOutcome {
        public Gate {
            Preconditions.requireNonNull(outcome, "gate outcome");
        }

        @Override public boolean ok() { return outcome.ok(); }

        @Override public String code() { return outcome.code(); }
    }

    record Visual(VisualQaRunner.Outcome outcome) implements StageOutcome {
        public Visual {
            Preconditions.requireNonNull(outcome, "visual outcome");
        }

        @Override public boolean ok() { return outcome.ok(); }

        @Override public String code() { return outcome.code(); }
    }
}
