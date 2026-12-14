# RDF

Record what the user decides and what you choose as RDF-star claims, in the session's own stores.

## Why this exists

`#html` keeps a page's answers as raw values in `decisions.jsonl`: nothing says who decided, when, why, or which options lost. Choices the LLM makes for the user under `#proceed` are recorded nowhere but the response. `#rdf` writes both as claims in the shape [simple-made-automated](https://github.com/roterski/simple-made-automated)'s conventions define, using [rdf-star-store](https://github.com/roterski/rdf-star-store): each claim says who stated it, whether a person or an LLM, when and why, and lost options stay as quoted alternatives. It combines with any mode.

## How it works

- **Where:** a store per kind (decisions, assumptions, requirements, bugs) in the html-channel session's directory, `ai/html-channel/<session>/rdf/<kind>.edn`. Writing there counts as page-like output, so `#Frame`, `#Research` and `#Design` can record; the project's own `store/` is never written: `#=curate` promotes.
- **Vocabulary:** the project's `usages/<kind>.edn`, else `$SMA_HOME/usages/<kind>.edn` from a simple-made-automated checkout.
- **Page answers (with `#html`):** with each page revision the LLM writes `<page>@<rev>.claims.edn`, a sidecar holding the questions' and options' texts and each question's kind. On done, `ai-behaviors-rdf draft` turns the answers and the sidecar of the revision each was given on into entries: the chosen option asserted and stated by the user, the others quoted and stated by the LLM that wrote them. The LLM then adds claims for answers no option fits (a note, a free value), always as its own (`origin :llm`), and `ai-behaviors-rdf record-page` records draft and additions. The tool refuses additions that would change, replace or annotate what the user stated.
- **Confidence and condition:** each question carries its own confidence (low, medium, high); left blank, none is recorded, and a rating needs one. Each page carries the condition you answered in (focused, energized, ordinary, tired, rushed, distracted, other), with a text field for other, each in its own section. The LLM's confidence lives on the LLM's own claims, never on yours.
- **Bugs:** in `#Test`, `#Review` and `#Debug` a fix you pick is a decision. A finding you leave open or work around is recorded as a bug, in simple-made-automated's shape: the bug (description, symptom), the components it affects (`<s>.component/<slug>`, shared across the session), and your claim that it affects each. Work around also records your decision, and the workaround's text on the bug. A finding that is a bug already recorded names it, and your picks add to that bug, reopening it if it was fixed. Once its fix lands, a later page asks whether the bug is fixed; Fixed withdraws your own affects claims; others' stay, and the draft lists them. How it was fixed is recorded on the bug once no affects claim is left. Closing a bug you already closed records nothing. The LLM records no bug claims of its own.
- **Proposals:** a page can also put the LLM's recorded claims and ratings to you. Confirm a claim or pick its proposed value, and your confirmation is recorded on the same triple; pick a rating's other value and it's your own rating; Reject records your rejection (`:claim/rejected true`), which `bb unconfirmed` counts as settled. Answering again on a later page re-rates: your new answer stands and your earlier one is withdrawn in the same entry, its reason replacing the earlier one; the same answer again writes nothing (`:already`). One page can't leave two of your answers standing on one matter: the draft refuses it, naming both proposals.
- **The LLM's choices:** `#proceed` and `#assumptions` lines gain a confidence label. A confirmed choice is asserted; anything less is quoted, a proposal for you to confirm, on a page or in `#=curate`. `bb unconfirmed` in simple-made-automated lists them.

## Setup

`./install` installs `ai-behaviors-rdf` with bbin. Set `SMA_HOME` to a simple-made-automated checkout for projects without their own `usages/`. In `rdf/`, `bb test` needs `SMA_HOME` too; `bb test:unit` runs without it, skipping the tests against its usages.

## Usage

- `#Design #html #decision-ready #rdf` — every answer on the design pages recorded, with its alternatives
- `#Code #proceed #rdf` — implement unattended; each choice recorded as a proposal unless confirmed
- `#Spec #html #rdf` — open questions and their answers as requirements and decisions

## DO NOT

- Write the project's `store/`: promote with `#=curate`.
- Record your paraphrase as the user's claim: what you add is yours.
- Use it in a project with no usages and no `SMA_HOME`: it records nothing there.

## Pairs well with

- `#html` — answers become claims
- `#proceed` — choices become proposals
- `#=curate` — review the session's claims and promote them
