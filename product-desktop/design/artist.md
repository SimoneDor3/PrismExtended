# Screen: Artist

| Field | Value |
|---|---|
| Status | approved |
| Item | mvp |
| Journeys | J-03 |
| Mockup | design/j03-find-and-play.html#artist |

## Purpose

Android's artist page (`ArtistScreen.kt`) in the wide window: a banner picture with the name, then Top songs, Albums, Singles, Fans also like, and the artist extras, as on Android.

## Content and states

- **Default:** the banner (artist picture, fading into the page), the name large, monthly listeners, Play, Shuffle, Follow (star), Radio; Top songs in two columns of five; Albums and Singles as carousels; Fans also like (round pictures).
- **Loading:** banner and row placeholders.
- **Error:** "This artist didn't load. Try again."
- **Offline:** what Android keeps offline (the page as last seen) with a line saying it may be out of date.

## Review notes
- 2026-12-02: owner approved.
