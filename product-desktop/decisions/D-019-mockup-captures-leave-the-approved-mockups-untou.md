# D-019: Mockup captures leave the approved mockups untouched

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-03 |
| Answers | - |
| Supersedes | - |
| Source | https://github.com/SimoneDor3/PrismExtended/issues/16 |

## Decision

S0.6 adds no hooks to the approved j0*.html mockups: it opens each screen by its #address, reaches each state by clicking its review-toolbar button (data-st), and hides the review toolbar and notes with CSS injected only at capture time; the files stay byte-for-byte as approved. If a state still cannot be reached, that case goes to the owner to decide; there is no blanket permission to edit mockups. Only the themes a mockup shows are captured as reference PNGs; other themes (e.g. light where a mockup shows only dark) have no reference picture and are checked by the UI reviewer against system.md, then by the owner's one-time PNG approval (D-017).

## Why

The mockups already expose every screen by #hash and every state as a clickable toolbar button, so hooks are unnecessary; approved artefacts should not change.

## Consequences

render-mockups.ps1 drives the hash + toolbar and injects CSS; plan open point 11 is answered with no hooks.
