# D-025: The one-time switch to fork releases is done by hand

| Field | Value |
|---|---|
| Status | proposed |
| Date | 2026-12-04 |
| Answers | - |
| Supersedes | - |
| Source | - |

## Decision

Refines D-024 (7). The Prism on the phone checks Yigder/Prism, so it never offers a fork release and the updater's signature-change path can't make the first switch. The owner does it once by hand: a Prism backup saved outside the app, uninstall, install Prism.apk from the fork's first release (v1.8.9.1, published 2026-12-05), restore. Fork builds check the fork, so every later update goes through the updater as usual.

## Why

Found while building #26: UpdateChecker.REPO is baked into each build, and the installed upstream build points at Yigder/Prism.

## Consequences


