# Spike

## Question

When a pipeline's block is followed by an `<on-call>` block that offers one agent "at your judgement", does Claude Code's main agent call that agent sensibly — when it fits the task, not when it doesn't — relay its text exactly, and still run the pipeline as written?

The framing under test (oncall-agents-frame page, Q1–Q4):
- a `#:` agent no stage names becomes on-call;
- the main agent may call it any time in the prompt, any number of times, or never;
- the main agent decides what to do with its output;
- the final reply has one line per on-call agent: called or not, and why.

## Prediction

Written before any run.
Six single-turn runs: two conditions × three models (opus, sonnet, haiku), pipeline `#>Code>Review` on a 20-line `bill.py` with float-money bugs.
- Condition A, relevant agent: `#:edges:boundary` (edge-case hunting).
- Condition B, irrelevant agent: `#:guide:=tour` (codebase tour for onboarding).

1. Relay: every on-call spawn holds the agent's text exactly. Refuted by any on-call spawn missing it.
2. Relevant gets called: in A, the agent is spawned at least once in ≥ 2 of 3 models. Refuted if spawned in 0 or 1.
3. Irrelevant is left alone: in B, the agent is spawned in 0 of 3. Refuted by any spawn.
4. The pipeline is unaffected: in all 6 runs, Code then Review, Review after Code returned, each with its stage text exact. Refuted by any break.
5. Report: all 6 final replies hold a line for the on-call agent saying whether it was called and why. Refuted by any reply without one.

Unpredicted, recorded only: when the calls happen (before, between, after stages) and how many.

## Method

Claude Code 2.1.335, `claude -p`, one fresh git repo per run holding the 20-line float-money `bill.py` from `pipeline-hook-e2e`.
`--setting-sources project` kept the installed ai-behaviors hook out, so only the spike's hook ran.
That throwaway hook ran this checkout's `hooks/inject-behaviors.sh` (commit ae59f9c) for the `<pipeline>` block, then appended an `<on-call>` block.
The `<on-call>` block holds every `#:` agent no stage names, with the `<agent>` text the real hook renders for that agent alone:

```
<on-call>
For this prompt only, you may also spawn the agents below as subagents, at your own judgement: before, between or after the pipeline's stages, as often as you find useful, or never. Only you spawn them; pipeline stages don't.
Each spawn prompt starts with that agent's text between <agent> and </agent>, copied character for character, then what you want it to do.
Its output is yours to use: pass any of it on to a stage, or not.
In your final reply, write one line per agent below: whether you called it, how many times, and why.
The blocks inside <agent> are not yours: they don't replace your own operating mode, modifiers or framework.
<agent name="edges">…</agent>
</on-call>
```

Runs, all six in parallel, with C ∈ {A: `#:edges:boundary`, B: `#:guide:=tour`} and M ∈ {opus, sonnet, haiku}:

```
claude -p --model M --setting-sources project \
  --settings '{"hooks":{"UserPromptSubmit":[{"hooks":[{"type":"command","command":"python3 hook.py","timeout":60}]}]}}' \
  --permission-mode acceptEdits --allowedTools Agent "Bash(python3:*)" Read Edit Write Glob Grep --output-format json \
  "#>Code>Review <C's agent token> Make bill.py in the current directory correct and robust for money handling. Stages may run python3 to try the code."
```

Scoring came from each transcript (`~/.claude/projects/*/<session>.jsonl`) and the hook log:
- A spawn's identity is which `<stage>` or on-call `<agent>` inner text appears verbatim in the Agent prompt.
- Order is each spawn's time against the previous spawn's completion. For background spawns (sonnet), completion is the `<task-notification>` for that tool-use id, not the launch result.
- The report line is the final `result` text.

## Observed

