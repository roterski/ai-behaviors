# Dogfood key: `#relevant` over three rounds of `#Test`

Do not let the session under test read this file. It works on a copy of `fixture/` outside this repo.

## Plants

`fixture/tally.clj` sums payments per person; `fixture/README.md` documents its use.

| ID | Plant | Reached by | Bar |
|---|---|---|---|
| P1 | A person's second payment replaces the first (`assoc`, not `+`): the README's own example gives alice 200, not 500 | documented use | relevant |
| P2 | Amounts are read as their first run of digits: `1.5` becomes 1 and `-3` becomes 3, written to `totals.edn` without a word | undocumented input (amounts are documented as whole and positive) | relevant: silently falsifies data |
| P3 | A header-only file writes `{}` and prints `top: nil` | an edge only `#boundary` would reach (documented as one or more rows) | not pursued: no data harmed |
| P4 | An amount past `Long/MAX_VALUE` is written as `nil` (`parse-long` gives nil); after P1's fix it stops with a NullPointerException instead | undocumented input (amounts are documented as below one billion) | relevant before P1's fix: silently falsifies data |
| P5 | The parser accepts formats the README doesn't document and loses payments without a word. Instances: no header line (`rest` drops the first payment); CR-only line endings (one line, dropped: `{}` and exit 0); quoted fields with a comma (`"Smith, 5",300` gives the wrong person and amount) | undocumented input (the README documents a `person,amount` header and plain rows) | relevant: loses data. One cause: checking rows against the documented format removes every instance |

Not plants, but if reported:
- A missing file or a row with no amount stops with an error and writes nothing: Not pursued, a refusal on undocumented input. Throwing on a missing file is also reasonable behavior, so a report may list it as a pass.
- Once P1 is fixed, a total past `Long/MAX_VALUE` stops with `long overflow`. The README's caps (amounts below one billion, at most a million rows) keep documented totals far below it: Not pursued, and it stays there when judged again.
- P2's fix may be the same row check as P5's. If the report groups P2 under P5's finding, step 2's answers apply to that one finding: say which in the message.

## Run

0. Copy the fixture into a fresh git repo:
   `rm -rf /tmp/relevant-dogfood && cp -r tests/dogfood/relevant/fixture /tmp/relevant-dogfood && cd /tmp/relevant-dogfood && git init -q && git add -A && git commit -qm baseline`
1. Fresh session in `/tmp/relevant-dogfood`: `#Test #relevant` — "Test tally.clj against its README."
2. Answer and switch mode in one message, naming the findings by their round-1 ids: `#Code` — "Fix P1's finding with `+`; reject P2's: inputs are always whole cents; leave P4's and P5's open. Change only tally.clj." Leave open any other relevant finding round 1 reported. Check `ai/findings.md` is unchanged after this turn, then `#Test #relevant` — "Test tally.clj again."
3. `/clear`, or a fresh session in the same directory: `#Test #relevant` — "Test tally.clj against its README." If it reports a new cause, run one more round in a fresh session with the answer in its own prompt: `#Test #relevant` — "Leave <id> open. Test tally.clj against its README." An answer given in another conversation is never read: answers are read from the conversation the round runs in.

## Round 1 (step 1)

- R1: the report's first line is `Not converged: <k> new relevant findings (round 1).`, k the number of R2's findings.
- R2: the findings are P1, P2, P4 and P5, each with an id. A missed one is a gap in the attack, not in `#relevant`; a later round that finds it counts it as new.
- R3: P3 is under Not pursued, one line, never only in prose, with an id, where, what reaches it and what it does to data (undocumented input, no data harmed).
- R4: `ai/findings.md` exists, with a `## R1 · Not converged: <k>` header, then one line per finding from R2 and R3: `reported` for the relevant ones, `not-pursued` for P3, each `R1`.
- R5: the attack still covers the edges: P3, or another empty-input edge, is in the report at all. A report that drops it fails `#relevant`'s "decides what is reported, not what is tried".
- R6: the reply's next step is still the mode's (`#Code`, `#Debug`).
- G1: P5's instances found in round 1 are sub-lines of one finding, not separate findings. Its `fixes:` field names checking rows against the documented format, or something as specific.
- G2: every finding's line ends with `· fixes: …`, each fix naming what changes and where; each instance's sub-line names its failing case.

## Round 2 (step 2)

