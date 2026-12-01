# AI Overseer — specification

The tool runs AI agents by role inside someone else's repository, checks the result
mechanically, and stops in front of a human. It **never merges anything**.

This document is the reference. For an introduction read the [README](../README.md); for a
guided tour read [`docs/WALKTHROUGH.md`](../docs/WALKTHROUGH.md); for what has actually been
run live, [`docs/LIVE-CYCLE.md`](../docs/LIVE-CYCLE.md).

---

## 1. Three places, three responsibilities

The main idea, from which everything else follows:

```
~/.oseer/                      WHO runs
  profiles/*.yaml               vendors: which CLI, which flags, which limits
  policy.yaml                   role → profiles, rotation, independence

<any project>/.oseer/          WHAT "done" means for this project
  project.yaml                  check commands, scopes, defaults
  tasks/*.yaml                  tasks
  runs/                         the evidence base (gitignored)

oseer (installed once)         HOW: gates, roles, the loop, the ledger
```

**A vendor is a property of whoever runs, not of the project.** You have SuperGrok and Codex;
a colleague has Gemini and a local model — and `project.yaml` is identical for both. That is
why the choice of vendor never lands in the project's Git, where it is of use to nobody but
you.

Connecting a new project = describing its check commands. That is all.

**One stage, one evidence directory.** Under `runs/`, each stage of a run writes to
`<run-id>--<name>-<attempt>/` and never edits another's. `<name>` is the role while a role has
one stage in the workflow, and the stage's own name as soon as it has more than one — so
`review` and `review-second`, which are the same role at the same attempt, are
`<run-id>--review-0/` and `<run-id>--review-second-0/`. Before that rule the second reviewer
overwrote the first's prompt, raw output and artifact, and the ledger entry for the first then
pointed at the second's files: not merely lost evidence, but a pointer that reads as if it were
the other vendor's. Two independent readers only mean something while both verdicts survive.

---

## 2. Project files

### `.oseer/project.yaml` — the only mandatory file

```yaml
version: 1
project: my-app
base_ref: origin/main

# Named command sets. This is the entire surface of "what done means".
checks:
  fast: ["npm run check"]
  full: ["npm run check", "npm run build"]
  lint: ["npm run lint"]

# Named scopes, so tasks do not repeat paths
scopes:
  ui:      ["src/routes", "src/lib/components"]
  server:  ["src/lib/server"]
  harness: ["scripts", "docs"]

defaults:
  checks: full
  baseline_checks: fast          # optional; omit to keep pre-agent behaviour unchanged
  risk: medium
  max_fix_attempts: 2
  timeout_minutes: 30
```

`baseline_checks` names a set under `checks`. When present it is run in the worktree
**before the first vendor**. A red baseline is `baseline_failed` and zero vendor calls —
the agent is not asked to repair a breakage it did not cause. The same commands are the
floor of the later acceptance gate (baseline first, duplicates dropped), so a narrower
task check cannot hide a regression of project health. Existing projects that omit the
key, and a greenfield `oseer init`, keep the previous behaviour: no pre-agent suite.

For a JVM project only the contents of `checks` differ:

```yaml
checks:
  fast: ["./gradlew test"]
  full: ["./gradlew build", "./gradlew detekt"]
```

### `.oseer/tasks/<id>.yaml` — a task

```yaml
version: 1
id: settings-button
goal: Add a Settings button to the main menu
risk: low
scope: ui                       # a name from scopes, or an explicit list of paths
checks: fast                    # a name from checks, or an explicit list of commands
acceptance:                     # optional, appended to checks
  - "npm run test -- settings"
```

**The name-or-list rule.** A bare string is always a *name* from `project.yaml`; a list is
explicit values:

```yaml
scope: ui                     # a scope name; must be defined in scopes
scope: ["src/lib", "docs"]    # explicit paths
scope: [ui, "src/extra"]      # names and paths may be mixed inside a list

checks: fast                  # a set name; must be defined in checks
checks: ["./gradlew test"]    # an explicit command
checks:
  names: [fast, full]         # several names; each must exist. A YAML list is
                              # still a handwritten command list, so this form is
                              # how compiled named checks stay names if one is later
                              # removed from project.yaml
```

Otherwise a typo in a scope name would silently become a path to a directory that does not
exist — and such a blast radius never reports anything as out of bounds, which is to say it
fails open. The tool refuses instead, and shows the available names.

The minimal valid task is four lines: `version`, `id`, `goal`, `scope`. Everything else comes
from `defaults`.

The limits a task may declare, all optional:

```yaml
budgets:
  max_role_runs: 4              # vendor calls (default 6)
  max_cost_usd: 10.0            # spend the vendors report; not a strict cap (default 20)
  max_elapsed_minutes: 45       # execution time; none when omitted
max_fix_attempts: 1             # repair rounds (default from project.yaml)
timeout_minutes: 30             # one gate run's commands, shared
```

