# RDF

Record what the user decides and what you choose as RDF-star claims, in the session's own stores.

## Why this exists

`#html` keeps a page's answers as raw values in `decisions.jsonl`: nothing says who decided, when, why, or which options lost. Choices the LLM makes for the user under `#proceed` are recorded nowhere but the response. `#rdf` writes both as claims in the shape [simple-made-automated](https://github.com/roterski/simple-made-automated)'s conventions define, using [rdf-star-store](https://github.com/roterski/rdf-star-store): each claim says who stated it, whether a person or an LLM, when and why, and lost options stay as quoted alternatives. It combines with any mode.

## How it works

- **Where:** a store per kind (decisions, assumptions, requirements, bugs) in the html-channel session's directory, `ai/html-channel/<session>/rdf/<kind>.edn`. The stores are built, never edited: every write logs its input in `rdf/inputs.jsonl` and rebuilds them all from that log and html-channel's `decisions.jsonl`, or changes nothing. Writing there counts as page-like output, so `#Frame`, `#Research` and `#Design` can record; the project's own `store/` is never written: `#=curate` promotes.
- **Vocabulary:** the project's `usages/<kind>.edn`, else that of the simple-made-automated commit `rdf/deps.edn` pins.
- **Page answers (with `#html`):** with each page revision the LLM writes `<page>@<rev>.claims.edn`, a sidecar holding the questions' and options' texts and each question's kind. On done, `ai-behaviors-rdf draft` turns the answers, as of your last Done, and the sidecar of the revision each was given on into entries: the chosen option asserted and stated by the user, the others quoted and stated by the LLM that wrote them. The LLM then adds claims for answers no option fits (a note, a free value), always as its own (`origin :llm`), and `ai-behaviors-rdf record-page` records draft and additions. The tool refuses additions that would change, replace or annotate what the user stated. Answer a page again and click Done, and recording it again leaves your final answers only, wherever they now belong (a finding left open, then given a fix, moves from bugs to decisions); what you answered before stays in html-channel's log, not in the stores. The LLM writes its additions for that recording anew. A page has one answerer: another person answers on a new page. A revision written after you clicked Done changes nothing until you click Done on it: a recording keeps the sidecars up to the revision you answered.
- **Several answers:** where a question takes several picks, each pick is recorded as your own claim. A ranking's places are in the claims' reasons ("Ranked 1 of 3"), as the vocabulary has no attribute for a place. An option you didn't pick is linked to your first pick, since a link takes one claim; its reason names all your picks. Each item you rate on a scale is a question of its own, and the rating's confidence covers all its items.
- **Confidence and condition:** each question carries its own confidence (low, medium, high); left blank, none is recorded, and a rating needs one. Each page carries the condition you answered in (focused, energized, ordinary, tired, rushed, distracted, other), with a text field for other, each in its own section. Change it partway and each answer keeps the one set when you gave it; answers given before you set any get the first you set. The LLM's confidence lives on the LLM's own claims, never on yours.
- **Bugs:** in `#Test`, `#Review` and `#Debug` a fix you pick is a decision. A finding you leave open or work around is recorded as a bug, in simple-made-automated's shape: the bug (description, symptom), the components it affects (`<s>.component/<slug>`, shared across the session), and your claim that it affects each. Work around also records your decision, and the workaround's text on the bug. A finding that is a bug already recorded names it, and your picks add to that bug, reopening it if it was fixed. Once its fix lands, a later page asks whether the bug is fixed; Fixed withdraws your own affects claims; others' stay, and the draft lists them. How it was fixed is recorded on the bug once no affects claim is left. Closing a bug you already closed records nothing. The LLM records no bug claims of its own.
- **Proposals:** a page can also put the LLM's recorded claims and ratings to you. Confirm a claim or pick its proposed value, and your confirmation is recorded on the same triple; pick a rating's other value and it's your own rating (an impact rating also takes your note as its reason, and needs one); Reject records your rejection (`:claim/rejected true`), which `ai-behaviors-rdf unconfirmed` counts as settled. Answering again re-rates: your latest answer stands, by when you gave it, whatever page it was on, and the others are withdrawn, its reason replacing the earlier one; the same answer again writes nothing (`:already`). One page can't leave two of your answers standing on one matter: the draft refuses it, naming both proposals.
- **Choices you make in chat:** the LLM records the choice as its own claim, then your confirmation of it (`ai-behaviors-rdf confirm --basis`), whose basis is your message word for word: only your words are stated as yours.
- **#=curate in the session:** its `confirm` and `record` on a session store are inputs too, built with the rest. One that a later answer leaves pointing at nothing refuses the build, naming it; `ai-behaviors-rdf withdraw <session dir> <n>` takes it back.
- **The LLM's choices:** `#proceed` and `#assumptions` lines gain a confidence label. A confirmed choice is asserted; anything less is quoted, a proposal for you to confirm, on a page or in `#=curate`. `ai-behaviors-rdf unconfirmed` lists them.

## Setup

`./install` installs `ai-behaviors-rdf` with bbin. Its dependencies rdf-star-store and simple-made-automated are private GitHub repos: installing needs git access to both. In `rdf/`, `bb test` runs every test against the pinned usages.

A project's own stores: `ai-behaviors-rdf init` creates `store/rdf/<kind>.edn` under `store/root.compose.edn` (copying the pinned `usages/` into a project without one); `ai-behaviors-rdf unconfirmed` and `ai-behaviors-rdf check` run simple-made-automated's `bb unconfirmed` and `bb check` from the same pin, in any project; `check` also checks stores git doesn't track yet, which `bb check` skips. simple-made-automated's merge driver and pre-commit hook (`bb setup`) exist only there: elsewhere, two branches that both write a store conflict as text.

History from before `#rdf` was on: `#=backfill` records a session's past pages, transcript and code into its stores. `ai-behaviors-rdf sidecar <session> <page>@<rev> --kind <kind>` copies a saved revision's questions and options into the sidecar `#rdf` would have written, and `ai-behaviors-rdf confirm --at <instant>` dates a confirmation when the user said it.

## Usage

- `#Design #html #decision-ready #rdf` — every answer on the design pages recorded, with its alternatives
- `#Code #proceed #rdf` — implement unattended; each choice recorded as a proposal unless confirmed
- `#Spec #html #rdf` — open questions and their answers as requirements and decisions

## DO NOT

- Write the project's `store/`: promote with `#=curate`.
- Record your paraphrase as the user's claim: what you add is yours.
- Use it in a project whose kind of claim has no usage, its own or pinned: it records nothing there.

## Pairs well with

- `#html` — answers become claims
- `#proceed` — choices become proposals
- `#=curate` — review the session's claims and promote them
