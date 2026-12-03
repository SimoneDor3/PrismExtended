# D-011: Podcast branch merged into main before M0

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-03 |
| Answers | - |
| Supersedes | - |
| Source | https://github.com/SimoneDor3/PrismExtended/issues/7 |

## Decision

feat/podcast-new-episodes-and-discovery is merged into main of SimoneDor3/PrismExtended now, as its own pull request, before M0 starts. String conflicts: main's translations win, the branch adds its new English keys, which stay untranslated (shown in English) until translated later. Done when the PR is merged with ./gradlew testDebugUnitTest green. Upstream Yigder/Prism is not touched.

## Why

F-007 and mvp.md promise podcasts as on Android including this branch; M5 ports its podcast model and M6 builds Android sync on it. It is already 177 commits behind main and only strings.xml files conflict, so merging early is cheapest.

## Consequences

M1/M2 read the Android Settings and Home code with the branch in; the Android release ticket (how M6 ships) builds on main with podcasts.
