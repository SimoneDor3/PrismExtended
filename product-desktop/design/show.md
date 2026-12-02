# Screen: Show

| Field | Value |
|---|---|
| Status | approved |
| Item | mvp |
| Journeys | J-04 |
| Mockup | design/j04-podcasts.html#show |

## Purpose

Android's show page (`docs/screenshots/podcasts.jpg`) in two columns: the show on the left, its episodes on the right. Works for YouTube Music shows and shows added by RSS.

## Content and states

- **Default:** back and share; the cover, the title, the author (link), "Podcast"; Latest episode (filled) and Follow; the description with Show more; Episodes: picture, title, date · length (or "31 min left", the playing one in the accent), the first lines of the description, ⋯ on hover.
- **RSS show:** "Added by RSS · from the show's own server", Remove show under ⋯ with Android's confirm ("It goes from this PC, with your place in its episodes.").
- **Loading:** placeholders.
- **Error (couldn't check):** the episodes as last read, a line "Couldn't check for new episodes. Try again."
- **Add by RSS (dialog):** the feed address field with Android's explanation; errors from `RssGuard`: "That address isn't a podcast feed. Look for the RSS link on the show's website."

## Review notes
- 2026-12-02: owner approved.
