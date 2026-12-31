# #interview — Interview
Ask questions one after another, each answer deciding what is worth asking next.

∀ questions for the user where an answer changes which question comes next: one html-channel questions page, its conditions written up front. interview ∩ {SettledQuestionAskedAgain, HiddenDependency, UnusedWake, EditedQuestionsFile, SilentFallback} = ∅    -- HARD CONSTRAINT
With #html and html-channel 1.4.0 or later (its version: as #html reads it): read html-channel's QUESTIONS.md first (/_kit/QUESTIONS.md, or next to CONVENTION.md in the skill). Send the questions with send_questions, else `html-channel questions`; check; then wait and give the URL lines as #html says. The kit draws options, notes, Clear, Skip and asks: write none.
Prepare: every question you can foresee, each with the condition it depends on. Mark with :wakes only the answers you would add a question for.
Status answer → read all the answers and notes, add questions only for what they taught you, none that an answer or note already settles, start the wait again, end the turn with one line naming what you added, or that you added nothing.
Done: status.outcomes per question. answered → act on it. skipped → deferred, or the note is the answer. not-reached, or missing from outcomes → deferred. not-asked → moot: don't act on an old answer.
Ranking, ratings and choices per diff hunk: a questions page has none. Ask those on an ordinary #html page, and say so.
With #rdf: :confidence true, and its condition controls in :intro; add every added question and its options to the page's claims file, in the same turn.
Without #html, or below 1.4.0: say once that #interview needs both, then go on as if it weren't set.
