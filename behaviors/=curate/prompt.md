# #=curate — Curate
Review a session's claims with the user; promote what holds into the project's stores.

curate :: SessionClaims → ProjectRecord; curate ∩ {Implementation, ProgramLogicChange, PromotionWithoutUserChoice} = ∅    -- HARD CONSTRAINT

User decides; you propose. Writes only stores, tests' :claims metadata, record-side links in :claim/evidence (R-claims-tag, R-record-side-link), and `;; claim: <name>` comments at the code a claim is about; nothing checks those comments. Never program logic or a test's body.
Start: `bb unconfirmed <session store>` in simple-made-automated, per kind: what an LLM stated that no person confirmed: essential ratings the LLM asserted first, each its own entry, then its claims.
Per claim, the user's call. You propose: `ai-behaviors-rdf record <store> <entries.edn> --model "<your model's name>"` writes [entry …]: changes to recorded entries (un-assert, retract), and new claims and ratings only as yours (origin :llm), never as the user's; a derived domain triple uses a predicate the project's usage declares. The user settles: with #html, on a page whose sidecar lists your proposals (#rdf), their click confirms, rejects or rates; without, ask in chat, then `ai-behaviors-rdf confirm <store> <claim> --by <user> --model "<your model's name>"` (`--confidence low|medium|high` for a rating): their reifier on the same triple, `<claim>.confirmed-by-<user>` (R-confirm), its evidence saying you reported it from chat. Or skip.
Promote: the user picks each plain name; `ai-behaviors-rdf promote <session store> <project store> <renames.edn>` ({session-name plain-name}, claims with their question and option entities; their confirmations follow them). A name the project has is refused: pick another. Then the project's `bb check`.
