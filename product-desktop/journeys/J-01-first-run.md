# Journey: First run, pair and sign in with the phone

| Field | Value |
|---|---|
| Status | approved |
| Persona | The owner, Prism already on the phone |
| Features | F-009, F-003, F-008 |

## Goal

"I open Prism on my PC for the first time and want my phone's Prism there: my account, my library, my Home."

## Steps

1. **Welcome:** Prism's welcome, as the TV's (`TvWelcomePage`): "Sign in with your phone" or "Continue without an account".
2. **Pair:** a code and a QR code on screen; on the phone, Prism → Devices finds "Prism on <PC name>", the listener types or scans the code and says yes to sending the sign-in (`TvPairPage`, signIn = true).
3. **First sync:** the PC shows what is arriving (history, likes, playlists, Home layout, looks, podcasts, the downloads list) with progress; Home appears as soon as the account and layout are in.
4. **Home:** the phone's Home, in the PC's wide layout. Sync carries on by itself from now on (D-010).

## Edge cases

- Phone not on the same Wi-Fi / Prism not open on it: the page says so in plain words and keeps waiting.
- Wrong code: refused, with Android's limits on tries.
- Phone not signed in: pairing still works; the PC continues without an account and syncs Prism's own library.
- Continue without an account: Home as an anonymous Android Prism; pairing later from Settings → Devices.
- First sync cut off: nothing half-applied (F-009 AC-006); it resumes on the next try.

## Screens

- `design/welcome.md`, `design/pair.md`, `design/first-sync.md`, `design/home.md`
- 2026-12-02: owner approved.
