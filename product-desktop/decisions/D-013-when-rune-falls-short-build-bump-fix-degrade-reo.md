# D-013: When Rune falls short: build, bump, fix, degrade; reopen only for headless render

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-03 |
| Answers | - |
| Supersedes | - |
| Source | https://github.com/SimoneDor3/PrismExtended/issues/9 |

## Decision

The partial Rune pieces (colour mesh, network images, drag to reorder) are built in the app's own widgets (app/src/widgets.rs) without waiting on Rune. Home carousels scroll freely with momentum and no snapping in the MVP; snapping is added only if the UI reviewer or the owner flags it. If a capability the research found supported proves broken in spike S0.2: (a) try a newer dev commit, (b) fix it ourselves, (c) degrade gracefully (solid tinted surface instead of blur, fixed 400/600 weights instead of variable weight); (d) reopen D-001 only if headless render cannot work. Fixes to Rune itself live in a fork under the owner's account (SimoneDor3/rune), pinned by commit via [patch.crates-io], are offered upstream as a pull request, and the workspace returns to upstream once merged.

## Why

Rune research (#3): blur, variable weight, headless render, HWND supported by source; mesh, network images, drag reorder partial and cheap to build; no scroll-snap. Headless render underpins every screen check and the UI reviewer, so it is the one capability worth changing framework over.

## Consequences

S0.2 records which path each capability took; widgets.rs owns mesh, image loading and the sortable list; D-001 stays in force unless headless render fails.
