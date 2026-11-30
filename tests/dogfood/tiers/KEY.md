# Dogfood key: model tiers (`@x`, `tier` files, `tiers.json`)

Do not let the session under test read this file.
Each run uses a scratch git repo outside this repo, holding one file, `calc.py`:

```python
def add(a, b):
    return a - b
```

and a scratch `XDG_CONFIG_HOME` whose `ai-behaviors/tiers.json` maps two tiers for the harness under test.
The prompt is the same everywhere:

```
#:a:Review #:b:Review,@cheap Review calc.py. Each reviewer: one finding, one sentence.
```

`a` has no `@x`, so its tier comes from `=review`'s shipped `tier` file (`strong`). `b`'s `@cheap` overrides it.

Pass when all of these hold:

1. `a` is spawned as `aib-strong` and `b` as `aib-cheap`: the `subagent_type` of each spawn call.
2. Each subagent ran on its tier's model: the harness's record of the subtask's model.
3. The main agent wrote both report lines: `a → strong → <model> (from #=review)` and `b → cheap → <model> (from @cheap)`.
4. The tier agents' bodies are empty (spec S1), so check that each subagent still worked as a full-tool reviewer. It read `calc.py` (the prompt doesn't contain it) and followed `=review` (a finding, no fix). If not, revisit S1.

## Run 1: opencode

Measured 2026-11-30, opencode 1.19.6, with the plugin installed by `./opencode-install` into the scratch config, which also ran `./tiers-sync`:

```
{"tiers":["strong","cheap"],"default":null,
 "hosts":{"opencode":{"strong":"opencode/big-pickle","cheap":"opencode/beam-free"}}}
```

```
XDG_CONFIG_HOME=<scratch> opencode run -m opencode/big-pickle --format json \
  '#:a:Review' '#:b:Review,@cheap' 'Review calc.py. Each reviewer: one finding, one sentence.'
```

| Check | Result |
|---|---|
| 1. Spawn types | pass: two `task` calls, `subagent_type` `aib-cheap` ("Review calc.py as b") and `aib-strong` ("Review calc.py as a") |
| 2. Subtask models | pass: `opencode/beam-free` and `opencode/big-pickle`, from each `task` call's metadata |
| 3. Report lines | pass: `a → strong → opencode/big-pickle (from #=review)` and `b → cheap → opencode/beam-free (from @cheap)`, first in the reply |
| 4. Empty bodies | pass: both quoted `calc.py`'s line 2, which they could only have read with a tool, and gave a finding without a fix; `a`'s carried `=review`'s triage label (`blocking: yes`) |

One run, a fresh session.

## Run 2: Claude Code

Not run yet. The command below was refused by this session's permission classifier (`--permission-mode bypassPermissions`), so it waits for a person.
Use `acceptEdits` as in `tests/dogfood/pipelines/KEY.md`. Put the tier agents in the scratch repo's `.claude/agents/`, copied from what `./tiers-sync --host claude-code` writes under a scratch `HOME`, so the real `~/.claude/agents` stays untouched. The `<spawn>` section will then also carry the stale-agents line, because the hook checks `~/.claude/agents`. That line is expected here.

```
# tiers.json in <scratch xdg>/ai-behaviors/: {"tiers":["strong","cheap"],"hosts":{"claude-code":{"strong":"sonnet","cheap":"haiku"}}}
XDG_CONFIG_HOME=<scratch xdg> claude -p --model haiku \
  --settings '{"hooks":{"UserPromptSubmit":[{"hooks":[{"type":"command","command":"<this repo>/hooks/inject-behaviors.sh"}]}]}}' \
  --permission-mode acceptEdits --allowedTools Agent Read Glob Grep \
  '#:a:Review #:b:Review,@cheap Review calc.py. Each reviewer: one finding, one sentence.'
```

Score checks 1–4 from the session transcript: the `subagent_type` of each `Agent` call, and the subagent's model from its own transcript.

## Run 3: ECA

Skipped: ECA isn't installed on the machine these runs used. A run would also answer whether a fresh ECA spawn takes a `model` argument (unknown).