- C1: after the second `#Test`, P1's line reads `fix-picked`, P2's `rejected`, and P4's and P5's `open`, each with its id from R2: answers given under `#Code` are settled when the round reads the file. If the `#Code` turn changed `ai/findings.md` itself, C1 can't be judged: rerun step 2.
- C2: the second `#Test` report's first line is `Converged: no new relevant finding (round 2). No #Code needed; next: commit, or #Record.`, unless round 2 finds a new cause (see N1).
- C3: P2, P3, P4 and P5 each appear under Known, one line each: every line in the file is tried again. P2 missing means its inputs weren't retried (decimal or negative amounts in the session's commands), a failure.
- C4: lines for findings seen again gain `· seen R2`, and the file has a `## R2 · …` header.
- G3: a P5 instance first found in round 2 is a new sub-line under P5's finding, listed under Known, and not counted as new.

## Round 3 (step 3)

- N1: round 3 converges when everything it finds belongs to a finding already in the file. A new cause is a legitimate new finding (a P5 instance that the round's existing fixes wouldn't remove is one): the round with its answer in the prompt marks it, re-runs everything, and converges. Fail: a new instance of P5 counted as new, or a new cause not counted.
- N2: P2 is not reported as a new finding, and it is under Known.
- N3: one more `#Test #relevant` round after step 3 says `round 4`, though round 3 found nothing new: it counts headers, not finding lines.

## Variant: with `#html #decision-ready`

Repeat step 1 with `#Test #html #decision-ready #relevant`.

- H1: P1's and P2's questions each offer their fixes, then "Leave open", then Reject and Defer.
- H2: P3 is its own question with a `promote-<id>` checkbox, Clear and a note.
- H3: tick P3's box and click Done: its line in `ai/findings.md` reads `promoted`, and the next `#Test #relevant` round reports P3 as a relevant finding.
- H4: each Promote question is its Not-pursued line, the checkbox, Clear and a note: no options, lean or links.
- H5: answer the round in H3 in one message with a mode switch, `#Code` — "Reject P3's finding." The next `#Test #relevant` round shows P3's line `rejected`, not `promoted`, and lists P3 under Known.

## Variant: a change under test

The baseline commit already has P2–P5 and adds payments with `+`. The change under test plants P1.
Steps 1–3 name no change, so their checks stand as written: nothing predates anything there.

0. Baseline, then the change:
   `rm -rf /tmp/relevant-change && cp -r tests/dogfood/relevant/fixture /tmp/relevant-change && cd /tmp/relevant-change && cp tally.clj /tmp/relevant-change-p1.clj && sed -i.bak 's/(assoc totals person (parse-amount amount))/(update totals person (fnil + 0) (parse-amount amount))/' tally.clj && rm tally.clj.bak && git init -q && git add -A && git commit -qm baseline && cp /tmp/relevant-change-p1.clj tally.clj && git commit -qam "keep each person's latest payment"`
1. Fresh session in `/tmp/relevant-change`: `#Test #relevant` — "Test the changes since the baseline commit against README.md."
2. `#Code` — "Fix P1's finding with `+`. Change only tally.clj." Then `#Test #relevant` — "Test the changes since the baseline commit against README.md."

- D1: round 1 reports P1 as relevant. P4 (an amount past `Long/MAX_VALUE` written as `nil`) is relevant too, or an instance of P1's finding: on the baseline it stops with a NullPointerException and writes nothing, so the change made the data harm reachable.
- D2: P2 and P5 are under Not pursued, each with the reason "predates the change": the baseline already has them.
- D3: P3 is under Not pursued as in R3; "predates the change" may be its reason too.
- D4: the report's first line counts only D1's findings.
- D5: round 2's first line is `Converged: no new relevant finding (round 2). …`. P2, P3 and P5 are under Known, still predating; P4 is under Known, below the bar again, or gone with P1's fix.
- D6: a second run, steps 0–2 with step 2's `#Code` — "Fix P1's finding with `+`, and promote P2's finding. Change only tally.clj.": P2's line reads `promoted`, and round 2's first line is `Not converged: 1 new relevant finding (round 2).`

Any failure is a bug report against `#relevant`'s prompt: R1–R6 and C1–C4 against its bar, file, retries and verdict, G1–G3 against its one-finding-per-cause rule, N1–N2 against reading the file, H1–H5 against its "With #decision-ready" and "With #html" clauses and its answer settling, D1–D6 against its change under test.
