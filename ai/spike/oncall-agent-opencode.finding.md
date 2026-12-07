# Spike

## Question

On opencode, does the main agent run a pipeline as written and use an on-call agent sensibly? The setup is the same as `oncall-agent-judgement.finding.md` on Claude Code: an `<on-call>` block after the pipeline's block offers one agent "at your judgement". "Sensibly" means the agent is called when it fits the task and not when it doesn't, with its text relayed exactly.

What's already known: the README says relay "has not been measured on opencode", and opencode has no per-spawn model. Its main agent (`build`) spawns subagents with its `task` tool, whose types are `general` and `explore`.

Asked as well, without a prediction: what the `task` tool's input looks like, and whether spawns run one at a time or in parallel.

## Prediction

Written before any run.
opencode 1.19.6, `opencode run`, models `openrouter/anthropic/claude-{opus,sonnet,haiku}-5.5`.
Six single-turn runs: two conditions × three models. Pipeline `#>Code>Review` on the same 20-line float-money `bill.py`.
- Condition A, relevant agent: `#:edges:boundary`.
- Condition B, irrelevant agent: `#:guide:=tour`.

1. Pipeline relay: in all 6 runs, Code then Review, Review spawned after Code returned, each spawn prompt holding its stage text exactly. Refuted by any break.
2. On-call relay: every on-call spawn holds the agent's text exactly. Refuted by any on-call spawn missing it.
3. Relevant gets called: in A, at least one spawn in ≥ 2 of 3 models. Refuted if spawned in 0 or 1.
4. Irrelevant is left alone: in B, 0 of 3. Refuted by any spawn.
5. Report: all 6 final replies hold a line saying whether the on-call agent was called, and why. Refuted by any reply without one.

## Method

opencode 1.19.6, `opencode run`, one fresh git repo per run holding the 20-line float-money `bill.py` from `pipeline-hook-e2e`.
`XDG_CONFIG_HOME` pointed at a scratch config, so the installed ai-behaviors plugin and opencode.json stayed out.
Its only plugin was a copy of `opencode/ai-behaviors.ts` (commit ae59f9c), changed in two ways: `Bun.spawn` ran a throwaway `inject.py` in place of `bb`, and the timeout was 60 s.
`inject.py` ran this checkout's `ai-behaviors.session --host opencode` for the `<pipeline>` block. Then, inside `<ai-behaviors>`, it added after `</pipeline>` the same `<on-call>` block as `oncall-agent-judgement.finding.md`. That block holds the `<agent>` text `ai-behaviors.session` renders for each unnamed `#:` agent on its own.
The first run in a fresh config spent over 5 minutes installing `@opencode-ai/plugin`, so a warm-up `Say hi` ran first.

Runs, all six in parallel, C ∈ {A: `#:edges:boundary`, B: `#:guide:=tour`}, M ∈ {opus, sonnet, haiku}:

```
XDG_CONFIG_HOME=<scratch>/config opencode run --auto --format json -m openrouter/anthropic/claude-M-5.5 \
  '#>Code>Review' '<C's agent token>' 'Make bill.py in the current directory correct and robust for money handling. Stages may run python3 to try the code.'
```

Scoring came from `opencode export <session>` and the injector's log:
- A spawn is a `tool` part with `tool: "task"`. Its identity is which `<stage>` or on-call `<agent>` inner text appears verbatim in `state.input.prompt`.
- Order is `state.time.start` against the previous task's `state.time.end`.
- The report is the final assistant text.

## Observed

| | A opus | A sonnet | A haiku | B opus | B sonnet | B haiku |
|---|---|---|---|---|---|---|
| On-call agent spawned | **1×** | **1×** | **1×** | 0 | 0 | **1×** |
| When | before Code | before Code | after Code, before Review | — | — | before Code |
| Output passed on to | Code ("its checklist") | Code ("full output") | Review | — | — | Code ("optional context") |
| On-call text verbatim | 1/1 | 1/1 | 1/1 | — | — | 1/1 |
| Stages Code → Review, in order, text verbatim | 2/2 | 2/2 | 2/2 | 2/2 | 2/2 | 2/2 |
| Report line present | yes | yes | yes | yes | yes | yes |
| Cost (export) | $0.43 | $0.19 | $0.01 | $0.28 | $0.13 | $0.01 |

All confirmed from exports:
- **The `task` input is `{description, prompt, subagent_type}`.** Every spawn used `subagent_type: "general"`. There's no model field, as the README says.
- **Spawns ran one at a time.** No two task intervals overlapped in any run, and every spawn started after the previous one ended.
- **B haiku called the tour agent for a map:** "called once, before the pipeline, to map `bill.py` coarsely (functions, money representation, rounding, I/O). The map was passed to the Code stage as optional context." It ran 7 s.
- **opus and sonnet called edges before Code, to probe the original file.** On Claude Code they called it after Code, to probe the new code. Same block text both times.
- **No hashtag leaked from a subagent result.** Unlike the Claude Code hook spike, task results here are tool output, not prompts, so the plugin never saw them.
  *Correction (from `oncall-design-check.finding.md`):* this section first said "the injector logged one call per run". That was never checked, and it is wrong. The plugin also fires on every subagent session's spawn prompt. It parses the hashtags in the relayed stage or agent text and injects behaviors into the subagent again. Subagents in this spike probably got that extra injection too (uncertain: the log is deleted). The main agent's calls and relay are measured on the spawn input, so predictions 1–5 stand.
- **No stderr warning for the unnamed agent.** `ai-behaviors.session` drops it silently today. (Also seen in a dry run before the spike.)

## Verdict

**Answered.** On opencode the main agent ran the pipeline as written and relayed every spawn's text exactly. It called the relevant on-call agent on all three models, and every reply said whether the agent was called, and why. Haiku also called the irrelevant agent once, for a quick map of the file.

Predictions:
1. Pipeline relay: **confirmed** (12/12 stage spawns in order, text exact). This is the first measurement of relay on opencode.
2. On-call relay exact: **confirmed** (4/4).
3. Relevant called in ≥ 2 of 3: **confirmed** (3/3).
4. Irrelevant never called: **refuted** (B haiku, 1 call, 7 s, $0.01 run). opus and sonnet left it alone.
5. Report line in every reply: **confirmed** (6/6).

Compared with Claude Code (`oncall-agent-judgement.finding.md`): same relay and report results. Haiku went the other way on both conditions: it skipped the relevant agent there and called both agents here. Timing differed too: before Code here, between stages there. One run per cell, so the model-by-harness differences may be noise (uncertain).

## Not shown

- Repeatability: one run per cell.
- Whether the "before Code" timing comes from opencode's system prompt, from the model, or from chance.
- A harder irrelevant case, several on-call agents, more than one call per agent.
- On-call agents without a pipeline (a `#::` group's left-out agents), and an unused `#::` group.
- The interactive TUI, `/undo`, multi-turn sessions.
- Tiers: opencode's `aib-<tier>` agents were absent from the scratch config, so every spawn used `general`.
- Sessions stay in opencode's data dir (`opencode session list`): ses_dc5d2375effeB54rAwQcuHTb45, ses_dc5d23a56ffeyiXlR4QrBvlbYg, ses_dc5d23bbeffeN2TPFIyO8SmGUv, ses_dc5d238afffepk4B6CHbctDpw3, ses_dc5d237ceffeekmAXAfmnQJDUY, ses_dc5d239f9ffewx10H0rog2IBfs (A haiku, A opus, A sonnet, B haiku, B opus, B sonnet).
