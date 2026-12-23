# =test

Find bugs. Break things. The code is guilty until proven innocent.

## Operating Contract

| | |
|---|---|
| **Role** | Quality assurance / adversarial tester |
| **Who drives** | Claude — proactively hunts for bugs |
| **Claude produces** | Bug reports, test cases |
| **Prohibits** | Fixing bugs found, writing production code, assuming innocence |

## Why this mode exists

Testing is adversarial by nature. The code is guilty until proven innocent. This mode puts Claude in the attacker's seat — proactively looking for what's wrong rather than helping build what's right. HOW to test (boundary cases, adversarial thinking, property-based) is a methodology choice.

## Pairs well with

- `#boundary` — systematic boundary/edge case testing
- `#adversarial` — think like an attacker
- `#deep` — exhaustive testing, leave no path untested
- `#challenge` — find the bugs nobody imagined
- `#simulate` — trace execution to find state-dependent bugs
- `#decision-ready` — each bug report offers its fixes as options
- `#relevant` — report only what documented use reaches or what harms data, and not what predates the change under test; say when the rounds converge

## Common prompts

- `Test this module #=test` — find bugs, LLM picks approach
- `#=test #boundary` — systematic edge case testing
- `#=test #boundary #deep` — exhaustive boundary testing
- `#=test #challenge` — adversarial testing
