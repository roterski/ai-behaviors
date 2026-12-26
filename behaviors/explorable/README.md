# Explorable

Explain in depth, so you build understanding by doing, wherever doing helps.

## Why this exists

Asked to explain a complex topic, an LLM writes a wall of prose or a list of terms: every concept at once, none of them motivated, nothing to try.
The explanations people remember work differently.
[Ciechanowski's articles](https://ciechanow.ski/archives/), [Bret Victor's explorable explanations](http://worrydream.com/ExplorableExplanations/) and [Nicky Case's explorables](https://blog.ncase.me/explorable-explanations/) let you act on an idea and see what follows.

`#explorable` asks the LLM to choose the form from the goal, part by part, instead of filling in a format.

## How the form is chosen

For each part of the topic, before writing:

1. **Goal:** what you should be able to do afterwards.
2. **Activity:** what you do to get there. Read, predict, attempt, build, break, compare, explore, or anything that fits.
3. **Form:** what allows that. Prose, a table, a still picture, or something to drive.

There is no required number of sections, and a part needs no interactive.
One arc that often works is phenomenon → toy → naive model → failure → fix → payoff.
The LLM says in one line whether it leads you along a path or you choose your own, and why.

What is guaranteed: claims have sources, simplifications and limits are stated, and every interactive responds and changes something you can name.
The page closes with **Limits** (where the explanation stops being true) and **Sources**.

## Rules

- Research the topic before writing. Every factual claim and every constant in a simulation has a source, or is listed under Sources as illustrative.
- Under a mode that excludes research (`#=frame`), explain only from what the conversation already holds, and say so in the first line.
- With `#html`, the page follows html-channel's [EXPLORABLE.md](https://github.com/roterski/html-channel/blob/main/EXPLORABLE.md), which owns how the page is built: markup, the kit's controls (scrubbable numbers, state links, timelines, a global pause, KaTeX), small patterns to combine, and the checks.
- The page is report-only, unless the explanation leads to choices you should make. Then it's a decision page with each question next to the section it's about. "What's still unclear?" belongs in chat, not on the page.

## DO NOT

- Add an interactive that doesn't change anything the reader can name.
- Simplify silently, or end without saying where the model breaks.
- State a constant without a source or an "illustrative" label.

## What `#html` adds

html-channel's `check_page` runs two checks on an explorable page:

- **A lint:** Limits and Sources headings, labeled controls.
- **An interaction probe:** it drives every instrument's controls in headless Chrome and reports any instrument that doesn't change (`inert`).

The LLM fixes what they report before giving you the URL.
They can't judge whether the explanation is good; the checklist in EXPLORABLE.md covers what the tools can't.

## Requires

`#html` needs html-channel 1.2.0 or newer (`html-channel version`).
Older versions lack the patterns, and still demand an instrument in each of 6–12 sections. Update with `bbin install io.github.roterski/html-channel`.

## Pairs well with

- `#html` — the interactive page this behavior is designed for
- `#atlas` — a map you walk, with interactives in the nodes that need them (with `#html`)
- `#=research` — investigate a topic and report it as an explorable
- `#=tour` — a codebase subsystem explained with instruments
- `#=mentor` — teaching, with the explorable as the lesson
- `#epistemic` — confidence labels on claims, for topics where sources disagree
- `#statecharts` — concepts that are modes and events get a statechart you drive

## Doesn't combine well with

- `#zoom`: it shows one level per step and waits for you to pick the next; an explorable is one long page that goes all the way down.
- `#file`: both claim the structured output. Pick one.

## Known limitations

- Not yet evaluated across topics. The checks can't tell whether a page explains well.
- The probe drives controls with synthetic events. A drag-only instrument whose handler checks `event.isTrusted` is reported `unprobed`, and needs checking by hand.
- Ciechanowski-scale pages (dozens of hand-built 3D demos) are out of reach. Expect small, focused interactives.

## Common prompts

- `How does TCP congestion control work? #=research #explorable #html`
- `Explain our job scheduler #=tour #explorable #html`
- `Explain how consensus works #atlas #explorable #html`
- `#=mentor #explorable` — the lesson as a markdown document
