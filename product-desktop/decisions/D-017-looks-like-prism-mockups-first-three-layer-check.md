# D-017: Looks like Prism: mockups first, three-layer check, one sign-off

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-03 |
| Answers | - |
| Supersedes | - |
| Source | https://github.com/SimoneDor3/PrismExtended/issues/13 |

## Decision

The approved desktop mockups (design/j0*.html) are the reference for every screen; the Android screenshots in docs/screenshots are secondary, for parts, order, icons and colour roles where a mockup is silent. Three layers: (1) element-tree snapshot tests check parts, order, labels and focus exactly on every build; (2) the UI reviewer judges visual drift against the mockup on every [UI] slice; (3) the owner approves each screen's PNG once, after which a test flags any change. Strictness: the element tree must match exactly; an approved PNG may differ by at most 0.5% of pixels (GPU anti-aliasing noise); beyond that the test fails, and a deliberate visual change needs the owner's re-approval. Measure 3 is signed off once on the S7.1 parity sheet: every screen and state, dark and light, as mockup | desktop render | Android screenshot where one exists.

## Why

Rune's headless render gives PNG + element tree + scripted keys (research #3), so structure can be checked exactly and pixels approximately; phone screenshots are portrait phone layouts, so they cannot be the pixel reference for a PC window; the owner already approved the mockups as Prism's look at desktop size.

## Consequences

app/tests/render.rs keeps tree snapshots and approved PNGs with a 0.5% diff threshold; re-approval goes through the owner; S7.1 builds the three-column sheet.
