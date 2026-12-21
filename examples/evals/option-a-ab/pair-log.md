# Option A Paired A/B Observation Log

Fill in each row **at the time the pair completes** (an estimate written days later is not a
measurement). Write `unknown` where a vendor did not report cost or tokens — never write `0`.

## Frozen series metadata

- **Target repository:** `<project>`
- **Frozen AI Overseer commit:** `<sha>`
- **Frozen Orca version:** `<version>`
- **Planning/coding harness (Arm A):** GSD / Superpowers / BMAD / direct (`<specify>`)
- **Writer model/effort:** `<vendor/model/effort>`
- **Independent reviewer model/effort:** `<vendor/model/effort>`

## Pair table (target: 3–5 pairs)

| Pair | Date | Base SHA | Task summary | Order | Arm A (`option-a-judge`) op min / elapsed / calls / known \$ / unpriced / outcome | Arm B (`oseer-do`) op min / elapsed / calls / known \$ / unpriced / outcome | P1 defects caught by judge/reviewer | Tool-friction stops (A vs B) | 2-week escaped defects |
|---|---|---|---|---|---|---|---|---|---|
| `pair-01` | | | | A → B | | | | | |
| `pair-02` | | | | B → A | | | | | |
| `pair-03` | | | | A → B | | | | | |
| `pair-04` | | | | B → A | | | | | |
| `pair-05` | | | | A → B | | | | | |

## Rules that keep the measurement honest

1. **Wait time at the human gate is not `operator_minutes`.** Count writing the goal, steering,
   answering stops, editing config, and hand-fixing what remained.
2. **Stopped or failed runs stay in the table.** Do not drop noisy failures.
3. **Mid-trial Overseer patches count as a tool-friction failure** of that frozen build — record
   the minutes spent patching Overseer instead of shipping the target task.
4. **Never count an unpriced call as `\$0.00`.** Keep known USD and `unpriced_calls` side by side.
