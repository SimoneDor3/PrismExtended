# Coding standards

What a review checks and a machine can't. Kotlin contributions also follow `CONTRIBUTING.md`.

## When changing upstream's files (`app/`, `core/`, `desktop/`)

- Keep the fork's change small and in its own file where possible: every line changed in upstream's files can stop the next catch-up.
- Wire dependencies by hand in `AppContainer.kt`; never turn on R8. A new library needs a GPL-compatible license and an entry in `LicensesPage.kt`.

## When porting Android's behaviour to Rust

- Name the Kotlin source in the doc comment (`stream.rs`: "a port of the parts of Android's `StreamResolver.kt` the PC needs"), and check the port with a parity fixture.
- Port what Android's callers do afterwards too: "Not for me" also goes to the next song, deleting a playlist also unpins it, removing an album also removes its other edition.

## When something leaves the process (network, yt-dlp, mpv, the phone)

- Check ids and addresses before handing them on (`is_video_id`, `is_stream_url`), and give every wait and every read a limit (`YT_DLP_LIMIT`, `YT_DLP_OUTPUT`).
- The YouTube session goes only to YouTube. No telemetry, and no account data in logs, fixtures or recordings that are committed.

## When writing to the desktop database

- A synced row sets `changed_at` with every change; a removal sets `deleted = 1` and keeps the row.

## When writing Rust

- `core` has no UI. What reaches the outside sits behind a small trait with a test fake (`Audio`, `Radio`), and the UI never waits for it.
- `expect` only for what cannot fail, saying why; anything else returns an error. Each `unsafe` block has a `// SAFETY:` line.

## When the UI shows a change before the core has made it

- Make it through `Pages::go_ahead`: a state the core published before it handled the ask must leave the newer press standing.
- Hold what a drag or a dialog is about by its id, and send only what the listener changed since it opened: the page can change under it.

## When testing

- Name a test after what it proves, with its feature and criterion when it has one (`f005_ac009_a_cut_song_plays_on_from_the_same_place`). Cover the awkward moments: late, twice, cut short, offline.
