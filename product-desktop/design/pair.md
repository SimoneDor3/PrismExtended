# Screen: Pair with your phone

| Field | Value |
|---|---|
| Status | approved |
| Item | mvp |
| Journeys | J-01, J-05 |
| Mockup | design/j01-first-run.html#pair |

## Purpose

The TV's "Sign in with your phone" page (`TvPairPage`, signIn = true; screenshot `docs/screenshots/tv-pair.jpg`) for the PC: numbered steps, the code, a QR code, and what is happening. Also opened from Settings → Devices to pair later.

## Content and states

- **Default (waiting):** title "Sign in with your phone"; steps: 1 open Prism on your phone on the same Wi-Fi; 2 on the phone, Settings → Devices, tap "Prism on <PC name>"; 3 enter this code; 4 tap "Sign in on this PC". The code large (`185 557`), the QR code beside it, "Waiting for your phone…" in the accent.
- **Phone asking (loading):** "Your phone is pairing…" with a spinner; the code stays.
- **Paired, waiting for the sign-in:** "Paired with <phone>. Say yes on your phone to sign this PC in."
- **Error, wrong code:** "That code didn't match. A new one is on screen." New code shown; after Android's limit, "Too many tries. Wait a minute and try again."
- **Error, nothing on the network after 30 s:** a calm hint, not a dead end: "Not finding your phone? Check it's on the same Wi-Fi and Prism is open." The code stays valid.
- **Empty:** not applicable.
- Back / Esc returns to Welcome (first run) or Settings.

## Review notes
- 2026-12-02: owner approved.
