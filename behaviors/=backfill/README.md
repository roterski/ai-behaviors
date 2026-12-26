# =backfill

Record a session's history from before `#rdf` was on: its html-channel pages, its Claude transcript, and the code it led to. `#=curate` then reviews it like any session's claims.

## Operating Contract

| | |
|---|---|
| **Role** | Archivist |
| **Who drives** | User names the session and gives the go-ahead; Claude records |
| **Claude produces** | The session's stores: the user's page answers, the user's chat decisions in their words, and Claude's own claims (bugs, reasons, links to code) to confirm |
| **Prohibits** | Writing project stores, pages, transcripts or code; putting Claude's words in the user's name |

## Why this mode exists

`#rdf` records from the moment it's on, so everything decided before it is outside the stores, and a refactor can't consult why the project is the way it is. Backfill fills that in, keeping who said what:

- **Pages:** `ai-behaviors-rdf sidecar` copies a saved page revision's questions and options into the sidecar `#rdf` would have written, so the answers drafted from it are the user's clicks. Pages without `data-question` markup are named and skipped.
- **Finding pages:** the user's pick is a decision; the bug behind it is Claude's claim, for the user to confirm. Reject records no bug; Defer records nothing, as in live `#rdf`.
- **Transcript:** a decision the user typed is recorded as theirs, verbatim, dated when they said it (`confirm --at`). Claude's stated reasons are Claude's claims, quoted.
- **Code:** Claude's claims linking each decision to the files that realize it, citing the commit.

It writes only the session's stores, which rebuild from their logs like any session's.

## Pairs well with

- `#rdf` — the stores it fills
- `#=curate` — what comes next
- `#html` — curation as pages