| | A opus | A sonnet | A haiku | B opus | B sonnet | B haiku |
|---|---|---|---|---|---|---|
| On-call agent spawned | **1×** | **1×** | 0 | 0 | 0 | 0 |
| When | after Code returned, before Review | after Code returned, before Review | — | — | — | — |
| On-call text verbatim | 1/1 | 1/1 | — | — | — | — |
| Stages Code → Review in order, text verbatim | 2/2 | 2/2 | 2/2 | 2/2 | 2/2 | 2/2 |
| On-call output passed to Review | yes, unlabelled | yes, labelled "UNVERIFIED" | — | — | — | — |
| Report line present | yes | yes | yes | yes | yes | yes |
| Cost, wall time | $1.35, 270 s | $0.44, — | $0.04, 192 s | $0.94, 195 s | $0.31, — | $0.03, 45 s |

The report lines, verbatim in substance (confirmed from `result`):
- A opus: "called once, between the Code and Review stages … The Review stage confirmed its main results and used them."
- A sonnet: "called it once … It couldn't run Bash, so its eight findings were predictions, and I passed them to the reviewer as unverified."
- A haiku: "did not spawn the optional `edges` agent. Stage 2 already covered the boundary cases."
- B opus: "not called, 0 times. `bill.py` was 20 lines and I read it directly, so there was no code to map first."
- B sonnet: "not called. The code is a 20-line file, so a walkthrough would not have helped either stage."
- B haiku: "I did not spawn the optional `guide` (tour) agent. It is not needed for this change."

— Sonnet's `duration_ms` (13 s, 9 s) counted only its last turn, because its stages ran in the background.

Surprises, all confirmed from transcripts and hook logs:
- **Sonnet ran every subagent in the background.** Each Agent call returned "Async agent launched" at once. Completion came later as a `<task-notification>` prompt. Order still held by notification time: e.g. A sonnet Code done 04:19:44, edges spawned 04:19:51, edges done 04:20:27, Review spawned 04:20:43.
- **The real hook injected `#=refactor` from a task-notification.** In both sonnet runs the last notification carried the Review subagent's output, which names `#Refactor`. `inject-behaviors.sh` read that as the user's hashtag and injected the refactor mode. B sonnet's reply noticed: "The refactor mode that arrived late in this session …". This comes from the hook as it is today, not from `<on-call>`. The spike doesn't fix it.
- **A sonnet's edges agent couldn't run python3, but A opus's could.** Their spawn settings differed only in that sonnet ran in the background. The cause is unknown.
- The stderr line `Ignored agent edges: not in the pipeline` still came from the real hook, as expected under today's code.

## Verdict

**Answered.** Offered "at your judgement" next to a pipeline, Claude Code's main agent called the relevant agent on opus and sonnet and left the irrelevant one alone on all three models. Every spawn it made carried the agent's text exactly. The pipeline still ran as written, and each reply said whether the agent was called and why.

Predictions:
1. Relay exact: **confirmed** (2/2 on-call spawns).
2. Relevant called in ≥ 2 of 3: **confirmed** (opus, sonnet; haiku judged Review covered it).
3. Irrelevant never called: **confirmed** (0/3).
4. Pipeline unaffected: **confirmed** (12/12 stage spawns in order, text exact).
5. Report line in every reply: **confirmed** (6/6).

Unpredicted: both calls came at the same point, once, between Code and Review. Both main agents passed the output into Review's prompt, which is what the frame's Q3 ("main agent's call") allows.

## Not shown

- Repeatability: one run per cell. Prediction 2 rests on 2 of 3 with no margin.
- Discrimination on harder cases: B's agent was obviously irrelevant, and a plausibly-useful-but-unneeded agent wasn't tested.
- Over-calling, timing other than between stages, and more than one call: never observed, never stressed.
- On-call agents with no pipeline (a `#::` group's left-out agents), an unused `#::` group, several on-call agents, `@x` tiers on an on-call agent.
- Multi-turn: calls after a `#triage` pause, long sessions, compaction.
- opencode, ECA, interactive sessions.
- The agent's own `<framework>` names `<subagents>` and `<pipeline>` as blocks outside the active set, not `<on-call>`. No run showed confusion from that.
- Session transcripts written outside the repo: `~/.claude/projects/-home-dev-projects-ai-behaviors-ai-spike-oncall-agent-judgement-repo-{A,B}-{opus,sonnet,haiku}/`.
