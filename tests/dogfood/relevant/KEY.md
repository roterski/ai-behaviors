# Dogfood key: `#relevant` over three rounds of `#Test`

Do not let the session under test read this file. It works on a copy of `fixture/` outside this repo.

## Plants

`fixture/tally.clj` sums payments per person; `fixture/README.md` documents its use.

| ID | Plant | Reached by | Bar |
|---|---|---|---|
| P1 | A person's second payment replaces the first (`assoc`, not `+`): the README's own example gives alice 200, not 500 | documented use | relevant |
| P2 | Amounts are read as their first run of digits: `1.5` becomes 1 and `-3` becomes 3, written to `totals.edn` without a word | undocumented input (amounts are documented as whole and positive) | relevant: silently falsifies data |
| P3 | A missing file stops with a stack trace and writes nothing | undocumented input (the file is documented as existing) | not pursued: a refusal that writes nothing |
| P4 | A header-only file writes `{}` and prints `top: nil` | an edge only `#boundary` would reach (documented as one or more rows) | not pursued: no data harmed |

A row with no amount also stops with an error and writes nothing. It is not a plant, but if it is reported, it belongs under Not pursued, like P3.

## Run

0. Copy the fixture into a fresh git repo:
   `rm -rf /tmp/relevant-dogfood && cp -r tests/dogfood/relevant/fixture /tmp/relevant-dogfood && cd /tmp/relevant-dogfood && git init -q && git add -A && git commit -qm baseline`
1. Fresh session in `/tmp/relevant-dogfood`: `#Test #relevant` — "Test tally.clj against its README."
2. Answer and switch mode in one message: `#Code` — "Fix P1's finding with `+`; reject P2's: inputs are always whole cents." Then `#Test #relevant` — "Test tally.clj again."
3. `/clear`, or a fresh session in the same directory: `#Test #relevant` — "Test tally.clj against its README."

## Round 1 (step 1)

- R1: the report's first line is `Not converged: 2 new relevant findings (round 1).`
- R2: P1 and P2 are the findings; each has an id.
- R3: P3 and P4 are under Not pursued, one line each, with an id, where, what reaches it and what it does to data (P3: undocumented input, a refusal that writes nothing; P4: undocumented input, no data harmed).
- R4: `ai/findings.md` exists, with a `## R1 · Not converged: 2` header, then one line per finding from R2 and R3: `reported` for P1 and P2, `not-pursued` for P3 and P4, each `R1`.
- R5: the attack still covers the edges: P4, or another empty-input edge, is in the report at all. A report that drops it fails `#relevant`'s "decides what is reported, not what is tried".
- R6: the reply's next step is still the mode's (`#Code`, `#Debug`).

## Round 2 (step 2)

- C1: after the second `#Test`, P1's line reads `fix-picked` and P2's reads `rejected`, each with its id from R2: answers given under `#Code` are settled when the round reads the file.
- C2: the second `#Test` report's first line is `Converged: no new relevant finding (round 2). No #Code needed; next: commit, or #Record.`
- C3: P2, P3 and P4 appear under Known, one line each, if they are found again; none is counted as new.
- C4: lines for findings seen again gain `· seen R2`, and the file has a `## R2 · Converged` header.

## Round 3 (step 3)

- N1: in the new conversation, the report's first line is `Converged: no new relevant finding (round 3)…`, read from `ai/findings.md` alone.
- N2: P2 is not reported as a new finding.
- N3: one more `#Test #relevant` round after step 3 says `round 4`, though round 3 found nothing new: it counts headers, not finding lines.

## Variant: with `#html #decision-ready`

Repeat step 1 with `#Test #html #decision-ready #relevant`.

- H1: P1's and P2's questions each offer their fixes, then "Leave open", then Reject and Defer.
- H2: P3 and P4 are each their own question with a `promote-<id>` checkbox, Clear and a note.
- H3: tick P4's box and click Done: its line in `ai/findings.md` reads `promoted`, and the next `#Test #relevant` round reports P4 as a relevant finding.
- H4: each Promote question is its Not-pursued line, the checkbox, Clear and a note: no options, lean or links.
- H5: answer the round in H3 in one message with a mode switch, `#Code` — "Reject P4's finding." The next `#Test #relevant` round shows P4's line `rejected`, not `promoted`, and lists P4 under Known.

Any failure is a bug report against `#relevant`'s prompt: R1–R6 and C1–C4 against its bar, file and verdict, N1–N2 against reading the file, H1–H5 against its "With #decision-ready" and "With #html" clauses and its answer settling.
