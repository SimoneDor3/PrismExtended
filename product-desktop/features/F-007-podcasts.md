# F-007: Podcasts

| Field | Value |
|---|---|
| Label | MVP |
| Journeys | - |
| Decisions | D-002, D-003, D-005, D-006 |

## Goal

Podcasts as on Android, including feat/podcast-new-episodes-and-discovery: YouTube Music and RSS shows, new episodes, discovery from Apple's directory, speed, skip and resume.

## Scope

- In: the Podcasts page in the branch's order (Continue listening, New episodes, Your shows, shows added by RSS, discovery, YouTube Music's sections); YouTube Music podcasts; shows added by RSS feed (`data/podcast/Rss*.kt`, with `RssGuard`'s checks); New episodes (last 14 days, without played ones); discovery from Apple's public directory (Top shows, genres and kinds as tiles, search) adding a show by its own feed (`PodcastDirectory.kt` on the branch); episode pages; speed, skip buttons, skip silence in episodes; resume where the listener stopped; the Podcasts button on Home; followed shows and progress synced (D-005, D-006).
- Out: downloading episodes (F-010).

## Acceptance criteria

- **AC-001** Given the Podcasts page, when it opens, then its sections come in the branch's order and look as Android's. Verified by a headless render compared with the branch's Android build.
- **AC-002** Given an RSS feed address or a show picked in discovery, when the listener adds it, then the show is followed by its own feed and its episodes play. Must not follow a feed `RssGuard` refuses. Verified by tests with fixture feeds, a good one and a refused one.
- **AC-003** Given Apple's directory, when the listener opens Top shows, a genre or a kind, or searches, then the shows match what the branch's Android build shows for the same country. Verified by a test against recorded directory responses.
- **AC-004** Given followed shows, when New episodes is built, then it lists the last 14 days' episodes of RSS shows and YouTube Music's followed shows, without the played ones, newest first. Verified by a test with fixture feeds and fixed dates.
- **AC-005** Given an episode played part way, when the listener comes back on the PC or the phone after a sync, then it resumes where they stopped. Verified by a sync test with two fixture states.
- **AC-006** Given an episode playing, when the listener changes speed, uses the skip buttons or turns on skip silence for episodes, then playback does so through mpv, as on Android. Verified by tests on mpv's settings.

## Open points

- None.
