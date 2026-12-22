# Agent notes

## Scope freeze (ADR 0002)

AI Overseer is focused on its deterministic **Judge / Gatekeeper core**
([`docs/adr/0002-judge-core-freeze.md`](docs/adr/0002-judge-core-freeze.md)):

- **Active core (improvements welcome):** `oseer judge`, `oseer gates`, independent cross-vendor
  review (`dev.oseer.role`, citation checks, read-only fingerprints, `.oseer` contract integrity),
  Jev decision routing (`oseer classify`, `TaskRouting`, `ModelSelection`), durable human
  decisions, evidence ledger / `oseer ledger --compare`, `oseer plan-review`, `oseer land`, and
  subscription/API failover & lease safety.
- **Frozen periphery (bugfixes and security fixes ONLY — no new features):**
  - `src/main/java/dev/oseer/dashboard/` (Web Dashboard, Launcher, Pipeline Board, Settings UI)
  - `src/main/java/dev/oseer/cli/BatchRuns.java` (`oseer batch`)
  - `planner` / `subtasks` DAG expansion (`Preparation`, `PlannerDrafts`)
  - `scripts/visual-qa.mjs` (custom CDP visual harness DSL; use Playwright as a `machine_gate` instead)
- **Unfreeze condition:** Do not propose or implement new loop/UI/scheduler features until the
  paired A/B series in [`examples/evals/option-a-ab/README.md`](examples/evals/option-a-ab/README.md)
  (3–5 real-world tasks) has been recorded per [`docs/HYPOTHESIS.md`](docs/HYPOTHESIS.md).

## Agent tools & skills

Shared helpers live under [`tools/agent/`](tools/agent/README.md): `snap.ps1`, `uia.ps1`,
`bootstrap-cli.sh`, role prompts, headless CLI flags, the visual review rubric, and the
[`oseer-judge` agent skill](tools/agent/skills/oseer-judge/SKILL.md) for wiring external coding
agents (Orca + GSD / BMAD / Superpowers / Claude Code / Codex) to `oseer judge`.

Windows: `powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\agent\<script>.ps1` and `Unblock-File` after checkout.
