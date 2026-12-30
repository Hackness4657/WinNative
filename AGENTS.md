# Agent instructions

Before building an idea, read `docs/PRINCIPLES.md` and `docs/GOALS.md`.

Record one verdict with evidence:

- `PASS`: the idea fits the principles and does not miss a goal guardrail.
- `CLOSE`: it can fit after a named fix. Make that fix, then build.
- `FAIL`: it conflicts with a principle or a must-not-regress guardrail. Do not build it.

Ask Ming-yo only when the principles and goals do not decide the case. Mark that item (待確認).

Anything code can check stays a test or a lint. Run `sh tools/check_decision_docs.sh` after editing these docs. Input, option-off identity, fallback, and HUD `n/a` rules stay in unit tests.
