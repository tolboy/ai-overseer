# Setup

AI Overseer is installed once. Each project you point it at gets only its own
`.oseer/project.yaml` and task files — never a vendor name, never a model, never a key.

Throughout this document, `<ai-overseer>` is the clone or the extracted portable
distribution, and `<project>` is the repository you want Overseer to work on.

## Requirements

| | |
|---|---|
| Java | 21 or newer. Building from source or producing an archive requires a JDK |
| Git | Any recent version |
| Node | Only for the browser harness (`scripts/visual-qa.mjs`). Standard library only |
| Browser | Only for the browser harness: Chrome or Edge, already installed |
| Vendor CLIs | Whatever you intend to use — `codex`, `claude`, `grok`, … Installed and signed in by you |
| [Orca](https://www.onorca.dev/download) | Optional. `oseer do` uses it for isolation when it is running, and shows the run on its board and mobile app. Without it, `git worktree` |

Nothing is downloaded at build time. If the build needs the network, that is a bug.

## 1. Install or build Overseer, offline

For a portable install, extract `ai-overseer.zip` and start with the
[first-run guide](FIRST-RUN.md). To build the archive from a source checkout, run
`sh package.sh` or `package.cmd` on Windows. The output is
`out/dist/ai-overseer.zip`. Rebuilding with the same JDK and sources produces
the same archive. On POSIX, launch it with `sh <ai-overseer>/bin/oseer` or make
the script executable.

For development from a source checkout:

```bash
cd <ai-overseer>
./build.sh
./test.sh
./bin/oseer --version
```

```text
cd <ai-overseer>
build.cmd
test.cmd
bin\oseer.cmd --version
```

Your installed JDK may be newer than 21; `javac --release 21` deliberately emits Java 21
bytecode so one build runs everywhere. Override the floor with `OSEER_JAVA_RELEASE` if you
have a reason.

Before going further, run the offline demo. It takes seconds, costs nothing, and proves the
machine half of the loop works on your machine:

```bash
./examples/demo/run.sh
```

## 2. Create your operator configuration

```text
<ai-overseer>/bin/oseer setup
```

This creates `~/.oseer/` and never overwrites a file that already exists:

```text
~/.oseer/
├ policy.yaml            which profiles may fill which role; rotation; failover; workflow
├ profiles/*.yaml        one vendor filling one role: command, args, quota signatures, model
├ prompts/*.md           the role prompt templates (implementer, reviewer, visual_qa, planner)
└ schemas/*.json         the JSON schema each role's artifact must satisfy
```

A `planner` prompt and schema are shipped next to the other three. The shipped policy does
not name the role; `oseer do --prepare auto|always` is how it runs, and only if a profile
declares it. The planner drafts; Overseer validates.

Set `OSEER_CONFIG_HOME` to put this somewhere other than `~/.oseer`. Note that this is
**not** `OSEER_HOME`, which the launcher scripts use for the installation directory — the two
were once the same name, and the collision silently pointed `oseer setup` at the repository.

The shipped profiles are examples. Review the role selections with `oseer profiles`
and verify the ones you intend to use.

## 3. Verify each profile before you let it run

A profile is not released by the resolver until its own probe has run and passed:
`verification.verified_on` is the date that happened. Changing which vendor fills a role is an
edit to these files plus one command.

```text
oseer profiles                                       what loads, what is eligible, and why not
oseer profiles --verify grok-review                  run this profile's probe; stamp it if it passes
```

`--verify` keeps the transcript and prints `what_to_check`. Read it: that list is where you
find out which envelope key carries the answer, whether the vendor opens an interactive prompt,
and whether it reports a cost at all. The date does not claim you read it — it once did, and
nothing enforced that. What it can enforce is `verification.expect`: a substring the probe's
output has to contain, or nothing is stamped. Use it whenever the probe asks a question with
a known answer; a headless CLI whose file read was silently refused exits 0 with an empty
reply, and exit code alone would have stamped it.

**Do the implementer last, and do it deliberately.** It is the only role with
`read_only: false` — the only one that writes to your worktree, and the one whose profile
carries whatever auto-approval flag its vendor needs. Run its probe standalone, then
`oseer role implementer <task> --dry-run`, and only then let the loop drive it. What protects
the repository is not the date: it is the fingerprint taken around every role.

## Changing the roster

`oseer roster` prints which profile fills which role, and the workflow those roles run in,
without opening the files. JSON is the default; `--text` is a table.

```text
oseer roster
oseer roster --text
oseer roster set reviewer --profiles grok-review,claude-review --strategy rotate
oseer roster model grok-review --model grok-4.6 --effort high
```

`set` rewrites only the `profiles:` line (and `strategy:` if you pass it) under that role in
`policy.yaml`. Comments, spacing and the rest of the file stay as they were. A copy is written
first as `policy.yaml.before-roster-<timestamp>`. If the role is not in `roles:` yet, a block
is appended there rather than invented elsewhere.

Both edits validate the candidate in memory, take an exclusive per-file lock, check the
source SHA-256, save a backup, and atomically replace the file. Invalid YAML never reaches
the active file. `config_busy` means another Overseer editor holds the lock;
`config_conflict` means the file changed since the edit was prepared. Reload before retrying.
An unsupported atomic replacement fails with `atomic_replace_unsupported`, preserving the
active file. Backups remain available after a failed replacement.

For a delayed edit (including a future settings form), JSON `oseer roster` returns
`file_versions`, keyed by `policy.yaml` and `profiles/<name>.yaml`. Each digest belongs to
the exact bytes parsed for that report. Pass the relevant value to either write command:

```text
oseer roster set reviewer --profiles grok-review,claude-review --expected-sha256 <policy-hash>
oseer roster model grok-review --model <model> --expected-sha256 <profile-hash>
```

Successful writes return `before_sha256` and `sha256`. Without the optional flag, the CLI
still checks the version it read while preparing its own edit. A verification probe also
retains its source digest: an edit made during the probe prevents stamping the changed
profile. Verification stamps use the same atomic writer and save `*.before-verify-*`.

The small `*.oseer-write.lock` sidecar stays on disk; the OS releases its lock on exit or
crash. Do not delete it while writers are running. These guarantees cover one file at a
time and writers using this protocol. An external editor that ignores the sidecar can race
the last digest check and rename. Atomic replacement does not guarantee directory metadata
survives a power failure. A process killed before rename can leave a `.oseer-config-*.tmp`
file; the live configuration stays complete and the next edit can proceed.

`model` does the same to `profiles/<name>.yaml`. Changing the model invalidates
`verification.verified_on` — that date stamped a probe against the old model — so the line is
removed unless you pass `--keep-verified`. The command prints `verify_with` for
`oseer profiles --verify <name>`.

To change effort, profile or runner **for one run** without touching those files:

```text
oseer run level-bakery --effort review-second=xhigh --host review-second=orca
oseer do "…" --use look=claude-visual-qa-mcp
```

`--host <stage>=orca` runs that stage as an Orca worker, so Agent Dashboard can show
WORKING. It finds the profile you declared for that role and vendor with `runner: orca` —
the twin of your direct one — and uses that. It does not turn your direct profile into an
Orca one: `worker-start` forwards agent, model and effort and nothing else, so
`--allowedTools`, a Codex sandbox, a turn ceiling and `mcp.config` would all be dropped,
and the `verified_on` you earned on the direct channel would be carried onto one it never
probed. If the profile has none of those, it is hosted in place; otherwise the run refuses
before anything is paid and names the twin to write. Read-only is the worktree fingerprint
on both channels, as always.

Every overlay is checked against the roster before the first paid stage — a stage name this
workflow does not have, an effort the runner cannot deliver, a host that cannot travel — so
a mistyped flag costs nothing. `oseer run --dry-run` prints the resulting cast:

```text
plan  implement -> review -> review-second -> look
cast  implement      grok-implement        xai/grok-4.6
      review         codex-review          openai/gpt-5.2 high
      review-second  orca-claude-review    claude/opus max · orca   (this run only)
      look           claude-visual-qa-mcp  claude/opus
```

The same map may live on the task as `use:`, where a replan preserves it and
`--conductor` carries it into the inner run. Flags win over the task.

### Build the next run in the dashboard

Open `oseer dashboard` (or add `--open-orca`) and use **Следующий запуск**. Choose
an existing project task, then a profile for each role stage. Profile options expose
vendor, model, effort, runner and verification; the vendor filter only narrows this
list. Saved task `use:` is populated in the controls; clearing a field removes that
task pin and inherits the policy/profile. Effort accepts a
custom value, and the Orca placement option uses the same declared-twin rule as
`--host`. Mechanical stages have no profile controls; required readers stay governed
by the contract.

**Проверить состав и бюджет** resolves the effective cast, independence refusals,
minimum calls and repair reserves through the same TaskLoop code as the CLI.
Changing an input clears the result. Edits to policy, profiles, project/task YAML or
rotation invalidate the selected version and require a reload.

Copy the dry-run command first. It checks the remaining workspace and runtime
conditions without dispatch. The exported commands select this project and config
home, restore the shell context afterwards, and quote their arguments for the
server's platform shell (PowerShell on Windows, POSIX shell otherwise).
After settings checks pass, the form also offers a run command and a complete
merged task `use:` block. Replace the existing `use:` block when using that export.
Exported commands read current files: repeat preview and dry-run after editing them.

The budget editor covers vendor calls, USD threshold/strict cap, chain execution
minutes, repair rounds, call timeout and human-gate lifetime. Zero USD means no money
limit, as in the CLI; missing chain minutes or gate lifetime is unbounded. Empty
repair/timeout fields inherit the project. Strict-cap preview rejects missing bounds
and a ceiling below even the cheapest declared calls; actual dispatch still reserves
the selected/outstanding bounds and may refuse a later retry or fallback.

Preview shows a diff of the task file. **Apply в файл задачи** saves `use:` and budget
edits together, with a backup and atomic replacement. Changed budgets or removing a
stored pin require saving before CLI export: those changes cannot be expressed by
the invocation flags. The command always reads the current task file.

**Личные настройки по умолчанию** separately edits `policy.yaml` in the displayed
config home: ordered fallback profiles, first/rotate, per-role vendor-failure mode,
quota/vendor failover, stage switch limit, rate-limit retries/backoff and repair reserve.
Profiles expose vendor/model/effort/runner in their labels. Preview checks the policy
against the selected task; that task's `use:` still takes priority. Other projects
using the same home inherit the saved policy, and need their own preflight.

Each Apply is one file, never a multi-file transaction. It requires the exact reviewed
candidate hash and the same project/task, policy, profile inventory and rotation
revision. A changed file or concurrent edit returns a conflict/busy refusal, requiring
reload and a fresh diff. Untouched YAML sections remain verbatim; edited sections use
flow mappings and retain their comments ahead of the section. Backups preserve the
exact predecessor. External editors that ignore Overseer locks can race an optimistic
check; filesystem atomic-replace support remains required.

The form does not execute commands. Model variants come from declared profiles;
custom effort does not prove model support or receive a verification stamp. The
versioned `oseer roster` commands remain available for CLI edits.

### Follow a run in the dashboard

The **Runs** tab lists runs; the run id opens its timeline, also reachable as
`#run/<run-id>` in the address bar. The **Overview** tab links the latest and the still-open
runs. The timeline polls while a run has no summary yet and stops when it finishes.
Evidence links serve only files a stage wrote under its own directory, by an allowlist
(prompts, raw stdout/stderr, artifacts, gate and visual-QA reports, screenshots), with
the page token, without following symlinks, and with credential-shaped text redacted.
`/api/state` still carries no raw output.

### Start runs from the browser

`oseer dashboard` binds to 127.0.0.1 and serves a **Launch** tab (turn it off with
`--no-launcher`). Start the dashboard from the shell or launcher that exports your API
keys: the runs it starts inherit its environment and its `OSEER_CONFIG_HOME`.

1. **Target project.** An absolute path to the top of a git repository; **Check directory**
   shows the branch, HEAD, how many tracked files are modified and the task contracts.
   A subdirectory or a directory outside git is refused.
2. **What to run.** A goal (`oseer do`: task id, scope, risk, mode, planner preparation,
   `--max-role-runs`, `--max-cost-usd`, draft-only, in-place) or a task contract
   (`oseer run`, optionally `--continue` a run). Budgets of an existing contract are edited
   in its file under `.oseer/tasks`.
3. **Vendors and gates.** Leave each stage on the policy's choice or pin a profile and an
   effort for this run (`--use`, `--effort`); skip the Orca gate mirror if you want.
4. **Preview plan and estimate** runs the same command with `--dry-run` and shows its
   narration with the cast, the call bound and the estimate. A goal preview can create or reuse
   a worktree and write the initial project and task configuration. When a planner must draft the
   contract, the preview uses the inputs available before planning. Approve the preview and click
   **Start**. If HEAD, the policy, a profile or a task file changed since the preview, the dashboard
   asks for a fresh preview (`preview_stale`). A preview starts once.

The job list and the job view poll every two to three seconds: state, the stage running now
and its profile and vendor, elapsed time, reported cost, every step with failed attempts
(HTTP status and code) and failovers, and the redacted narration tail. **Cancel job**
sends SIGTERM (the engine records the cancel and releases its lease) and kills what is left
after 20 seconds. One job runs per project; the engine's own lease still refuses a second
writer. When a run stops for a person the job view shows the decision: pick an answer,
optionally **switch vendor for a stage** (the continuation runs with `--use stage=profile`),
and confirm continuing answers, since they can pay vendors. A run started elsewhere opens
with **Open run** by its id. A ready run can be landed: plan only, commit, or push / pull
request after a second confirmation.

The mutating endpoints (`/api/launch/inspect|preview|start|answer|land|cancel|attach`)
require the page token in `X-Overseer-Token`, a JSON body and the page's own origin; the
browser never sends a command line, only fields that are validated one by one. Goals travel
in a file, not on the command line. Job logs are under `<config home>/ui-jobs/<job>/`.

### Fallback vendors

**Roles and vendors → Fallback vendors** picks up to two profiles per role and what happens
when a call fails (inherit the policy, switch automatically, ask, stop). It writes
`api_fallback_profiles`, `fallback_standby: true` and the role's `on_vendor_failure` to
`policy.yaml`. Initial selection prefers eligible primary profiles. After an API network
error, timeout, rate limit, HTTP 5xx or truncated reply, the role can switch to a declared
fallback if verification, reviewer independence and budget allow. The editor refuses a
reviewer fallback from the writer's vendor. Startup warns when an unused standby fails its
model check. A transient check failure can be covered by an answering standby when the role
allows automatic failover and has room to switch. If the run stops, the Launch tab offers
the decisions available for that stop.

### Interface language and credential warnings

The header's language switcher sets English or Russian (cookie `oseer_lang`; the first visit
follows `Accept-Language`). Every string lives in the message bundles
(`MessagesEn`/`MessagesRu`), and the test suite fails if their keys differ. When the
dashboard's process cannot resolve a credential reference the roster needs, it warns on
stderr at start and in a banner; `oseer doctor` reports the same list as
`credentials_unresolved` (reference, connection, state, profiles — never a value).

