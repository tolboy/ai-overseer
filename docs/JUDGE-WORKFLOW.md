# Judge workflow: Orca + GSD / Superpowers + Playwright + `oseer judge`

This guide describes the Option A combined stack adopted in
[ADR 0002](adr/0002-judge-core-freeze.md): use best-of-breed external tools for planning, coding
and worktree UI, and keep AI Overseer focused on what those tools do not enforce mechanically —
**deterministic machine gates, independent cross-vendor review, citation checks, Jev routing and
a durable human decision bound to the exact tree fingerprint**.

> **Verification status:** covered by the offline `judge-command` suite and run live on Linux on
> 2026-12-22 with Claude as the reviewer: a Java branch with five seeded defects stopped on all
> five, its corrected twin reached `ready_for_human` and went through `approve` and `land`, and a
> real npm patch release drew two regressions that were then reproduced by executing it. It has
> **not been run live on Windows**. Whether it pays for itself on real work is a separate question,
> answered by the [Option A paired A/B evaluation](../examples/evals/option-a-ab/README.md).

## 1. Division of responsibilities

| Step | Tool | What it owns |
|---|---|---|
| 1. Plan & isolate | **Orca** + **GSD** (`.planning/`) / **BMAD** (`_bmad/`) / **Superpowers** | Worktree creation, specs/roadmaps, fresh-context subagents, TDD and implementation |
| 2. Local fast gate (free) | `oseer judge --gates-only` | Blast radius, `.oseer` contract integrity, unit/build checks and Playwright E2E — zero vendor calls |
| 3. Independent audit | `oseer judge --writer <vendor> ...` | Runs machine gates, then dispatches read-only independent reviewer(s) from a different vendor, checks P1/P2 citations against the tree, writes `evidence.jsonl` and `decision.json` |
| 4. Decide & ship | `oseer report` → `oseer approve` → `oseer land` (or Orca Ship) | Human reviews findings and diff, records a fingerprint-bound decision, and opens a PR (never auto-merged) |

## 2. One-time project setup (with Playwright as a machine gate)

Initialize `.oseer/project.yaml` once in the target repository (and commit or keep it local):

```bash
oseer init --scan   # inspect detected checks without writing
oseer init          # writes .oseer/project.yaml
```

Instead of writing custom browser DSL scenarios for `scripts/visual-qa.mjs`, wire **Playwright**
(or Cypress / Vitest / Cargo / pytest) directly under `checks:` in `.oseer/project.yaml`. See the
complete template in [`examples/judge/project-playwright.yaml`](../examples/judge/project-playwright.yaml):

```yaml
checks:
  fast: ["npm run check", "npm run test:unit"]
  e2e:  ["npm run check", "npx playwright test --reporter=line"]
defaults:
  checks: fast
  baseline_checks: fast
  risk: medium
```

Overseer executes those commands itself, checks exit codes and timeouts, and verifies that no
command mutated tracked files or `.oseer/` policy.

> **Tip for GSD (`.planning/`) and BMAD (`_bmad/`) repositories:** Overseer enforces your
> project's `scopes:` blast radius against every untracked or changed file since `base_ref`. If
> your planning harness writes `.planning/` or `_bmad/` files inside the worktree, either add
> those directories to `.gitignore` (recommended for scratch state) or include them in your
> project's named scope in `.oseer/project.yaml` so preflight does not stop on
> `preflight_outside_scope`.

## 3. Daily commands inside an Orca worktree

### Step A — Free mechanical gate before spending tokens

```bash
oseer judge --gates-only
oseer judge --gates-only --checks e2e --base-ref origin/main
```

Checks scope/blast radius, contract integrity, and declared commands. Requires no `--writer` and
no vendor credentials.

### Step B — Preview the independent review cast (free)

```bash
oseer judge --writer claude --from-gsd --dry-run
```

Prints the exact reviewer profile(s), skipped `implement` stage (`review_only`), checks, scope,
base ref, and budget — without writing `.oseer/runs/<run-id>.judge.yaml` or spending tokens.

### Step C — Run the full Judge gate

Choose how to supply intent to the independent reviewer:

```bash
# 1. Explicit goal text
oseer judge --writer claude "Add dark mode toggle to settings header"

# 2. GSD project (reads .planning/STATE.md automatically)
oseer judge --writer claude --from-gsd

# 3. Derive goal from branch commits since base_ref
oseer judge --writer codex --goal-from-git --base-ref origin/main

# 4. Non-Latin / Cyrillic or multi-paragraph goal on Windows
oseer judge --writer claude --goal-file goal.txt
```

Useful options:

- `--writer claude,codex` (or repeatable `--writer`): name **every** vendor that edited the
  branch so Overseer excludes all of them from review. Common names and model ids are read as their
  developer (`gpt` → OpenAI, `glm` → Z.ai); a name that matches nobody, such as a typo or a gateway,
  is refused as `writer_unknown`, because it would exclude nobody. Use `human` for hand-written work.
- `--reviewers 2`: run two independent reviewers blind to each other.
- `--checks e2e`: run Playwright E2E + build checks during the same judge run.
- `--use review=grok-review --effort review=high`: per-run overlay without editing `~/.oseer`.
- `--save-task pr-dark-mode`: persist the compiled review contract to `.oseer/tasks/` instead of
  keeping it ephemeral under `.oseer/runs/<run-id>.judge.yaml`.
- `--wait-for-gate 30`: opt-in wait for a human answer (by default `oseer judge` returns
  immediately with `decision.json` so Orca/GSD agents never block).

### Step D — Act on findings or accept

- If `ok: false` with `reason: blocking_findings_remain`:
  1. Read `oseer report <run-id> --text` (or the findings in `.oseer/runs/<run-id>/`).
  2. Hand the concrete P1 findings back to your coding agent in the same Orca worktree (GSD /
     Claude Code / Codex) to fix.
  3. Re-run `oseer judge` (remember to add any additional vendor to `--writer` if you switched
     coding agents for the fix!).
- If `ok: true` with `reason: ready_for_human`:
  ```bash
  oseer report <run-id> --text
  oseer approve <run-id> --decision accept
  ```
  Then ship via `oseer land <run-id> --commit --push --pull-request` or Orca's native Ship panel.

## 4. Optional hybrid routing with Jev

If Jev routing is enabled in `~/.oseer/settings.yaml` (see [JEV-ROUTING.md](JEV-ROUTING.md)),
`oseer judge` automatically passes the compiled review task through the same bounded Jev
effort/model selector before dispatching reviewers, while keeping mandatory review and
cross-vendor independence non-negotiable. You can also inspect Jev's recommendation without
running reviewers: `oseer classify .oseer/runs/<run-id>.judge.yaml` reads the contract a judge run
left behind, and `oseer classify <id>` one kept with `--save-task <id>`. A `--dry-run` writes no
contract, so there is nothing to classify after it.

Effort is applied only where the reviewer's profile can carry it (see
[JEV-ROUTING.md](JEV-ROUTING.md)). A reviewer without effort control keeps its configuration, and
the routing receipt says `routing_kept_configured`.

## 5. Agent skill for Orca / Claude Code / Codex / GSD

Drop [`tools/agent/skills/oseer-judge/SKILL.md`](../tools/agent/skills/oseer-judge/SKILL.md)
into your agent's skills directory so coding agents automatically invoke `oseer judge --gates-only`
and `oseer judge --writer <vendor>` at the end of a phase instead of self-certifying completion.
