# D-009: Sign-in: the phone signs the PC in

| Field | Value |
|---|---|
| Status | accepted |
| Date | 2026-12-02 |
| Answers | - |
| Supersedes | - |
| Source | owner, 2026-12-02 |

## Decision

Prism Desktop signs in to YouTube Music only through the paired phone, which sends its sign-in as it does for a TV (Handoff.sendSignIn, SIGN_IN_KEYS); ytmapi-rs uses that browser session. A Google login window on the PC (WebView2) belongs to F-001, the version for listeners without the phone app.

## Why

Owner's choice. One tap, no password typed on the PC, the Android code exists. Embedded login windows add a dependency and Google sometimes blocks them; they matter only to listeners without the phone (F-001).

## Consequences