### Choose a task mode

The **Следующий запуск** form has a **Режим задачи** select. It saves `mode:` into the
task file through the same reviewed diff and **Apply** as budgets, and a mode the task
cannot satisfy is explained in the preview instead. From the command line,
`oseer do "<goal>" --mode quick|task|refactor` writes the mode into the contract that
run drafts. For `bug`, supply a task contract with a `reproduce` command among its acceptance
checks. Existing contracts keep their declared mode. The select also offers `review` (read an
existing branch, change nothing) and `review-fix` (audit an existing branch, then fix what the
audit found); both need `prior_writers` in the task, and the preview says so when it is missing.
See [the specification](../spec/SPEC.md#oseertasksidyaml--a-task) for what each mode sets.

### Scan a new project first

`oseer init --scan` prints what `init` would infer — build system, check commands, scopes
and the files that led to each — as JSON, and writes nothing. It recognises package.json,
Gradle, Maven, Cargo, Makefile, Go modules and Python projects (pytest when the project
names it, otherwise unittest).

### Read results in the dashboard

**Аналитика результатов** reads local `evidence.jsonl`, task summaries and decisions.
Use task/run filters and **Обновить аналитику**. It shows vendor call success separately
from workflow readiness, review passage and human acceptance; price/token coverage;
call and recorded human-wait p50/p95; failover, observed same-profile rate retries and
requested backoff; requested/launch/reported settings; finding transitions; and stage
timelines. Model settings rows are descriptive, not a model-quality ranking.

The same ledger accounting reconciles journaled attempts and enclosing role summaries.
Only per-run calls are added; cumulative continuation counters remain context.
Explicitly uncharged attempts (workers fenced before the first vendor turn) are shown
separately and do not inflate vendor failures or unknown-price coverage. Older home
corpus records that omitted this flag cannot establish that distinction.
Unknown price stays unknown, and cost is labelled as a known subtotal when coverage is
partial. `closed` is a transition in blocking IDs, not proof of an independently
adjudicated fix. Missing infrastructure wait, actual backoff duration and escaped
defects are not inferred. Dry-runs are excluded. Missing call measurements, malformed
or skipped evidence display an incomplete-data warning. Reads are confined to the
project's runs directory and bounded to 2,000 directories, 20,000 events, 8 MiB per file
and 64 MiB total; raw transcripts, commands and private decision notes stay out.

A failure gate also offers `advance`: it closes this run and starts the next id of the same
task after you dealt with the blocker. The next run keeps this run's `--use`, `--effort` and
`--host` even though it does not keep the verdicts. `--no-start` records the decision and
prints the command instead, unless a process is already waiting on the gate: that waiter
starts the next run itself, and the command is not printed. If neither the contract nor the
tree has changed since the stop, `advance` refuses rather than spending a run id to reach
the same wall.

When the stop is `blocking_findings_remain` or `quality_exhausted` and every open
blocker is a `contract_gap`, the same gate offers `waive`:

```text
oseer approve <run> --decision waive --finding <id>
```

That closes the stop, writes `contract_gap_waived` on the ledger and `contract_gap_waiver`
on the report, and lands nothing. It does not start another run. It is refused when the
stop is not one of those two reasons — a continuation can restore an earlier contract
gap and then fail machine gates, and that inherited gap does not authorise the waiver —
when the named finding is not an open `contract_gap`, when any other open P1 is not one,
and when `--finding` is omitted. Open P1s are the run-wide finding registry, so a later
round that reports only a contract gap does not waive a product defect another reviewer
left open or reopened. A shared id does not either: a stage that reuses an id with a
different category or severity leaves the owner's record in place. A product defect
stays blocking.

A task may name checks a person already does by hand. A P1 `contract_gap` whose message,
expected, actual, scenario or suggestion contains one of those items is recorded as P2
(`severity_as_filed`, `advisory`) and does not stop the run:

```yaml
manual_verification:
  - "keyboard chord"
  - "hover"
```

`oseer setup` does not overwrite an existing `prompts/reviewer.md`. Copy the new grammar
paragraphs into it, or a reviewer that still has the old prompt can file the same P1.
A template that does not mention `{{acceptance_evidence}}` still receives that block at
dispatch: a review of an existing pull request can record the commands and CI result
below, and readers are shown them even from an older prompt.

```yaml
acceptance_evidence:
  commands: ["./build.sh", "./test.sh"]
  ci:
    source: "gh pr checks"
    summary: ["build   pass", "test    pass"]
    checks:
      - { name: build, conclusion: success }
      - { name: test, conclusion: success }
```

Overseer does not run `gh` or call GitHub. A P1 `contract_gap` that only says nothing
compiles or tests do not run is recorded as advisory when this evidence is real
acceptance. A gap about coverage still blocks. See the task spec for the conclusion set.

Set `OSEER_CONFIG_HOME` the same way every other command does if the configuration is not in
`~/.oseer`.

## Visual QA through the vendor's own tools (MCP)

The browser harness drives a page over CDP. It cannot drive a Unity scene, a Tauri window, or
a canvas that answers only to the application's own events. For those, the visual role can
bring its own camera: a profile that names the MCP servers the vendor may reach, and a workflow
stage that says the agent takes the pictures.

```yaml
# ~/.oseer/profiles/claude-visual-qa-mcp.yaml  (shipped by `oseer setup`, unverified)
mcp:
  config: mcp/visual.json          # the vendor's own format; Overseer hands it to the flag below
args: [..., "--mcp-config", "{{mcp_config}}", "--allowedTools", "Read,Glob,mcp__browser"]
capabilities:
  vision: { delivery: workspace_file, verification: required, acquires: true }
```

```yaml
# ~/.oseer/policy.yaml
workflow:
  stages:
    - { stage: look, run: role, role: visual_qa, when: [visual_qa_required],
        evidence: agent, on_fail: stop, on_findings: fix }
```

`evidence: agent` needs no `browser` stage and cannot also `sees:` one. Its scenarios are
instructions to the looking role — "play Bakery and photograph the hop" — not CDP locators.
Preflight does not ask `scripts/visual-qa.mjs` about them; that grammar is for the harness
stage, and applying it here is how a Unity look used to die as `visual_qa_contract_invalid`
for want of `testid=`. What Overseer adds is the same for every target: the role is told where
to save its screenshots (the run's `screenshots/` directory; `{{evidence_dir}}` in args if
the vendor wants it as a flag) and to list them in `screenshots_taken`; each listed file
must exist there and be non-empty, its digest goes onto the step row as `image_evidence`,
and a verdict that lists none is refused as `visual_qa_no_evidence` — no fix round, because
no implementer can make a model take a picture. The camera itself can be an MCP server
(Unity, a browser) or a desktop computer-use skill (`orca computer`) that can see the
window even when no engine MCP is configured. The configuration file's digest is recorded on the role contract. Overseer never reads
the file's format and never checks what a picture shows: that is what the profile's probe is
for, and the template's `verification.probe` asks the model to take one screenshot, open it
with its own read tool and name two words visible in it. Run that against **your** server, look
at `probe.png` yourself, and only then stamp `verified_on`.

Which server drives which target is your choice, and outside what this repository has tried:

| Target | What the profile's `mcp/visual.json` names | What the probe has to show |
|---|---|---|
| Svelte, React, plain browser UI | a browser-automation MCP server (Playwright- or DevTools-based) with a screenshot tool | the dev server's page, not `about:blank` |
| Tauri 2 desktop | a desktop-automation server that can focus the application's window and capture it; or the app's WebView through the same browser server when it exposes a DevTools port | the window, at the size the scenario names |
| Unity | an editor bridge exposing play-mode control and a screenshot or camera capture tool. Start from `examples/mcp/unity.json` (`http://127.0.0.1:8081/mcp`) and copy it to `~/.oseer/mcp/visual.json` | the scene in play mode, not the editor chrome. A task opts in with `visual_qa.required: true` and `evidence: agent`; that run skips the CDP harness. |
| Node.js services | usually nothing to look at; keep `visual_qa.required: false` and let the machine gates judge | — |

Grant the role only the server's tools and `Read`: it is read-only, and it does not need a
shell to take a picture. For `runner: orca` Overseer cannot hand the file to the worker; name
the servers in the vendor's own settings and keep `mcp.config` pointing at a copy so its digest
is still recorded. Before the first call the loop checks that the profile chosen for an
`evidence: agent` stage declares `acquires: true` (`visual_qa_unavailable` otherwise) and that
the configuration file exists (`mcp_config_missing`); `--dry-run` reports the same.

## The five-role loop

The shape this branch was built to run, written as policy — two planners, one writer, two
readers, every hand-back bounded:

```yaml
roles:
  planner:       { profiles: [claude-plan],      strategy: first }
  plan_reviewer: { profiles: [agy-plan-review],  strategy: first, require_independent_vendor: true }
  implementer:   { profiles: [grok-implement],   strategy: first }
  reviewer:      { profiles: [astra-review, claude-review], strategy: rotate,
                   require_independent_vendor: true }
  visual_qa:     { profiles: [agy-opus-visual, claude-visual-qa], strategy: first,
                   require_independent_vendor: true }
failover:
  on_vendor_failure: auto
workflow:
  stages:
    - { stage: implement,     run: role, role: implementer, on_fail: stop }
    - { stage: gates,         run: machine_gates, on_fail: fix, recheck_after_fix: true }
    - { stage: review,        run: role, role: reviewer, when: [review_required],
        on_fail: stop, on_findings: fix, recheck_after_fix: true }
    - { stage: review-second, run: role, role: reviewer, when: [review_required],
        on_fail: stop, on_findings: fix }
    - { stage: browser,       run: visual_harness, when: [visual_qa_required],
        on_fail: fix, recheck_after_fix: true }
    - { stage: look,          run: role, role: visual_qa, when: [visual_qa_required],
        sees: browser, on_fail: stop, on_findings: fix }
```

A call that returns no artifact — a dropped connection, a timeout, a permission refusal, an
unreadable answer — stops the role unless the policy says otherwise. `failover.on_vendor_failure`
is `confirm`, `auto` or `stop`, and the default is `stop`. `auto` hands the role to the next
profile that still satisfies `require_independent_vendor` and records `role_failover`. A finding,
a red gate and a rejection are verdicts and never take this path. `failover.max_per_stage`
(default 1) is how many times one dispatch may switch. A role may set its own
`on_vendor_failure`; omitting it inherits the policy.
`failover.subscription_to_same_family_api` defaults to `never`, so a grok, codex, or claude
CLI is not replaced by a paid API of the same family. `failover.on_pinned` defaults to
`stop`, so a stage passed with `--use` does not take a vendor-failure failover unless you
set `confirm` or `auto`. A spent subscription still follows `on_quota_exhausted`.

`limits.stall_seconds` is how long a call may sit with no new progress. Direct CLI roles
default to 300 seconds; `0` turns the bound off, and an explicit value keeps it. Progress is
raw stdout and stderr, and for a Grok CLI also its session tree
(`~/.grok/sessions/<encoded-cwd>/updates.jsonl`): that CLI can write nothing to the pipes
for the whole call while still working. API calls stay off unless you set the key, because
they use `stream: false` and a healthy review can return its first byte only when it is
done, after several minutes. The stop is `role_stalled` and can fail over under
`on_vendor_failure`. The wall clock still wins when it expires first.

After a `role_timeout` or `role_stalled` on a writer, the next vendor starts from the
tree as it was at the beginning of that dispatch, not from the half-finished diff. The
partial patch is saved under the run's `raw/` directory. Set `failover.continue_partial:
true` to keep the previous handover (the successor is told to finish the leftover edits).
A spent subscription still hands the tree over: that work may already be the product.

Two reviewer stages are a second opinion, not the same profile twice. After the writer is
known, a later reviewer stage skips a profile that already judged this candidate if another
eligible vendor remains; if none remains, the stage is skipped as `second_opinion_unavailable`
rather than labelled a rotation. Put a third verified reviewer (for example `grok-review`) in
the reviewer roster so a writer failover still leaves two independent readings.

API transport failures additionally require `roles.<role>.api_fallback_profiles`, an ordered
subset of that role's `profiles`. It is empty by default. Only network, timeout, rate-limit
and provider failures may use it; auth, identity, cancellation and configuration errors stop.
Fallback order ignores roster rotation and retains all verification, independence and budget
checks. See [ordered API fallback](API-CONNECTIONS.md#ordered-role-fallback) for configuration
and continuation behavior.

The look stage is that same path. List a second `visual_qa` profile, as `agy-opus-visual` then
`claude-visual-qa` above, when the first account can be refused for where it is running. A
403, `PERMISSION_DENIED`, "not eligible", or "not available in your location" is
`vendor_unavailable`: a vendor failure, not a verdict on the work. With `on_vendor_failure: auto`
the next independent `visual_qa` profile runs and the ledger records `role_failover` with that
cause. The refused profile is skipped for the rest of that process, so a later stage does not
pay for the same refusal; a different profile of the same vendor is not skipped. The default
`stop` does not switch. The exclusion lasts for the process that learned it. A later
`oseer run` starts clean.

`oseer do <goal> --prepare always` runs the planner, then the plan reviewer over the compiled
contract. The reviewer is told which workflow stages will judge the candidate. Blocking
findings send the planner back once, including when a contract file was already on disk so
it could carry budgets: the planner has already replaced that file's body, and the redraft
keeps the operator's blocks. A second objection stops as `plan_review_findings_remain` with
a decision, a report and the preparation spend. The implementer writes; the first
reviewer stage takes the first profile of the rotation and the second stage the second, on
every run; each reader's blocking findings go back to the implementer under
`max_fix_attempts`, and `recheck_after_fix` on the first review means a repair made for the
second reader is read again by the first. The run ends at the human gate. Profile names are
yours: `oseer roster` shows what fills what. Nothing here has run live yet; `--dry-run`
prices it without dispatching anyone.

## 4. Connect a project

From the root of the target repository:

```text
<ai-overseer>/bin/oseer init --base-ref origin/main
```

Use `--base-ref HEAD` only for a local repository with no long-lived remote ref; otherwise
name the reviewed base such as `origin/main`. The command creates:

```text
<project>/.oseer/project.yaml
<project>/.oseer/tasks/<task-id>.yaml
<project>/.oseer/runs/.gitignore
```

Run evidence is never part of the product: `runs/.gitignore` ignores everything in it, and
`init` (and every run reservation) adds `/.oseer/runs/` and `/.oseer/batches/` to the repository's local
`info/exclude`, shared by all linked worktrees and never committed. `git status` and
Git-driven tools then skip it. A repository
that committed `.oseer/runs/.gitignore` from an older `init` (it un-ignored `*.json` and
`*.jsonl`) has to replace that file's content with `*` and `!.gitignore`: a `.gitignore`
inside the folder takes precedence over `info/exclude`. A linter that reads only its own ignore file (`prettier
--check .` reads the root `.gitignore`/`.prettierignore`) still needs `.oseer/` there, or a
gate scoped to the product paths.

`init` recognises npm, a Gradle wrapper, Maven, Cargo and Make, and writes a conservative
starter contract. **Its inferred check commands are a review starting point, not policy** —
read every one and replace the placeholder goal. A directory with files but no recognised
build system is refused rather than given a guessed command: a guessed gate fails for reasons
that have nothing to do with the task.

Do not copy Overseer's own `.oseer/` into a project. That directory describes Overseer itself.

Then run the cheap checks, before spending anything on an agent:

```text
<ai-overseer>/bin/oseer validate <task-id>
<ai-overseer>/bin/oseer gates <task-id> --run-id <run-id>
```

Both must run with the target project as the current directory.

### Several runs at once

`oseer batch runs.yaml` starts one `oseer run` per entry, up to `parallel` at a time, under one
shared call ceiling, and prints one joined report:

```yaml
version: 1
parallel: 2
max_role_runs: 12          # shared by every run in the batch
runs:
  - task: review-pr-8
    project: ../wt-pr8     # relative to this file
  - task: review-pr-9
    project: ../wt-pr9
    base_ref: origin/pr-9
```

A run starts only when its task's own `max_role_runs` fits in what the batch has left, and
gives back what it did not spend, so the batch never exceeds its ceiling. Runs never wait on
the human gate; each one's decision is waiting in the dashboard and in `oseer status
--worktrees` as usual. The report is also kept in `.oseer/batches/<id>/batch.json`. Like run evidence, that folder
is runtime output: it is excluded from Git and from the contract snapshot, so a batch run
from inside a project does not trip `contract_mutated` or a reviewer's read-only check.

## 5. Isolation

`oseer do` and `oseer run` cut a worktree from the branch you are actually on, so the loop
never writes to your working checkout. Two backends, one guarantee:

| | |
|---|---|
| `git worktree` | The default. Needs nothing you do not already have. The checkout goes in `<repo>-worktrees/<name>`, beside the repository rather than inside it |
| Orca | Used automatically when Orca is running. The worktree appears on its board and its mobile app, which is the reason to prefer it |

`--isolation git` or `--isolation orca` settles it explicitly. Asking for Orca when Orca is down
fails rather than quietly substituting the other: asking for a backend is a statement.

A fresh `git worktree` has none of what your checks need — an npm project has no
`node_modules` — so declare it once in the project contract:

```yaml
setup:
  - "npm ci"
```

That runs only in a worktree Overseer made, and only when it is new. Orca runs the repository's
own setup when Orca made the checkout, so this is not read then.

`--in-place` skips isolation and lets the implementer edit the tree you are standing in. That
is the whole difference; decide accordingly.

`do` and `run` isolate. If you are already standing in a worktree, or continuing a run whose
evidence is in this tree, `run` joins it rather than cutting another. `role`, `gates`,
`visual-qa`, `report`, `status`, `approve` and `land` work in whatever directory you are
already in — including a worktree Overseer made.

A fresh repository needs one commit before Git can create worktrees from it.

A worktree bounds where the writer edits, not what the vendor process can reach. A direct
`vendor: grok` role is launched with `--sandbox workspace` (a writer) or `--sandbox read-only`
(a reader) unless its profile already passes `--sandbox`, and with `--deny mcp__*` unless the
profile declares its own `mcp.config`, so the MCP servers in your `~/.grok/config.toml`, Claude
and Cursor files are not callable from a role. `--sandbox off` in a profile is refused as
`role_sandbox_disabled`. Grok has no sandbox on Windows: there the flag is skipped, the role's
evidence records `sandbox_profile: unavailable`, and the worktree is the only boundary. The
Grok CLI still starts the user-scope servers it is configured with; they are only uncallable.

**On Windows, if Orca and your vendor CLI run under different local identities**, Git will
refuse to operate on the checkout until you add one narrow trust entry:

```text
git config --global --add safe.directory C:/absolute/path/to/project
```

Add the specific repository. Never use `safe.directory=*`.

## 6. Non-ASCII goals on Windows

The JVM decodes command-line arguments using `sun.jnu.encoding`. Where the ANSI code page is
not UTF-8 — the ordinary Windows default — every Cyrillic character in an argument becomes `?`
before `main` runs. `-Dsun.jnu.encoding=UTF-8`, `JDK_JAVA_OPTIONS` and `chcp 65001` do not
change it.

Two things that work:

```text
oseer do --goal-file goal.txt --project <project> --scope ui
```

or enable Windows Settings → Time & language → Language & region → Administrative language
settings → "Use Unicode UTF-8 for worldwide language support", which makes the ANSI code page
65001 and fixes it for every program.

`oseer doctor` reports this under `argument_encoding`, and `oseer do` refuses a mangled goal
rather than writing question marks into a contract.

## 7. Conductor, if you use it

Conductor is optional. `conductor/gates.yaml` is the
executable outer workflow: its required `project_dir` input points at the target repository,
and the compiled Overseer classpath is resolved relative to the workflow file.

The division is deliberate. Conductor owns the outer timeout and the native fail-closed human
gate; Overseer owns contract linting, machine gates and the bounded role loop. Conductor does
not duplicate the role DAG — two competing resume/retry state machines would be worse than
either.

Conductor's own workflow currently exercises only the machine nodes. The visual leg is not
enabled there, and this repository does not claim otherwise.

On Windows, Conductor may require `PYTHONUTF8=1` before validation or execution.

## 8. Checking your setup

```text
oseer doctor
```

reports the Java runtime, which profiles load and which are eligible, the effective workflow
chain, Orca readiness, and `argument_encoding`. It is the first thing to paste into a bug
report.

`user_config.profile_warnings` names profile settings that run but make a run less
predictable: `model_unset` (no `model:`, so reports show the model as unknown),
`command_not_on_path` (a bare `command` this process cannot find) and, at level `info`,
`command_path_relative` (a bare `command` this process finds, which a process with another
PATH may not). Pin an absolute path to clear the last two.

`verified_on` records that a probe passed on a date, not that the CLI starts today. To ask:

```text
oseer doctor --live                         # <command> --version for each CLI profile, 15 s each
oseer doctor --live --probe --profile grok-review   # the profile's own verification.probe
```

`--live` runs each distinct CLI command once with `--version` (no prompt, no model call),
reports `ok`/`failed` per profile under `live.profiles`, and turns `ok` false only when a
profile the policy routes to fails. `--probe` runs each declared `verification.probe` (a
real, minimal call through the vendor's own CLI) instead, bounded by `--live-timeout`
(default 180 s); it never stamps, and its transcript goes to `~/.oseer/verification/live/`.
API, harness, local and Orca profiles are listed as `skipped` and never called; registered
credential variables are removed from the child's environment and output is redacted.