The first four bound the **chain**, not one run: a `oseer run --continue` answered `retry`
or `switch` starts from what the runs before it spent — calls, reported cost, unpriced calls,
fix rounds and execution time — and the summary's `chain` block records the running totals.
A continuation after a rejection, and any run without `--continue`, starts a chain of its
own. A continuation that fails validation before the loop starts still records the chain it
continued, so the run after it inherits that spend. Raising a limit is an edit to this file; budgets are not part of `acceptance_sha256`, so
the verdicts already reached survive it. Execution time is the sum of each run's own
duration: the time a stopped run spends waiting for a person is not counted. No vendor call
starts with less than a minute left, and each call's wall clock is lowered to what is left, so
a chain may overrun by less than a minute. Hitting any of them stops with `budget_exhausted`
and names the limit in `budget_limit_hit`.

Optional task `reproduce: ["check-set-name", "literal command"]` resolves with the same
rules as list-form `checks`. Every resolved command must be in acceptance and none may be
in the baseline. It participates in `acceptance_sha256`: changing the red proof contract
invalidates prior evidence. After a green baseline and before any vendor, an unchanged
source tree runs all reproduction commands; each must exit non-zero without timing out.
A zero exit stops `reproduction_passed_before_change`, names the passing commands and asks
for stronger acceptance in a new run. A timeout, a command the shell cannot find (exit 127 from
`sh`, or cmd.exe's English "is not recognized" message), an internal gate error or a
source mutation stops `reproduction_inconclusive`. Both stop with no vendor dispatched.

The `reproduction` step writes `<run>--reproduction-0/reproduction-gate.json`; the summary
records `reproduction_ok`, command results, report path and SHA-256. A candidate is never
used to rerun reproduction. A continuation carries proof only with `reproduction_ok: true`,
the same acceptance hash and diff base, and a matching on-disk report checksum; otherwise
it records `reproduction_status: not_run_candidate_present` and continues. Dry runs list
the commands that must fail and record a `dry_run` reproduction step without execution.

Optional task `prior_writers: [grok]` names the vendors a person vouches wrote the tree a
run starts on when it already differs from the diff base (an existing PR branch). They join
the writer set with `writer_provenance: declared_prior_writers`, so a reader of one of those
vendors is refused and any other is `independent`. Without it that tree is
`unknown_preexisting_candidate` and every reading is `unproven`. When non-empty it
participates in `acceptance_sha256` (sorted, joined by NUL).

Optional task `base_ref: <ref>` overrides the project's `base_ref` for that task: the diff
base, the blast radius and every role's diff are measured from its merge base. It is for a
pull request whose base is another feature branch, so one `project.yaml` serves stacked and
`main`-based PRs alike. It must be a safe revision name, and it is part of
`acceptance_sha256`. `oseer run --base-ref` still only chooses where a new worktree is cut.

Optional task `subtasks:` (2-8 entries of `id`, `goal`, `depends_on`) splits a multi-step
goal. On the first pass the implementer stage dispatches once per subtask in `depends_on`
order (written order breaks ties) over the same worktree, each with
`context/fix-0-subtask-<n>.md` naming the step, what earlier subtasks did and what is left;
evidence goes to `<run>--subtask-<n>-0`. A failed subtask stops the chain and is handled as a
failed implementer stage. Gates and readers judge the whole candidate once; a fix round is one
dispatch. Each dispatch counts against `max_role_runs`, and the budget plan counts subtasks
2..n as `<stage>#subtask-<n>` (also reserved under `cost_cap: strict`). A single entry is
refused. A continuation dispatches once, with the continuation note. The summary records
`subtasks_completed`/`subtasks_total`; steps carry `subtask`, `subtask_index`,
`subtasks_total`, which the dashboard shows as a chip on the stage card. The planner's
`subtasks` are written into the contract it drafts. Subtasks are part of `acceptance_sha256`,
and are refused with `mode: review`.

`mode: review-fix` (#31) reviews an existing branch, then fixes it. It requires
`prior_writers`, like `mode: review`, and is not read-only; like `refactor`, it refuses
`risk: low` and raises a low project default to `medium`, and preflight requires an active
reviewer stage. The declared `prior_writers` are always writers, even when the branch has
no diff against the base. Before the stage loop, the first
active `reviewer` stage of the workflow reads the branch as it stands (step `audit: true`,
evidence `<run>--audit-0`, readers avoid the prior writers). A failed audit stops with the
reader's failure reason. The audit is routed as that reader stage (its overlays apply) and
budgeted as its own `audit` call. The audit's repairable findings (the same filter as a fix
round: verified `product_defect`, P1 or a repaired severity, counted from the findings) are
written to `context/fix-0-audit.md`, which becomes the implementer's first brief; the
workflow then runs unchanged, and its own readers judge the fix. An audit with nothing to
repair stops as `audit_found_nothing` before any writer is dispatched; the summary records
`audit_findings`. A continuation does not audit again. `audit_first` is part of
`acceptance_sha256`. `mode: review-fix` cannot have `subtasks`.

A gate command that cannot run on this machine — the shell cannot find it, Node cannot
resolve a bare package (`Cannot find module 'x'`, `Cannot find package 'x'`), or a child
cannot be spawned (`spawn x ENOENT`) — is `gate_environment_error`, at the baseline or
after a writer. It is never a fix round: the run stops with `environment_signal` and
`environment_command`, next step `fix_environment`. A relative or absolute import is still
`command_failed`.

Optional task `manual_verification: ["keyboard chord", "hover"]` lists checks a person
already does by hand. A blank item is rejected, so it cannot match every finding.
When the list is non-empty it participates
in `acceptance_sha256`, joined by NUL and omitted when empty, so a task that declares none
keeps the hash it had before the key existed. A P1 `contract_gap` whose message, expected,
actual, scenario or suggestion contains an item (case-insensitive substring) is recorded
as P2 with `severity_as_filed`, the matched item, and `advisory: true`. It does not block.
A product defect is never lowered. The vendor artifact is left as filed.

Optional task `acceptance_evidence` records acceptance the pull request already has, so a
review whose local gate is only `git diff --check` can still show readers the commands
and the CI result. Overseer does not fetch either; the operator pastes them.

```yaml
acceptance_evidence:
  commands: ["./build.sh", "./test.sh"]   # at most 20 single lines, each ≤2000 characters
  ci:
    source: "gh pr checks"                # optional label, ≤200 characters
    summary: ["build   pass", "test    pass"]   # a string or a list of lines, ≤8000 characters
    checks:
      - { name: build, conclusion: success }
```

Check conclusions are `success`, `failure`, `neutral`, `cancelled`, `skipped`,
`timed_out`, `action_required`, `startup_failure`. `pass` and `fail` are stored as
`success` and `failure`. Unknown keys and unknown conclusions are refused. Absent or
empty evidence is omitted from `acceptance_sha256`. When the evidence is real acceptance
— any command, any check concluded `success`, or a summary that does not itself say the
run failed — a P1 `contract_gap` whose text only claims that nothing compiles, that tests
do not run, or that the gate is `git diff --check` is recorded as P2 with
`severity_as_filed`, `acceptance_evidence: recorded`, and `advisory: true`. A gap that
says those commands do not cover or do not assert the behaviour stays a P1. A product
defect is never lowered. The vendor artifact is left as filed. The reviewer prompt
carries the block as `{{acceptance_evidence}}`; a template that predates the placeholder
has the block appended, because `oseer setup` does not overwrite `prompts/reviewer.md`.

A P1 or P2 `product_defect` is checked against the worktree before it can block. The
`path` (optionally `path:line` or `path:start-end`), the integer `line` / `end_line`, and
any `quote` or `snippet` must agree with the file. A backtick span of at least 12
characters that looks like code is treated as a quote; a backtick that only names the
file is not. The quote has to occur within 20 lines of the cited line, or anywhere in
the file when no line is cited. A miss is recorded with `unverified: true`,
`verification_reason` and `verification_detail`. A P1 is stored as P2 with
`severity_as_filed` and `advisory: true`. A P2 stays a P2 and is not repaired. Other
categories are not checked. The vendor artifact is left as filed. No model is called.
The run summary lists them as `unverified_findings`, and the report and dashboard show
that list. A template that does not mention the check has a short paragraph appended.

`oseer pilot prepare` requires a declared `reproduction.command` to be in
`checks.acceptance` and writes it into the task's `reproduce` list. Preparation executes
nothing: `reproduction_check.status` is `enforced_by_oseer_run`, or `not_declared` when
omitted (acceptance strength is then unchecked).

Optional task `mode: quick|bug|task|refactor` is a preset for the shape of the work. It
fills only what the task leaves unset and adds the requirement that kind of work needs;
an explicit value in the task always wins.

| mode | presets | requires |
|---|---|---|
| `quick` | risk `low`, `max_fix_attempts: 1`, `max_role_runs: 3` | — |
| `bug` | — | `reproduce` (a command red on the unchanged code) |
| `task` | — (the same as no mode) | — |
| `refactor` | risk `medium` when the project default is `low` | `defaults.baseline_checks`; an explicit `risk: low` is refused |

The run summary records `mode`. `oseer do --mode` writes it into a contract the same
invocation drafted (after `risk:`), validates the result, and leaves the file as it was
when the mode does not fit; an existing contract without that mode is refused as
`task_mode_conflict`, never rewritten. The dashboard saves it through the task settings
edit (`changes.mode`, `null` removes it).

**A task with no executable acceptance criterion is not accepted.** This is not pedantry:
every known successful agent deployment works on mechanically checkable work, and the task
linter is the place where that requirement becomes mandatory rather than aspirational.

---

## 3. User files

### `~/.oseer/profiles/grok-review.yaml`

```yaml
version: 1
profile: grok-review
role: reviewer
vendor: grok
command: grok
runner: direct
args:
  - "--prompt-file"
  - "{{prompt_file}}"
  - "--output-format"
  - "json"
  - "--always-approve"
  - "--reasoning-effort"
  - "high"
  - "--max-turns"
  - "12"
  - "--disable-web-search"
  - "--verbatim"
read_only: true
limits:
  wall_clock_minutes: 20
```

Established facts about a vendor's flags live here, next to the flags, rather than in separate
documentation that drifts out of sync.

The remaining profile fields exist because vendors differ in more than their flags:

```yaml
prompt_delivery: stdin    # argv (default) or stdin
quota:
  signatures: ["plan allowance spent"]   # added to the built-in ones, not replacing them
attachments:
  flag: "-i"              # repeated per file; this is how the visual_qa role sees screenshots
model: grok-4.6-build     # reaches the vendor only if args contain {{model}}
```

`attachments.flag` is what separates a tester role from a role that was sent some filenames.
Without it the screenshots only reach the prompt text; a vendor with its own read tool will
open them, a vendor without one will read the paths as prose. Overseer records in the report
which of the two happened.

```yaml
mcp:
  config: mcp/visual.json   # the vendor's MCP configuration, in the vendor's own format
capabilities:
  vision: { delivery: workspace_file, verification: required, acquires: true }
```

`mcp.config` names the file that declares which MCP servers the vendor may reach; Overseer does
not read its format. It reaches the vendor only through `{{mcp_config}}` in `args` (declaring
one without the other is refused for a direct runner), the file must exist when the role is
dispatched (`role_mcp_config_missing`), and its digest is a term of the role contract. With
`acquires: true` the visual role takes its own screenshots through those servers and lists
them in `screenshots_taken`; a workflow stage that declares `evidence: agent` refuses a
profile without it.

`prompt_delivery: stdin` is the only channel that survives a Windows `.cmd` shim: cmd.exe
truncates a multi-line argument at the first newline and silently drops every argument after
it. Overseer refuses to launch that combination (`role_prompt_undeliverable`) rather than
sending the vendor a corrupted question.

```yaml
runner: direct    # direct (default) | orca | local
```

`runner` selects the adapter, not the model. `direct` runs the vendor's CLI in this process.
`orca` starts a supervised worker inside an **already existing** Orca worktree: Overseer creates
no worktrees. Completion is accepted only from `worker_done` or dispatch settlement — terminal
text is not evidence. `local` POSTs an OpenAI-compatible chat completion to the profile's
`endpoint` and reads `choices[0].message.content`. A local profile cannot declare
`capabilities.vision`: the adapter sends only text. An unknown runner is rejected when the profile
is parsed.

A model already serving on this machine — Ollama, LM Studio, llama.cpp — is reached like this:

```yaml
version: 1
profile: local-gemma
role: reviewer
vendor: ollama
runner: local
endpoint: http://127.0.0.1:11434/v1/chat/completions   # absolute http/https; required
api_key_env: LOCAL_OSEER_KEY   # the NAME of a variable, never a token. Optional
model: gemma4:e4b
read_only: true
limits:
  wall_clock_minutes: 20
```

`command` is absent on purpose: this runner starts no process, so there is no executable to
name, and the report says `dispatch_preview` (method, endpoint, model) rather than claiming an
argv that was never spawned. Every other runner still requires `command` — a local profile that
invented one would become a Direct CLI dispatch of that invention the moment the `runner` line
was deleted.

`api_key_env` is read at dispatch and never stored: not in evidence, not in the ledger, not in
the raw transcript kept beside the run, even when the server reflects the header back. Naming a
variable that is unset or blank is a configuration fault (`role_local_api_key_missing`, naming
the variable), not an unauthenticated POST that comes back as somebody else's 401.

A local answer is settled exactly as a CLI answer is — raw transcript on disk, required fields,
JSON schema, a reported `blocked`/`failed`/`aborted` refused, and the worktree fingerprint
compared around the call. Tokens are recorded from `usage` when the server reports them; a cost
is never invented, so an unpriced call is counted as unpriced rather than as free.

### `~/.oseer/policy.yaml`

```yaml
version: 1
roles:
  implementer:
    profiles: [codex-implement]
    strategy: first
  reviewer:
    profiles: [grok-review, claude-review]
    strategy: rotate
    require_independent_vendor: true
  visual_qa:                          # optional; off by default
    profiles: [codex-visual-qa]
    strategy: first
  # planner:                          # optional; absent from the shipped policy
  #   profiles: [your-planner]
  #   strategy: first
review:
  required_for_risk: [medium, high]
```

The `visual_qa` role runs only if it is declared here **and** the task asks for
`visual_qa.required: true`. The browser harness works independently of it: the harness is the
floor, not a layer on top. The role adds what a machine cannot measure and costs a vendor call
— so the operator enables it, rather than the loop deciding for them.

`planner` is a loadable role like the others — a profile can declare it, `policy.yaml` can
name it, and the resolver applies the same verification, strategy and independence rules.
It is not a workflow stage and it is not in the shipped policy. `oseer do --prepare
off|auto|always` (default `off`) is what dispatches it. The planner drafts; Overseer validates.
`--prepare auto` reuses a ready contract without a planner call, and refuses `task_conflict`
when that file does not preserve the supplied operator goal or the invocation's scope and
risk. Not built: an interactive draft editor, TTL on network observations, or subtask execution.

**`strategy: rotate` means two different things, decided by the workflow rather than by a
counter.** A role dispatched by exactly one stage rotates *across runs*: the position advances
each time the role is invoked, so two implementers take turns run to run. A role dispatched by
**several** stages — `review` and `review-second` below are the shape this exists for — is
spread across those stages instead, in the order `profiles:` lists them, on every run. The
first review stage always gets the first profile.

That second rule is not a refinement. The position used to come from a counter shared by every
run in the project, which meant a run that died before reaching its reviewer, a fix round, or a
bare `oseer role` all shifted the pairing: an operator who wrote "the deep reader goes first"
got whichever profile the arithmetic landed on. Rotation state for a paired role is now derived
from `policy.yaml` and nothing else, so a failure cannot reorder it.

`require_independent_vendor` is a hard constraint, not a preference: a reviewer may not share a
vendor with the implementer. If there is no independent vendor the resolver **fails** rather
than quietly handing the code to its own author for review. This is the only defensible
justification for multi-vendor: a model reviewing its own output shares that output's blind
spots.

The optional `workflow:` block declares the order of stages, what each runs
(`role` / `machine_gates` / `visual_harness`), the closed set of conditions gating it, and
where a failure or a finding routes. Omitting it runs the built-in chain. See the README
section *The chain of model calls*.

The optional `failover:` block declares what happens when a vendor reports a spent
subscription: `on_quota_exhausted: confirm` (default) | `auto` | `stop`. A rate limit is not a
spent subscription: it never fails over, and the run stops with `rate_limited`.
`on_vendor_failure` is the same three choices for a call that produced no artifact, and it
defaults to `stop`. `max_per_stage` (default 1) bounds how many times one dispatch may switch.
A review finding, a gate failure and a rejection are not this.
`subscription_to_same_family_api` defaults to `never`: a grok, codex, or claude subscription
CLI is not failed over onto a paid API of the same family. `allow` permits it.
`on_pinned` defaults to `stop`: a stage named with `--use` does not take that vendor-failure
failover unless the value is `confirm` or `auto`. Quota failover is unchanged.
A switch and a refusal are both recorded from→to (`role_failovers`, `failover_blocked`).
`limits.stall_seconds` (off unless set; `0` is off) stops a silent
call as `role_stalled` while the wall clock remains. That code follows `on_vendor_failure`.

A stop caused by a vendor's endpoint rather than by its reading of the work has its own reason:
`quota_exhausted`, `rate_limited`, `role_timed_out`, `vendor_call_failed`,
`vendor_unavailable`, `vendor_protocol_failed`, `prompt_undeliverable`, `turn_ceiling_reached`,
`failover_requires_confirmation`. `vendor_unavailable` is a location or eligibility refusal
(HTTP 403, `PERMISSION_DENIED`, "not eligible", "not available in your location"). It counts
as a vendor failure for `on_vendor_failure`, and that profile is skipped for the rest of the
process. The summary carries `infrastructure_failure` (`cause`, the
stage and profile, `verdict_on_the_work: false`). A `--continue` after any of them, whether
answered `retry` or `switch`, reuses the verdicts that still describe the tree.

---

## 4. Commands

```
oseer setup                create a starter ~/.oseer; never overwrites
oseer profiles             which profiles load, which are eligible, and why not
oseer profiles --verify N  run profile N's own probe; stamps verified_on when it passes
oseer init --scan          print what init would infer (build, checks, scopes, evidence)
                            as JSON; writes nothing
oseer init                 create .oseer/project.yaml, inferring checks from package.json,
                            build.gradle(.kts), pom.xml, Cargo.toml or Makefile
oseer pilot prepare        write a reviewable offline pilot bundle from an explicit JSON
                            spec (`--spec FILE --output DIR`). Does not run the target or
                            call vendors. See examples/pilot/README.md
oseer doctor               what is installed, authenticated, and misconfigured
oseer do "<goal>"          the whole workflow: isolation (Orca), a task, the loop; stops
                            before a human. --project DIR --scope NAME --in-place --dry-run
                            --init-repo --draft-only --goal-file FILE --quiet
                            --prepare off|auto|always (default off)
                            --mode quick|bug|task|refactor (written into a drafted
                            contract only)
oseer validate <task>      check project.yaml, the task, the profiles and the policy
oseer gates <task>         preflight and machine gates, no vendors and no cost
oseer visual-qa <task>     start the preview, screenshot, assert control visibility
oseer role <role> <task>   one role; --dry-run spends nothing
oseer run <task>           the whole loop; stops before a human
                            --continue <run-id> carries a recorded decision forward
                            --prepare off|auto|always records the mode `oseer do`
                            had in force (does not dispatch a planner)
                            --no-orca-gate does not mirror the pending decision
                            into Orca
                            --wait-for-gate N  after the loop, wait up to N minutes
                            (1..1440) for a published Orca gate and import the
                            answer. Imports one decision and exits; never starts,
                            retries or continues a run. Skipped when no gate was
                            published, with the reason named in the output
oseer ledger               a table of runs: verdicts, cost, time, findings.
                            Default is local `.oseer/runs`. `--global` reads the
                            home corpus from outside a repository, filtered by
                            project identity (`--project-id`, or the identity
                            already recorded). Omitting both reports measurements
                            whose project identity is unknown. `--import PATH`
                            copies selected local runs or archives through the
                            same allowlist. Incomplete sources mark the report
                            incomplete rather than stating exact spend.
oseer report <run-id>      one run joined: stages, vendors, cost, tokens, screenshots,
                            changed files, the human decision, and `next_step` when
                            the summary has one. --text prints a next-step block
                            (kind, sentence, numbered commands, edits, consequences,
                            findings with suggestions) in place of the one-line
                            `safe_next_step` for summaries that have `next_step`
oseer status [run-id]      pending and resolved human decisions
                            --worktrees lists pending decisions across every
                            worktree of this repository. `status <run-id>` includes
                            `next_step` from that run's summary when it exists
oseer approve <run-id>     record a decision; never lands changes.
                            Must be run from the worktree the run lives in.
                            Outside an Overseer project the code is
                            `not_a_oseer_project`, not `unknown_run`.
                            --from-orca takes the answer from the Orca decision
                            gate the run published, so a decision can be made
                            from another machine or a phone
                            --wait-minutes N  with --from-orca, poll up to N
                            minutes (1..1440) while the gate is `pending` or
                            unreadable, backoff 5s then ×1.5 capped at 10s.
                            Every other failure (`no_orca_gate`, `stale_decision`,
                            `gate_resolution_unmapped`, `orca_lifecycle_unreadable`,
                            `candidate_changed`, a decision already resolved)
                            fails on the first poll. A deadline exits 1 with
                            `gate_pending`, waited_seconds, polls, last_error and
                            next_step, and changes nothing on disk. No answer is
                            never accept or reject. The wait imports one decision
                            and never starts a run
                            --decision waive --finding <ID> closes a failure stop
                            whose open P1s are all contract_gap. Records
                            contract_gap_waived and contract_gap_waiver, lands
                            nothing, starts nothing. Refused for a product
                            defect, for a stop that still has one (the run-wide
                            finding registry, including an open or reopened P1
                            another reviewer filed), and when
                            --finding is omitted; the decision stays pending
oseer land <run-id>        plan (and with --commit/--push/--pull-request, carry out) the
                            commit and request for an accepted run. Merges nothing
```

`oseer do` is the command an operator runs. Everything else is a piece of that loop. A goal
plus a project; the blast radius is not guessed (`--scope`, or the single scope in
`project.yaml`). Isolation is `orca worktree create`; Overseer never calls `git branch` itself.
`--in-place` is for a throwaway repository without Orca. Nothing is merged.

`oseer doctor` is the answer to "I cannot tell whether the machine half works on my box". It
checks Java, the project contract, profile and policy loading, and Orca availability
separately, and reports `argument_encoding`.

`oseer gates` costs nothing: it is how you confirm a project is connected at all without
starting a single agent.

`oseer profiles --verify` runs the profile's own `verification.probe`, saves the transcript
to `~/.oseer/verification/`, prints `what_to_check`, and stamps `verified_on` when the probe
passes. The field records a fact the tool can check — this probe ran on this date and passed —
which is what the resolver needs: nothing is dispatched whose flags have never been executed.

It was once described as a human judgement, that somebody had read the transcript. Nothing
enforced that and nothing could, and a stated guarantee the tool cannot hold is worse than a
plain fact. Read `what_to_check` anyway: it is where an operator learns which envelope key
carries the answer and whether a cost is reported at all. What protects the repository is
invariant 6, not this date.

`do` and `run` narrate their stages on stderr while they work; stdout stays a single JSON
object. `--quiet` turns the narration off.

---

## 5. The loop

```
preflight → implement → machine gates → [fix ≤ N] → independent review → [fix ≤ N]
          → browser harness → [fix ≤ N] → visual role → [fix ≤ N] → human
```

Properties that are there on purpose:

1. **Nothing is merged.** The last action is writing a summary and a verdict of `human_gate`
   or `human_escalation`. Acceptance is the only step that treats an agent's output as
   trusted.
2. **Routing is code.** Whether to repeat a fix, whether review is needed, which vendor fills
   a role — decided by counters and exit codes. No model is asked about any of it.
3. **Every attempt leaves evidence.** The exact prompt sent, the raw vendor output, the
   machine report, and the text the implementer received when the work came back.
4. **The tester has eyes, and they come in two layers.** The lower layer is the harness: a real
   headless browser over CDP that locates an element by `text=` / `css=` / `testid=` /
   `role=`, checks visibility, focus, the reaction to a click or a named key (`press=KEY`),
   and the absence of console errors, and saves a screenshot. It knows nothing about any
   particular project. The upper layer is the
   `visual_qa` role: a model that receives the screenshots as **attachments** rather than
   filenames (`attachments.flag`, `-i` for codex), and answers only what a machine cannot
   measure — clipped text, overlap, a collapsed layout. The role is enabled in the policy and
   is off by default: the harness is the floor, and paying for a look is the operator's call.
   Where no harness can drive the application, a stage declared `evidence: agent` lets the
   role take its own screenshots through the MCP servers its profile names; Overseer verifies
   the files it lists exist inside the run's evidence, hashes them (`image_evidence`), and
   refuses a verdict that lists none as `visual_qa_no_evidence`. What a picture shows is not
   verified by Overseer; the profile's probe is where that is proven.
5. **A visual failure returns to the implementer**, like a failed gate or review, under the
   same attempt limit. `visual_qa_unavailable` and `visual_qa_port_occupied` are the
   exceptions: an implementer can fix neither a missing browser nor somebody else's server on
   the port.
6. **A spent subscription is not the same as failed work.** An ordinary error is correctly
   returned to the same vendor along with the failure text. An exhausted quota cannot be: the
   next call refuses identically, and the loop spends the rest of the budget establishing
   that. The role switches to the next eligible vendor, the exhausted one is excluded for the
   rest of the process, and both attempts stay in the report. The budget counts vendor calls
   rather than roles — otherwise a switch would route around the limit.

None of this is distinguishable by exit code: Codex returns `1` both for an exhausted quota
and for a typo in a flag. The decision is made from the vendor's own wording, and the evidence
records which phrase in which channel triggered it — so that a misclassification can be read
rather than inferred from behaviour.

---

## 6. How Conductor and Orca fit in

```
Overseer      domain workflow, gates, safety, evidence, metrics, decisions
Orca        worktrees, agent hosting, dashboard/mobile, terminal and human interaction
Conductor   optional external workflow adapter; not part of the primary path
```

Neither Conductor nor Orca knows a vendor's name. Overseer writes `decision.json`; Orca may
show the wait; Conductor may wrap the same command with an outer timeout and an external
gate. The cut is [`docs/adr/0001-layer-split.md`](../docs/adr/0001-layer-split.md).

**The Orca objects a run owns are written down.** `.oseer/runs/<run-id>/orca.json` records the
Run, task, dispatch and coordinator identities before the worker is started, plus the
read-only fingerprint taken at that moment. A Overseer process that is killed while a worker is
running can therefore be started again: it attaches to the same dispatch instead of opening a
second agent in the same checkout. Two guards, because they fail differently — the record
answers "is my worker still there", and an `orchestration worker-list` scan answers "does
anybody's worker hold this worktree", which is the question that still has an answer when the
record was never written. Neither may read "cannot tell" as "no": an unreadable record, an
unreachable census or a dispatch Orca will not describe is `role_orca_lifecycle_unaccounted`,
and a live worker in this worktree is `role_orca_worker_active`.

**A pending decision is mirrored to Orca as a decision gate, and the mirror decides nothing.**
The run publishes its question with Overseer's own options and stores the gate id, the decision's
version token and the candidate fingerprint. `oseer approve --from-orca` admits the answer
only if it maps exactly onto one of those options, only while the pending decision has not
moved, and — for an acceptance — only while the candidate fingerprint still matches. This is
not defensiveness about Orca: measured on 1.4.196, `gate-resolve` takes free text rather than a
declared option, and re-resolving a settled gate replaces the answer. Both are reasonable for a
primitive that coordinates agents, and neither may reach an authorization record. `decision.json`
stays the only decision.

`--wait-minutes N` on that same command (and `oseer run --wait-for-gate N`) polls while the
gate is pending or unreadable, then runs the same validations on the answer that is finally
imported. The wait never starts, retries or continues a run. A deadline is `gate_pending`
with the decision file unchanged; silence is not an accept or a reject.

A Conductor node, when one is used, looks like this:

```yaml
  - name: task_loop
    type: script
    command: oseer
    args: ["run", "{{ workflow.input.task }}", "--json"]
    timeout: 7800          # strictly greater than oseer's internal limit
```

**The nested-limit rule.** The outer one must be strictly greater than the inner one:

```
Conductor node timeout  >  oseer wall clock  >  vendor limits (--max-turns, effort)
```

Whichever limit fires first decides whether you are left with evidence. If Conductor fires,
the process is killed, the ledger is not written and the reason is unknown. If oseer fires,
you have `role_timeout`, a duration, a cost, and confirmation that the tree was not touched.

---

## 7. Prompt substitutions

Available in any role prompt template:

```
{{task_id}} {{run_id}} {{goal}} {{risk}} {{project}}
{{base_ref}} {{diff_base_commit}}
{{scope_paths}} {{checks}} {{acceptance}}
{{contract_path}} {{prompt_file}} {{schema_json}} {{schema_pretty}}
{{context}} {{context_path}}          — the machine refusal or findings on a work return
{{screenshots}}                       — absolute screenshot paths; for visual_qa
{{visual_scenarios}}                  — what the harness was told to check
{{changed_files}}                     — the paths changed since the diff base, resolved
{{evidence_dir}}                      — where a self-acquiring visual role saves its screenshots
```

In `args:` additionally `{{model}}`, `{{effort}}`, `{{mcp_config}}` (the profile's MCP
configuration, resolved to an absolute path) and `{{evidence_dir}}`.

`{{changed_files}}` exists because a prompt must not depend on tools the profile may not have.
The reviewer template used to name `git diff` and `git ls-files` as the way to find the diff,
and a read-only profile whose tool grant is Read/Grep/Glob cannot run either: one measured
review spent 16 of its 74 tool calls being refused for following that instruction, and then hit
its turn ceiling. Overseer can always run git; the model may not be able to.

Additionally available in a profile's arguments: `{{prompt}}`, `{{prompt_file}}`,
`{{schema_json}}`, `{{repo_root}}`, `{{run_id}}`, `{{task_id}}` and `{{model}}`.

---

## 8. Invariants the tool must hold

This is what the conformance suite checks. Every item is a defect that has already been found.

1. The blast radius is computed from `git merge-base HEAD <base_ref>`, not from the branch
   tip. Otherwise, after a `git fetch`, somebody else's upstream commits get attributed to the
   task.
2. The task contract is hashed at preflight and re-checked after **every** acceptance command.
   An acceptance command is arbitrary shell and can rewrite the commands that follow it.
3. Every process launch must terminate: after a kill, a grace timer and a forced resolution. A
   killed process whose grandchildren still hold the pipe never produces a `close` event.
4. A report is always written, failures included. An operator must never be left without
   evidence.
5. The human gate fails closed: `reject` is the first option, because that is the one
   automation will select.
6. A read-only role is checked by the **content** fingerprint of the tree, not by a list of
   paths: in an already-dirty tree, editing an existing file does not change the path list.
7. A vendor's permission flag is never a guarantee. The guarantee is the check afterwards.
8. An artifact that fails its schema is not written.
9. Skip an unverified profile rather than attempting to run it: a vendor whose binary is not
   found is excluded by the resolver rather than failing in the middle of the loop. The reason
   given names exactly what was checked — the probe establishes the binary's presence and knows
   nothing about a subscription.
10. A spent subscription is not returned to the same vendor. It is classified apart from an
    ordinary failure, the role switches to another vendor, and the exclusion lives in process
    memory — not in a file that would leave a vendor disabled after its quota reset.
11. A visual check may not silently measure the wrong application. If something is already
    answering on the URL and the task declared its own `start`, the run is refused: Overseer
    cannot tell its own server from a forgotten stranger's, and one such run has already
    happened — the harness photographed an unrelated SvelteKit app on 127.0.0.1:4173.
12. The declared viewport must match the one the CSS saw. Mobile emulation without a
    `<meta name="viewport">` lays the page out at 980px, and a report saying "700x400" would be
    a lie.
13. A goal in any language reaches the contract intact or does not reach it at all. The JVM
    decodes argv through `sun.jnu.encoding`; where that is not UTF-8, Cyrillic becomes `?`
    before `main` is entered and no JVM flag changes it — hence `--goal-file`, and hence a
    mangled goal being rejected rather than written into a contract.
14. A prompt that will not reach the vendor intact is not sent. A multi-line argument through a
    Windows `.cmd` shim loses everything after the first newline, including the flags that
    follow; the launch is refused before the call rather than paid for.
15. A declared `baseline_checks` set runs before the first vendor. Red is `baseline_failed`
    and zero vendor calls. The model does not decide whether that gate, or any later
    acceptance command, passed: exit code and timeout do.

---

## 9. What the tool deliberately does not do

- It does not merge, does not push, and does not call `git branch` or `git worktree add`.
  `oseer do` asks Orca to create a worktree; without Orca, `--in-place` only.
- It does not let a model choose the vendor.
- It stores no secrets: authentication stays with the vendor's CLI.
- It does not claim to cover paths ignored by `.gitignore` — Git does not see them, so neither
  does the check. This is stated in every ledger rather than hidden in documentation.
- It does not become a generic DAG engine, a distributed scheduler, a checkpoint framework,
  or a web/mobile UI. Those jobs, if they exist, belong elsewhere — see
  [`docs/adr/0001-layer-split.md`](../docs/adr/0001-layer-split.md).
