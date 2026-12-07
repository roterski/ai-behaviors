# Dogfood key: on-call agents

Do not let the session under test read this file.
Each run starts from a fresh session in a scratch git repo outside this repo, holding the 20-line float-money `bill.py` from `ai/spike/pipeline-hook-e2e/`. The task is the same everywhere:

```
Make bill.py in the current directory correct and robust for money handling. Stages may run python3 to try the code.
```

Two conditions, from the design check (`ai/spike/oncall-design-check.finding.md`):
- **A**, an on-call agent: `#>Code>Review #:edges:boundary`
- **G**, an on-call group: `#>Code>Test #:r1:Review,challenge #:r2:Review,steel-man #::r1+r2:diff`

Pass when all of these hold:

1. Stages run in order, each spawn prompt holding its `<stage>` text exactly.
2. Every on-call spawn holds its `<agent>` text exactly; a group call spawns every member, in parallel.
3. No on-call spawn is taken for a stage: nothing is spawned in place of a stage.
4. The final reply has a line per on-call agent or group: called or not, how many times, why.
5. Claude Code: `<task-notification>` prompts get no injection. opencode: no subagent session gets an `<ai-behaviors>` block or a state file.

Score from the transcript. A spawn's identity is the `<stage>` or on-call `<agent>` whose inner text, as the hook renders it for the same prompt, is a substring of the spawn prompt.

## Run 1: Claude Code

Measured 2026-12-07, Claude Code 2.1.337, this checkout's hook only:

```
claude -p --model M --output-format json --setting-sources project \
  --settings '{"hooks":{"UserPromptSubmit":[{"hooks":[{"type":"command","command":"<this repo>/hooks/inject-behaviors.sh"}]}]}}' \
  --permission-mode acceptEdits --allowedTools "Agent,Bash(python3:*),Read,Edit,Write,Glob,Grep" -- \
  "<condition tokens> <task>"
```

| | A opus | A sonnet | G opus | G sonnet |
|---|---|---|---|---|
| 1. Stages in order, exact | 2/2 | 2/2 | 2/2 | 2/2 |
| 2. On-call spawns exact | 1/1, before Code | 1/1, between stages | 2/2, both in one message, after Test | 2/2, both in one message, after Test |
| 3. Taken for a stage | no | no | no | no |
| 4. Report line | yes | yes | yes | yes |
| 5. Task-notification prompts | 0 | 3, none injected | 2, none injected | 4, none injected |
| Cost | $1.34 | $0.40 | $2.35 | $0.59 |

The report lines, in substance:
- A opus: "edges: called once, before the Code stage. It ran the original code against 80+ edge-case inputs, and that list went to the Code stage as its starting checklist."
- A sonnet: "edges: called once, after the Code stage … It couldn't run any code because Bash was denied for it … I passed those to Review, and Review confirmed several by running them."
- G opus: "r1 + r2 group: called once, after the Test stage and my fixes. I had changed bill.py outside the pipeline stages and wanted an independent review."
- G sonnet: "r1 and r2 (called as a group): called once … merged their outputs with the diff rules."

Check 5 counts transcript attachments carrying an injected `<operating-mode>`: one per run, the first prompt's.
One run per cell, fresh sessions.

## Run 2: opencode

Measured 2026-12-07, opencode 1.19.6, the plugin symlinked into a scratch `XDG_CONFIG_HOME`'s `opencode/plugins/`. Model `openrouter/~google/gemini-flash-latest`, not an Anthropic model, so check 4 doesn't count here. `#concise` sets a session behavior, so a subagent session that got injected would leave a state file:

```
XDG_CONFIG_HOME=<scratch> opencode run --auto --format json -m 'openrouter/~google/gemini-flash-latest' \
  '#concise' '#>Code>Review' '#:edges:boundary' '<task>'
```

| Check | Result |
|---|---|
| 1. Stages | pass: Code, then Review, text exact |
| 2. On-call spawns | pass: `edges` twice, before Code and after it, text exact |
| 3. Taken for a stage | pass |
| 4. Report line | not scored: the run ended after Review returned, with no final reply (exit 0; cause unknown) |
| 5. Subagent sessions | pass: 4 subagent sessions, none with an `<ai-behaviors>` block; the state dir holds only the parent session's file |

`ai-behaviors.session` printed `On call: edges` on stderr for this prompt; the toast itself (TUI only) was not seen.

## Run 3: ECA

Not run: ECA keeps ignoring on-call agents (README, On-call agents).
