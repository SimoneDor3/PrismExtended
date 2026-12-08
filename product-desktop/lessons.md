# Lessons: Prism Desktop

What past builds taught. Every plan reads this file. Chef adds lines with `chef.py lesson`.

## For the product

- 2026-12-06 mvp: A slice that ports code must pin every public signature in the plan (return types, enums, test hooks); S0.4's tester stopped twice on interface gaps.
- 2026-12-08 mvp: Every slice entry names its public interface (module, types, functions, errors, test hooks) before the tester starts; S1.1 and S1.2 lacked one and cost a planner round each
- 2026-12-08 mvp: A rule that limits a structured value (JSON list, set) must cut whole entries and keep it parseable; a byte cut cost S1.4 a round
- 2026-12-08 mvp: Reviewers read code, not pixels: put the owner's render check against the mockup before the reviews, so a missing colour costs no extra round (S1.5)

## For Chef

Proposals for the owner to take to Chef's repository. Chef never changes its own rules on its own.
