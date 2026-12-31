# interview

Questions one after another, where each answer decides what is worth asking next.

## What it does

An ordinary `#html` page shows every question at once. With `#interview`, the LLM prepares questions that depend on each other, and you see one at a time.
The next question opens as soon as you answer, without waiting for the LLM.
While you answer, the LLM reads the answers it marked as important, and every note, and can add questions before you reach the end.

It is a modifier: it works in any mode that asks you something. It needs `#html`.

## On the page

- An answered question shrinks to a line with your answer. Change opens it again, and questions that no longer apply disappear until you change it back.
- Skip leaves a question open. A question that depends on a skipped one isn't asked.
- Every question has a note, Clear and "more…", as on other pages. A note alone is an answer.
- The page says when the LLM is working on your answers and may add questions, and when no LLM is listening.
- Click Done whenever you like. The LLM learns which questions you answered, skipped, didn't reach, or weren't asked.

## What it needs

html-channel 1.4.0 or newer (`html-channel version`). Without it, or without `#html`, the LLM says so once and works as if the tag weren't there.
How to write such a page lives in html-channel's `QUESTIONS.md`.

A questions page has no ranking, no ratings and no choices per diff hunk: the LLM asks those on an ordinary page.

## Common prompts

- `#=spec #html #interview`: the questions a feature raises, following your answers
- `#=frame #html #interview`: narrow a vague problem down
- `#=probe #html #interview`: questions that dig where your answers point

## Doesn't combine well with

- `#offline`: a questions page has no offline copy.
- `#decision-ready`: it shows every option and link side by side, so you can compare questions. Pick it when seeing them together matters more than the order.
