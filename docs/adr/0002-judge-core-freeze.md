# ADR 0002 — Freeze peripheral surfaces; focus AI Overseer on the deterministic Judge core

Status: accepted (2026-12-21)

Builds on [ADR 0001](0001-layer-split.md) and activates the pragmatic stack cut anticipated in
[HYPOTHESIS.md §6](../HYPOTHESIS.md#6-if-the-hypothesis-fails-overseer-as-a-plugin).

## Context

Between August and December 2026 AI Overseer grew to ~146,000 lines across 254 commits while
remaining single-maintainer software. Alongside its genuine differentiators — deterministic
machine gates, cross-vendor independent review with `writer_vendors` provenance, read-only
fingerprints, contract integrity, honest subscription/API failover, citation verification and
bounded Jev decision routing — the repository also accumulated peripheral surfaces that ADR 0001
explicitly placed outside its mission:

- a multi-tab zero-dependency Web Dashboard, Job Launcher and settings editor (`dev.oseer.dashboard`);
- a parallel multi-repo batch scheduler (`oseer batch`);
- an internal planner and subtask DAG runner (`planner`, `subtasks:`);
- a custom CDP browser assertion DSL (`scripts/visual-qa.mjs`).

Meanwhile, mature community tools now cover those outer layers far better than a solo zero-dep
Java codebase can:

| Layer | Preferred owner | Why |
|---|---|---|
| Planning, spec discipline & context management | **GSD**, **BMAD**, **Spec-Kit**, **Superpowers** | Purpose-built SDD workflows, fresh subagents, TDD/debugging discipline inside the coding runtime |
| Worktree cockpit, terminals, diff UX, mobile & parallel fleet | **Orca** (or external orchestrators such as Agent Orchestrator / Paperclip) | Dedicated desktop/mobile UI, worktree management, live diff annotation and worker supervision |
| Browser & UI acceptance checks | **Playwright** (or the project's own E2E suite) run as a `machine_gate` | Standard ecosystem tooling rather than a custom zero-dep CDP DSL |
| **Deterministic verification & cross-vendor gatekeeping** | **AI Overseer (`oseer judge`)** | Code-driven gates, independent review excluding `prior_writers`, read-only fingerprints, `.oseer` contract integrity, citation checks, Jev routing and durable fingerprint-bound human decisions |

In addition, the paired A/B evaluation defined in [HYPOTHESIS.md](../HYPOTHESIS.md) has not yet
been run on real target-project tasks, while more than a dozen peripheral features remain
suite-only (*not yet run live*).

## Decision

1. **Make `oseer judge` the primary day-to-day entry point** for work produced outside Overseer
   (Orca + GSD / BMAD / Superpowers / CLI coding agents). `oseer judge` verifies the current
   checkout or worktree in place — never cutting another worktree, never dispatching an
   implementer or planner, and never blocking for an hour at the human gate unless
   `--wait-for-gate` is explicitly requested.
2. **Freeze peripheral modules without deleting them.** The following areas accept **bugfixes,
   regression fixes and security patches only** — no new features, no new UI tabs, no new DSL
   verbs, no new scheduler mechanics:
   - `src/main/java/dev/oseer/dashboard/` (Web Dashboard, Launcher, Pipeline Board, Settings UI)
   - `src/main/java/dev/oseer/cli/BatchRuns.java` (`oseer batch`)
   - `planner` / `subtasks` DAG expansion (`Preparation`, `PlannerDrafts`)
   - `scripts/visual-qa.mjs` (custom CDP visual harness DSL)
3. **Keep `oseer do` and frozen modules intact for now.** They are deliberately **not deleted**
   in this cut so existing suites stay green, existing users are not broken, and `oseer do`
   remains runnable as the comparison arm of the paired A/B evaluation.
4. **Enforce a feature stop-gate until paired data exists.** No new loop or peripheral features
   are opened until 3–5 paired real-world tasks are measured under
   [examples/evals/option-a-ab/](../../examples/evals/option-a-ab/README.md), comparing:
   - **Arm A (Option A stack):** Orca + GSD / Superpowers (or direct agent) + `oseer judge`
   - **Arm B (Full Overseer loop):** `oseer do`

## Active core (maintained and improved)

Changes remain welcome in the deterministic Judge / Gatekeeper core:

- `oseer judge` (`dev.oseer.run.JudgeCommand`, `dev.oseer.cli.JudgeCli`)
- Machine gates, blast radius, preflight and contract integrity (`dev.oseer.gate.GateRunner`, `OverseerTree`)
- Independent cross-vendor review, `writer_vendors` provenance, read-only enforcement and citation checks (`dev.oseer.role`, `Findings`, `CitationCheck`)
- Hybrid routing via OpenRouter Decisions API (`oseer classify`, `TaskRouting`, `ModelSelection`)
- Durable human decisions, audit ledger, reports, `oseer ledger --compare`, `oseer plan-review` and `oseer land`
- Subscription/API failover hygiene and process fencing (`WorktreeLease`, `ProcessRunner`)

## Consequences

- **Positive:** Operator effort moves from maintaining 146k LOC of orchestration UI/harnesses back
  to shipping target projects while retaining the exact mechanical guarantees no mainstream
  orchestrator provides out of the box.
- **Positive:** Agents contributing to this repository have an explicit boundary in
  [`AGENTS.md`](../../AGENTS.md) preventing accidental feature creep back into frozen modules.
- **Trade-off:** Frozen code remains in the tree until the A/B series decides whether to retire
  and remove `dashboard`/`batch`/`visual-qa.mjs` permanently or extract the Judge core into a
  standalone minimal artifact.
