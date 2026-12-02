# Screen: Podcasts

| Field | Value |
|---|---|
| Status | approved |
| Item | mvp |
| Journeys | J-04 |
| Mockup | design/j04-podcasts.html#podcasts |

## Purpose

Android's Podcasts page with `feat/podcast-new-episodes-and-discovery` (`PodcastsScreen.kt`, `PodcastDiscover.kt`), in the wide window. Opens from Home's Podcasts button.

## Content and states

- **Default:** "Podcasts" title with Add a podcast by RSS; in the branch's order: Continue listening (episodes with progress), New episodes (last 14 days, newest first, Show more / Show less), Your shows, Added by RSS, Browse (Apple Podcasts: Top shows, genres as tiles), then YouTube Music's sections. More per row than the phone.
- **Loading:** section placeholders of the right shape.
- **Empty (no shows followed):** Continue listening, New episodes and Your shows are left out; Browse comes first, with a line "Follow shows and their new episodes show up here."
- **Error (directory unreachable):** no Browse section at all, as on Android; YouTube Music's sections still show.

## Review notes
- 2026-12-02: owner approved.
