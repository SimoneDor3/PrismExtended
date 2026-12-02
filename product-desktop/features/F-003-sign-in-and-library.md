# F-003: Sign-in and library

| Field | Value |
|---|---|
| Label | MVP |
| Journeys | - |
| Decisions | D-002, D-005, D-006, D-009 |

## Goal

Sign in with the YouTube Music account (or use Prism without one, as on Android) and see playlists, likes, albums, artists and Prism's own playlists and folders.

## Scope

- In: sign-in sent by the paired phone (D-009), sign-out; Library as on Android: tabs (playlists, albums, artists, songs, history), list/grid views and columns, folders, pins, starred artists, Prism's own playlists and saved albums without an account, YouTube Music's playlists, likes, albums, artists and uploads; making, renaming, editing and deleting playlists; like / not for me.
- Out: a Google login window on the PC (F-001, D-009); Library tiles whose feature waits (Downloads F-010, Local files F-016, Replay F-012) and the ones the MVP has no part for (Listen together, Blend, Recognized, Import playlists): hidden, as Home does (D-007).

## Acceptance criteria

- **AC-001** Given a paired phone signed in to YouTube Music, when the listener taps "Sign the PC in" on the phone, then Prism Desktop is signed in to the same account with its name and picture, without typing a password. Verified by a test with a fixture sign-in sent over the link, and by the owner end to end.
- **AC-002** Given a signed-in PC, when Library opens, then it shows the account's playlists, likes, albums, artists and uploads as Android does. Verified by a test against recorded YouTube Music responses.
- **AC-003** Given no account, when the listener makes playlists or saves albums, then they are kept locally and synced with the phone (D-005), as on Android. Verified by a test on the local database.
- **AC-004** Given Library's options (tabs, list or grid, columns, folders, pins, starred artists), when one is set, then Library looks and behaves as Android's does. Verified by headless renders per option.
- **AC-005** Given a playlist, when the listener makes, renames, edits or deletes it, or likes a song, then the change reaches YouTube Music (for account playlists) and the phone at the next sync. Verified by tests with recorded responses and a sync test.
- **AC-006** Given a signed-in PC, when the listener signs out, then the account's session is removed from the PC and the phone stays signed in. Must not leave the session on disk. Verified by a test that checks the stored data after sign-out.

## Open points

- None.
