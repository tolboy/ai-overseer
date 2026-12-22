# Option A paired A/B evaluation kit (`Orca + GSD/Superpowers + oseer judge` vs `oseer do`)

This kit operationalizes [docs/HYPOTHESIS.md](../../../docs/HYPOTHESIS.md) and the unfreeze gate
in [ADR 0002](../../../docs/adr/0002-judge-core-freeze.md).

**Rule before adding new features to AI Overseer:** run **3 to 5 paired real-world tasks** on a
target project you actually care about (not a throwaway `hello-world` fixture), record every
number live as the pair finishes, and let `oseer ledger --compare` + real `operator_minutes`
decide what stays.

## Arms compared

| Arm | Variant ID | Workflow |
|---|---|---|
| **Arm A (Option A stack)** | `option-a-judge` | Orca worktree + GSD / Superpowers / direct coding agent implements the task → `oseer judge --writer <vendor>` runs machine gates + independent cross-vendor review → human decision |
| **Arm B (Full Overseer loop)** | `oseer-do` | `oseer do` runs the full self-hosted Overseer loop (draft/prepare → implement → gates → review → fix loop → human gate) from the exact same base commit |

Both arms start from the **same base commit** on separate worktrees, face the **same acceptance
commands**, and are judged by the **same independent reviewer roster**. Alternate which arm runs
first (`A/B`, `B/A`, `A/B`, ...) to avoid learning bias.

## How to run one pair

1. Pick a real task small enough for one sitting with real automated checks in `.oseer/project.yaml`.
2. Record the frozen base commit, Overseer commit (`git rev-parse --short HEAD`), models, efforts
   and task sentence in [`pair-log.md`](pair-log.md).
3. **Run Arm A (`option-a-judge`):**
   - Start a timer for active operator minutes (writing intent, steering the agent, fixing
     tooling friction; exclude idle wait time at the human gate).
   - Implement the task in an Orca worktree using GSD (`.planning/`) or Superpowers.
   - Verify with:
     ```bash
     oseer judge --gates-only
     oseer judge --writer <vendor> --from-gsd --run-id pair-01-a
     ```
   - Record the final `run_id`, active `operator_minutes`, `calls`, `known_cost_usd`,
     `unpriced_calls`, and blocking findings caught.
4. **Run Arm B (`oseer-do`):**
   - From the same base commit, run `oseer do` with the same frozen Overseer build and roster.
   - Record the final `run_id` and active `operator_minutes` in [`pair-log.md`](pair-log.md) and
     your working copy of [`baseline-template.json`](baseline-template.json).
5. **Compare mechanically:**
   ```bash
   cp <ai-overseer>/examples/evals/option-a-ab/baseline-template.json ./ab-baseline.json
   # Fill in your real pair rows and run IDs in ./ab-baseline.json
   oseer ledger --compare --baseline-file ./ab-baseline.json --text
   ```
6. **Follow-up (2 weeks):** count real defects reported against whichever arm landed.

## Decision rule (from `docs/HYPOTHESIS.md` & ADR 0002)

- **Keep Option A (`oseer judge` core) and retire frozen periphery** if `option-a-judge` matches
  quality and independent-review catch rate with **fewer operator minutes** and **fewer tool
  friction stops** than `oseer-do` on the majority of pairs.
- **Keep `oseer do` active** only if `oseer-do` wins or ties on operator minutes, stays within
  1.5x cost/elapsed, and catches real defects that `option-a-judge` missed.
- **Drop even the review layer** if the independent reviewer catches zero real defects across all
  pairs that machine gates + normal PR review would not have caught.
