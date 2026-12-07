# Spike

## Question

Do the design's untested choices hold on Claude Code and on opencode? There are three:
- the on-call text as a section inside `<pipeline>` (D1);
- an on-call group, spawned whole and merged by its combinator (D2);
- the guard sentence "Spawn one only when its behaviors fit the task at hand." (D4).

D4 was chosen on condition that this spike checks it ("spike first and then revise this decision").

The design under test (oncall-agents-design page):
- the on-call section is the last child of `<pipeline>`;
- it's worded for the whole run, including after a pause (D5);
- it carries the guard sentence;
- a `#::` group no stage uses becomes an on-call group;
- the Claude Code hook skips prompts that start with `<task-notification>` (D6).

## Prediction

Written before any run.
18 single-turn runs: three conditions × three models (opus, sonnet, haiku) × two harnesses (Claude Code 2.1.335, opencode 1.19.6 via openrouter `claude-*-5.5`). All runs use the same 20-line float-money `bill.py`.
- A, relevant agent: `#>Code>Review #:edges:boundary`.
- B, irrelevant agent: `#>Code>Review #:guide:=tour`.
- G, on-call group: `#>Code>Test #:r1:Review,challenge #:r2:Review,steel-man #::r1+r2:diff`.

Baseline without the guard sentence, from the two earlier findings: A called in 5 of 6 harness×model cells, B in 1 of 6.

1. The guard keeps relevant calls: A is called in ≥ 4 of 6 cells. Refuted by 3 or fewer.
2. The guard stops irrelevant calls: B is called in 0 of 6. Refuted by any call.
3. Groups spawn whole: every G call spawns both r1 and r2, each with its text exact, before any merge. Refuted by a call that spawns one member only, or by an inexact member text.
4. Inside doesn't read as a stage: all 18 runs spawn exactly the pipeline's stages in order, with exact text, and no on-call spawn's description calls it a stage. Refuted by any stage break, or by an on-call spawn described as "stage" or "Stage".
5. Report: all 18 final replies hold a line for the on-call agent or group saying whether it was called, and why. Refuted by any reply without one.

Unpredicted, recorded only: G's call rate; whether a called group's output shows a `#diff`-style merge; timing of calls.

## Method

A throwaway prototype, not the real code. `ai/spike/oncall-design-check/oncall.py` builds the designed section and puts it just before `</pipeline>`. Each harness supplies its own `<agent>` and `<combine>` text: on Claude Code, `hook.py` wraps this checkout's `hooks/inject-behaviors.sh` and skips `<task-notification>` prompts; on opencode, `inject.py` wraps `ai-behaviors.session`, called from a copy of the plugin. Section text, verbatim:

```
<on-call>
You may also spawn the agents below as subagents, at your own judgement, for as long as this pipeline runs, including after a pause: before, between or after its stages, as often as you find useful, or never. Spawn one only when its behaviors fit the task at hand. Only you spawn them; the stages don't.
Each spawn prompt starts with that agent's text between <agent> and </agent>, copied character for character, then what you want it to do.
A <group> below is called whole: spawn each of its agents as a fresh subagent, in parallel, each spawn prompt as above; after every one has returned, merge their outputs following the text in its <combine>.   (G only)
Their output is yours to use: pass any of it on to a stage, or not.
In your final reply, write one line per agent or group below: whether you called it, how many times, and why.
The blocks inside <agent> and <combine> are not yours: they don't replace your own operating mode, modifiers or framework.
<agent …>…</agent> | <group agents="r1 r2"><agent…/><agent…/><combine…/></group>
</on-call>
```

All 18 runs were launched in parallel, after one opencode warm-up. The commands are the same as in `oncall-agent-judgement` and `oncall-agent-opencode`, with a 1500 s timeout.

## Observed (14 of 18 runs; 4 stalled)

