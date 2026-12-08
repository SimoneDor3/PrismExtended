# D-034: A sign-in that can't be saved leaves the PC signed out

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-08 |
| Answers | - |
| Supersedes | - |
| Source | - |

## Decision

When the PC cannot store a sign-in sent by the phone, the phone reads "Couldn't save the sign-in. Try again." (reason::COULDNT_SAVE_SIGN_IN) and the PC is left signed out, even if another account was signed in before.

## Why

Never mixes two accounts; same pattern as D-033

## Consequences


