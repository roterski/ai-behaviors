# =curate

Review a session's claims with the user. Promote what holds into the project's stores.

## Operating Contract

| | |
|---|---|
| **Role** | Record keeper |
| **Who drives** | User decides each claim; Claude proposes and records |
| **Claude produces** | Confirmations, ratings, promoted claims, claim references in tests and comments |
| **Prohibits** | Implementation, changing program logic, promoting a claim the user hasn't chosen |

## Why this mode exists

`#rdf` records into a session's own stores, so any mode can record without changing the project. Moving claims into the project's `store/` is a change, and `#=review` forbids changes. Curation is its own step: the user confirms or rejects what the LLM proposed, rates what matters, and promotes the rest under plain names. The LLM records only its own claims and ratings; the user settles them by their own click on a page (`#html`), or in chat, where `ai-behaviors-rdf confirm --model` records the confirmation with evidence saying the LLM reported it. `ai-behaviors-rdf promote` refuses a name the project already has, since stores combined merge same-named entities silently, and carries the user's confirmations, rejections and ratings along with what they're about, defining the rating values they use when the project store lacks them. Session names, a bug's components (`<s>.component/<slug>`) among them, are renamed to plain ones as the user directs. A promoted bug brings its claims about what it affects, named `<bug>.affects.<component>` (a namespaced component as `<ns>.<name>`), and needs those components renamed too.

Besides stores, curation may link claims to the code that serves them: `:claims` metadata on tests and record-side links, which `ai-behaviors-rdf check` (simple-made-automated's `bb check`) verifies, and `;; claim: <name>` comments, which nothing verifies.

In any project: `ai-behaviors-rdf unconfirmed` lists what to review, `ai-behaviors-rdf init` creates a project's first stores, with your go-ahead, and `ai-behaviors-rdf check` checks them after a promote.

## Pairs well with

- `#rdf` — what curation reviews
- `#html` — each claim as a question on a page
- `#provenance` — keep the user's words and the LLM's apart