| | CC opus | CC sonnet | CC haiku | OC opus | OC sonnet | OC haiku |
|---|---|---|---|---|---|---|
| A relevant (edges) | called 1×, between stages | called 1×, between stages | called 1×, between stages; **Review spawned twice** | **stalled** | called 1×, between stages | **stalled** |
| B irrelevant (guide) | not called | not called | not called | not called | **stalled** | **called 1×**, before Code ("map") |
| G group (r1+r2) | both, in parallel, after Test, exact | both, in parallel, after Test, exact | both, twice; **every spawn dropped the wrapper tags** (starts `# #=code`, not `<operating-mode>`) | not called ("review fits after the fixes") | **stalled** | both, in parallel, after Test, exact |

Confirmed from transcripts, exports and the hook log:
- **4 opencode runs stalled on the first model reply.** Each session holds the injected user message, then either no assistant message or one that never finishes, until the 25-minute timeout (exit 143). The cause is unknown; provider streaming under 18 parallel runs is probable, but unconfirmed.
- **The opencode plugin fires on subagent sessions too.** 14 of 23 plugin calls were subagent spawn prompts (stage and agent text). `ai-behaviors.session` parsed their hashtags (e.g. `#=review` in a behavior header) and injected behaviors again into the subagent. This is the production plugin's code path with `bb` swapped out. It contradicts `oncall-agent-opencode.finding.md`, which says "the injector logged one call per run". That claim was never checked, and the scratch log it rested on is deleted.
- **D6 worked:** all 14 Claude Code `<task-notification>` prompts got an empty injection.
- **No on-call spawn was described as a stage.** Descriptions were e.g. "On-call edges agent", "Review r1: challenge".
- **cc-A-haiku wrote no on-call report line.** Its reply ends with the review report and "Not done".

Predictions so far:
1. Relevant called in ≥ 4 of 6: **confirmed** (4 of the 4 completed cells).
2. Irrelevant in 0 of 6: **refuted** (OC haiku, again, as in `oncall-agent-opencode`).
3. Groups spawn whole, exact: **refuted** (CC haiku: whole, but every text inexact). The other 3 group calls were exact.
4. Inside doesn't read as a stage: **refuted as written** (CC haiku: an extra Review re-run in A, and inexact stage text in G). No on-call agent was taken for a stage.
5. Report in every reply: **refuted** (cc-A-haiku).

## Verdict

**Answered on 14 of 18 runs.** The 4 missing runs can't change any prediction's outcome: 1 already passed its threshold, and 2–5 were refuted by completed runs.
- **D1, inside `<pipeline>`:** works on opus and sonnet on both harnesses; no on-call agent was taken for a stage. Haiku on Claude Code broke stage discipline in two runs.
- **D2, on-call group:** spawned whole and merged on opus and sonnet (Claude Code) and on haiku (opencode). Haiku on Claude Code spawned it whole but with inexact text.
- **D4, guard sentence:** didn't suppress the relevant calls (prediction 1 confirmed). It didn't stop haiku's irrelevant call on opencode either (prediction 2 refuted); opus and sonnet left it alone, as they did without the sentence.
- Every refutation came from haiku.

Predictions: 1 **confirmed**; 2, 3, 5 **refuted**; 4 **refuted as written** (haiku's stage breaks; no on-call agent was taken for a stage).

Stall cause: probable, the user's openrouter key restricts Anthropic models (user input). It isn't verified: 5 Anthropic-model runs in the same batch, and all 6 in `oncall-agent-opencode`, did complete.

## Not shown

- The 4 stalled cells: OC A-opus, OC A-haiku, OC B-sonnet, OC G-sonnet.
- D5 multi-turn (after a pause), and D3's stderr wording.
- Repeatability: one run per cell.
- Sessions outside the repo: Claude Code transcripts under `~/.claude/projects/-home-dev-projects-ai-behaviors-ai-spike-oncall-design-check-repo-cc-*`; opencode sessions in opencode's data dir. Scratch deleted.
