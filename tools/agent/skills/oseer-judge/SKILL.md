---
name: oseer-judge
description: Run AI Overseer as a deterministic Judge / Gatekeeper over the current worktree after implementing a task (Orca + GSD / BMAD / Superpowers / Claude Code / Codex). Use when work is ready for mechanical verification and independent cross-vendor review before handing off to a human.
---

# `oseer judge` — Deterministic Verification & Cross-Vendor Audit Skill

Use this skill after you finish implementing a task or phase in an isolated worktree (for example
in Orca with GSD, BMAD, Superpowers, Claude Code, Codex or Grok) and want **mechanical gates +
independent cross-vendor review** before asking the human to merge.

## Non-negotiable rules

1. **Never edit `.oseer/project.yaml`, checks, or contracts to make a gate pass.** Overseer hashes
   `.oseer/` and stops on `contract_mutated`.
2. **Always declare yourself truthfully in `--writer`.** Pass the vendor family that wrote the
   branch (`claude`, `codex`, `grok`, `google`, `deepseek`, `glm`, ...; `human` for hand-written work). If multiple vendors edited the branch, list all
   of them (`--writer claude,codex`).
3. **Never self-approve.** Only the human runs `oseer approve --decision accept` or `oseer land`.
4. **Never claim a task is verified without running the commands and reading the JSON output.**

## Step 1 — Fast local mechanical gate (zero tokens)

Run from the worktree root:

```bash
oseer judge --gates-only
```

- If `.oseer/project.yaml` has multiple scopes, add `--scope <name>`.
- For UI/web projects with Playwright wired in `project.yaml`, run `--checks e2e` when relevant.
- If `ok` is `false` (`command_failed`, `preflight_outside_scope`, `contract_mutated`), fix the
  real code or scope violation and re-run until `ok` is `true` (`reason: passed`).

## Step 2 — Independent cross-vendor audit

Once local gates pass, run a free dry-run if unsure about the reviewer roster, then run the judge:

```bash
# If this repo uses GSD (.planning/STATE.md):
oseer judge --writer <your-vendor> --from-gsd

# Or derive intent from commits on this branch:
oseer judge --writer <your-vendor> --goal-from-git --base-ref origin/main

# Or pass an explicit goal (for Cyrillic / non-Latin on Windows, write UTF-8 goal.txt and use --goal-file):
oseer judge --writer <your-vendor> "Short statement of what this change accomplishes"
```

Do **not** pass `--wait-for-gate` from an automated agent turn — `oseer judge` returns immediately
with a single JSON object on stdout and narration on stderr.

## Step 3 — Interpret the JSON result

- **`ok: true` (`reason: ready_for_human`)**:
  - Machine gates passed and every independent reviewer returned no blocking P1 findings.
  - Report the `run_id`, `report_path`, `decision_path`, and tell the human they can inspect
    `oseer report <run_id> --text` and decide with `oseer approve <run_id> --decision accept|reject`.
- **`ok: false` (`reason: blocking_findings_remain`)**:
  - Run `oseer report <run_id> --text` (or read `.oseer/runs/<run_id>/`).
  - Address every verified P1 `product_defect` in the code (do not weaken tests or `.oseer/`).
  - Re-run Step 1 and Step 2 (including every vendor that touched the branch in `--writer`).
- **`ok: false` (`reason: role_timed_out` / `vendor_protocol_failed` / `model_check_failed`)**:
  - No verdict was reached: this says nothing about the code. Tell the human, and do not report the
    work as reviewed. `next` in the output carries the exact `oseer approve ... --decision retry`
    and `oseer run ... --continue` commands.
- **`ok: false` (`reason: project_not_initialized` / `scope_required` / `writer_unknown` / `independent_review_unavailable`)**:
  - Stop and surface the exact `code` and `message` to the human — do not invent project check
    commands or waive cross-vendor independence on your own.
