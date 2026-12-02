# Screen: First sync

| Field | Value |
|---|---|
| Status | approved |
| Item | mvp |
| Journeys | J-01 |
| Mockup | design/j01-first-run.html#sync |

## Purpose

Show what is coming from the phone the first time, so the listener knows their Prism is arriving. Later syncs are silent (D-010).

## Content and states

- **Loading (default):** "Bringing your Prism" with the account's name and picture; a list with a mark per part: Your account, Looks and settings, Home, Library and playlists, Listening history, Podcasts, Downloads list. Each goes waiting → bringing (with "1,240 of 3,800") → done. A button **Go to Home** appears as soon as account, looks and Home are in; the rest carries on in the background.
- **Done:** all parts marked; goes to Home by itself after a moment.
- **Error (link dropped / bundle bad):** "The connection to <phone> dropped. Nothing was changed. Prism will try again by itself." Buttons: **Try now**, **Go to Home**.
- **Empty (phone has nothing yet):** "Your phone's Prism is new too. You're all set." → Home.

## Review notes
- 2026-12-02: the account picture is a person's picture (initial), not a rainbow.
- 2026-12-02: owner approved.
