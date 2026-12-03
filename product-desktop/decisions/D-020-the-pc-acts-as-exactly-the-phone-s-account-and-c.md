# D-020: The PC acts as exactly the phone's account and channel

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-03 |
| Answers | - |
| Supersedes | - |
| Source | https://github.com/SimoneDor3/PrismExtended/issues/17 |

## Decision

The PC always acts as exactly the account and channel the phone signed it in with, brand channel and second Google account included. The ytmapi-rs wrapper adds X-Goog-AuthUser (from auth_user) and onBehalfOfUser (from data_sync_id) as Android does (InnerTube.kt:93-150), through its own auth token type; if the crate's traits do not allow that, a small fork pinned by commit with an upstream PR (the D-013 pattern). Spike S0.4 verifies it against the owner's real account. No channel picker on the PC in the MVP: it follows the phone's sign-in, and switching means signing in again from the phone. If S0.4 finds the context cannot be applied safely, the PC refuses a brand-channel or second-account sign-in with a clear message instead of falling back to the main account; a plain main-account sign-in still works.

## Why

Android supports brand channels and second accounts and the phone sends both values; ytmapi-rs ignores them (research #5), so without them the PC would silently read and write likes and playlists on the wrong account.

## Consequences

S0.4 tests a brand/second-account request; S1.3 stores auth_user/data_sync_id with the session (D-016) and applies them; no picker screen.
