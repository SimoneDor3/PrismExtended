# D-035: Sign-out deletes the visitor id too

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-08 |
| Answers | - |
| Supersedes | - |
| Source | - |

## Decision

Sign-out deletes all seven sign-in values, visitor id included, as D-016 says; the next anonymous use gets a fresh visitor id. The PC differs from Android here (Settings.kt:3628-3631).

## Why

Sign-out leaves nothing of the account on the PC

## Consequences


