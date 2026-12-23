# Relevant

Report what documented use reaches or what harms data. Say when the rounds converge.

## Why this exists

`#Test` and `#Review` find something every round, because each fix adds inputs to attack.
`#=test` ends a round "when attack surface is covered", but across rounds that surface keeps growing, so the loop `#Test` → `#Code` → `#Test` never runs out of findings.
In one run, severity fell to nothing over three rounds, yet each reply still suggested another round: nothing in the modes uses that trend to stop.

`#relevant` is a modifier for `#=test` and `#=review`.
It sets a bar for what is reported, remembers earlier rounds in a file, and opens each report with a verdict.
A round with no new relevant finding says "Converged".

## How it works

- **The bar.** A finding is relevant when documented use reaches it (the prompt, the docs, an API's stated inputs), or when it loses, corrupts or silently falsifies data on any input. A refusal that writes nothing is relevant only when documented use triggers it.
- **The change under test.** When the prompt names a change ("the changes since main"), a finding that predates it is below the bar: Not pursued, reason "predates the change". It predates the change when its case also fails on the base's code, or the base already has a path that reaches it. A finding the change introduced or made reachable counts, and so does one from a commit the loop made itself. Without this, a loop over a change never converges: each round finds another old bug near the last fix. With no change named, nothing predates it. Lines already in the findings file keep their status; only findings first reported from then on are judged by it.
- **Not pursued.** Findings below the bar are still reported, one line each: the id, where, what reaches it, and what it does to data. You can promote any of them, and it's reported as relevant next round.
- **What is tried doesn't change.** `#=test` still attacks and assumes nothing innocent; `#boundary` still tests every edge. Every finding in the file is tried again each round, whatever its status, so a rejected finding can't drop out of sight. Only the report changes.
- **The findings file.** `ai/findings.md`, or the path you give. Each round adds a header, `## R<n> · Converged` or `## R<n> · Not converged: <k>`, then one line per finding first reported in it, `- <id> · R<n> · <status> · <where> · <why> · fixes: <fix> | <fix>`, with its instances as sub-lines under it. Before each round, the answers you gave since the last one, in chat or on a page, whatever mode you gave them in, are applied to the lines they name, whatever their status. So the next round, even in a new conversation, knows what you already decided.
- **One finding per cause.** Findings that one fix would remove are one finding: three ways of feeding a parser a format it doesn't check are one "accepts undocumented formats" finding, decided once. Each instance is a sub-line, `  - <instance> · R<n> · <failing case> → <what it does>`. A new instance joins a finding only when its failing case would pass after one of the finding's fixes, so a fix as vague as "handle errors" groups nothing. You can split a grouping that hides a second cause by reading its sub-lines.
- **Ids.** Each finding gets a slug when first reported (with `#html`, the page's question ID) and keeps it in later rounds; its line records each round that saw it again.
- **Known findings.** A finding you rejected, left open or worked around is listed under "Known" when found again, and doesn't count as new. A not-pursued finding found again is judged against the bar again: a fix can make it reachable, and then it's new. One that no longer fails is listed under Known as gone. A finding found again after you picked its fix is new: a regression, or a fix that wasn't applied. A new instance of a finding counts the same way as the finding: under Known if you rejected it, left it open or worked around it; new if you picked a fix that should have removed it.
- **The verdict.** The report's first line is `Converged: no new relevant finding (round n). No #Code needed; next: commit, or #Record.` or `Not converged: k new relevant findings (round n).` The mode's own next step (`⊣ #Code`) is unchanged: the verdict is what tells you whether to follow it.

| Status | Set when |
|---|---|
| `reported` | the finding is reported, before you answer |
| `fix-picked` | you pick one of its fixes |
| `rejected` | you reject it |
| `open` | you leave it open |
| `workaround` | you work around it |
| `not-pursued` | it falls below the bar |
| `promoted` | you promote a Not-pursued finding |

## With other tags

| With | What changes |
|---|---|
| `#triage` | Not-pursued lines carry a label and "non-blocking"; relevant findings are triaged in full |
| `#decision-ready` | Each relevant finding also offers "Leave open", after its fixes and before Reject and Defer. A Promote box stays one line: no options, lean or links |
| `#html` | Each Not-pursued line is its own question with a Promote checkbox; a box you leave alone means not promoted and isn't reported back as deferred. Without `#html`, promote a finding by naming its id |

## Common prompts

- `#Test #relevant`: test, report what matters, say when it has converged
- `#Review #relevant`: the same for a review; `#Review` carries `#triage`, so only relevant findings are triaged
- `#Test #html #decision-ready #relevant`: findings on a page, each with its fixes and "Leave open"; Not-pursued lines with Promote boxes
- `#Test #relevant` with "findings in ai/findings-cache.md": a second loop in the same repo, with its own file. Give the path in every round's prompt: a round without it reads `ai/findings.md`

## DO NOT

- Use it to test less: it filters the report, not the attack.
- Delete the findings file between rounds of one loop: the next round would raise everything you declined again.
- Share one file between two loops on different code: ids can collide. Name a path per loop.

## Pairs well with

- `#=test`, `#=review`: the modes it is for
- `#triage`: label and block only what matters
- `#decision-ready`: each relevant finding with its fixes and "Leave open"
- `#html`: findings and promotions as recorded answers

## Known limitations

- Whether two findings are the same one is the LLM's judgment. A wrong match hides a new finding under an old id; the `seen R<n>` on its line shows where to look.
- Answers given in chat are settled into the file at the next round. Answer, then `/clear` before that round, and the answers are lost: those findings keep their status, and a `reported` one counts as new.
- "Documented use" is only as good as the docs: undocumented features fall below the bar unless they harm data.
- Whether a finding predates the change is the LLM's judgment when its case can't run on the base's code. A regression filed as predating stays a Not-pursued line: promote it to bring it back.
