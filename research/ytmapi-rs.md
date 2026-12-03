# Research: ytmapi-rs coverage and auth (ticket #5, spike S0.4)

Date: 2026-12-03. Method: read the source of ytmapi-rs 0.3.4 (latest on crates.io, published 2026-11-07), repo `nick42d/youtui`, `ytmapi-rs/` at commit d381ea4 (2026-11-28), against Prism Android at `app/src/main/java/com/prism/music/`. No account was signed in and no request was made to YouTube Music. Everything below is from reading code, not from running it, so each "yes" means "the query exists and builds the same request", not "verified live". S0.4 is where it gets verified.

## Short answer

1. **Yes, ytmapi-rs signs in from a cookie string.** `YtMusic::from_cookie(&str)` builds a `BrowserToken` (`ytmapi-rs/src/auth/browser.rs`). OAuth also exists (`OAuthToken`, device-code flow) but needs an OAuth client id and secret and a user login, so it does not fit D-009. Use the browser token.
2. **The phone's `cookie` is enough for a personal account; the other sign-in keys are not used by the crate.** `SIGN_IN_KEYS` (`connect/Handoff.kt:793`) is `cookie, visitor_data, data_sync_id, auth_user, account_name, account_email, account_avatar`. ytmapi-rs reads only the cookie. It ignores `visitor_data`, `data_sync_id` (brand channels) and `auth_user` (second Google account). So: default account works; a brand channel or a non-first account would silently act as the default account.
3. **The crate covers most of the MVP's account, library, search, page and playlist-edit needs.** The big gap is **Home** (Quick picks, shelves): no `FEmusic_home` query exists. Explore, charts and moods are also missing (Moods & genres appears in F-008 AC-003). Radio/queue is covered by `GetWatchPlaylistQuery` but needs a parity check against Android's `next` body.
4. **Gaps can be filled without forking.** `Query`, `PostQuery`, `ParseFrom`, `AuthToken` are public traits, so Prism can add its own queries that reuse the crate's token, headers and client. Estimate for M2: about 6 custom queries plus a port of Android's `Parser.shelves` for Home. See "Sizing".

## Auth, in detail

Source: `ytmapi-rs/src/auth/browser.rs`, `src/lib.rs`, `src/auth.rs`, `src/utils.rs`.

- `YtMusic::from_cookie(cookie)` -> `BrowserToken::from_str(cookie, client)`. It (a) trims the string, (b) does one GET to `https://music.youtube.com` with the cookie and a fixed Firefox user agent to scrape `INNERTUBE_CLIENT_VERSION`, (c) pulls the `SAPISID=` value out of the cookie, (d) stores `sapisid`, `client_version`, `cookies`. Every later request sends `Authorization: SAPISIDHASH <ts>_<sha1("<ts> <sapisid> https://music.youtube.com")>`, `Cookie`, `Origin`/`X-Origin` = music.youtube.com. This is the same scheme Android uses (`InnerTube.kt:114-120`).
- The context body is hard-coded in `auth.rs` `raw_query_post`: `clientName: WEB_REMIX`, `clientVersion`, `user: {}`. No `hl`/`gl`, no `visitorData`, no `onBehalfOfUser`. Android sends all of these (`InnerTube.kt:122-136`) and sets `X-Goog-AuthUser` (`InnerTube.kt:146`); ytmapi-rs sends no `X-Goog-AuthUser` on normal queries (the constant `DEFAULT_X_GOOG_AUTHUSER = "0"` is used only by upload).
- **Cookie parsing is brittle.** The crate finds `SAPISID=` then requires a following `;` (`split_once(';')`). A cookie string where SAPISID is the last pair, without a trailing `;`, fails with a header error. It also does not fall back to `__Secure-3PAPISID` as Android does (`InnerTube.kt:116`). Workaround: before calling, append `; ` to the cookie string and, if only `__Secure-3PAPISID` is present, add a synthetic `SAPISID=<same value>` pair (SAPISID and 3PAPISID hold the same value in browser sessions; confirm in S0.4).
- `BrowserToken` has private fields and no constructor from parts, so Prism cannot inject `visitor_data`, `data_sync_id` or `auth_user` through it. Options: (a) accept the default-account limit for the MVP and say so; (b) implement Prism's own `AuthToken` + `LoggedIn` (both are public traits; the "sealed" comment in `auth.rs` is not backed by a `Sealed` bound, but check it compiles in S0.4) and put `X-Goog-AuthUser` in `headers()`. The `user.onBehalfOfUser` field can only be set by a custom `PostQuery`, because the body's `context` is built in `raw_query_post` and then merged with the query's `header()` map (`body.append(&mut q.header())`, so a query returning a `context` key should override it; unverified).
- Token expiry: the code has `TODO: Check for a response the reflects an expired Headers token`. An expired cookie shows up as an error JSON code; the crate returns `Error::other_code`. Prism should map 401/403 to "sign in again on the phone".
- Account name and picture: ytmapi-rs has no `account/account_menu` query, but the phone already sends `account_name`, `account_email`, `account_avatar` in `SIGN_IN_KEYS`, so F-003 AC-001 does not need it.
- Security (F-003 AC-006): `BrowserToken`'s `Debug` prints "Private BrowserToken" (good), but the struct derives `Serialize`, so do not serialize it to disk; keep only the cookie in Credential Manager and rebuild the token at start (one GET at construction).

## Coverage table

Legend: yes = a typed query exists; partial = exists but differs from Android or needs a check; missing = no query. "Port" names the Android call to copy for the gap (`YouTubeMusic.kt` unless noted; `api.post` = signed-in InnerTube POST).

| MVP need | ytmapi-rs query (source) | Status | Android call to port for gaps |
|---|---|---|---|
| Sign-in from cookie | `YtMusic::from_cookie`, `BrowserToken` | yes (see limits above) | `InnerTube.kt` `applyHeaders`, `context` |
| Search, filtered by songs / albums / artists / playlists / podcasts | `SearchQuery` + `FilteredSearch` filters `SongsFilter`, `AlbumsFilter`, `ArtistsFilter`, `PlaylistsFilter`, `CommunityPlaylistsFilter`, `FeaturedPlaylistsFilter`, `PodcastsFilter`, `EpisodesFilter`, `VideosFilter`, `ProfilesFilter` (`query/search/filteredsearch.rs`); unfiltered `BasicSearch` | yes | Android's `search` (line 504) sends `browse` params from `SearchFilter`; check the filter params match |
| Search "Live" filter | none | missing (not an MVP need as written; Android has it) | `searchLive` (line 518) |
| Search suggestions | `GetSearchSuggestionsQuery` (`music/get_search_suggestions`) | partial: Android also reads item suggestions (`searchSuggestionsWithItems`, line 437); check the typed output | line 437 |
| Album page | `GetAlbumQuery` | yes | `album` (549) for extras |
| Artist page (top songs, albums, singles, related) | `GetArtistQuery`, `GetArtistAlbumsQuery` (+ `parse/artist.rs`: top releases, related, songs, videos) | yes / partial for Android's "artist extras" (F-004 scope) | `artist` (750), `artistTopSongs` (866), `related` (851) |
| Playlist page, with continuation paging | `GetPlaylistTracksQuery`, `GetPlaylistDetailsQuery`; paging via `GetContinuationsQuery` / `yt.stream(...)` | yes (note: source comment says it may need the `VL` browse id prefix) | `playlist` (652), `playlistAll` (722) |
| Library: playlists | `GetLibraryPlaylistsQuery` (`FEmusic_liked_playlists`) | yes | `libraryPlaylists` (1070) |
| Library: albums | `GetLibraryAlbumsQuery` (`FEmusic_liked_albums`) | yes | `libraryAlbums` (1087) |
| Library: artists / subscriptions | `GetLibraryArtistsQuery`, `GetLibraryArtistSubscriptionsQuery` | yes | `libraryArtists` (1091), `librarySubscriptions` (1212) |
| Library: songs and likes | `GetLibrarySongsQuery`; liked songs also via `FEmusic_liked_videos` (`library.rs`) | yes | `likedSongs` (1067) reads playlist `LM` |
| Library: history | `GetHistoryQuery` (`FEmusic_history`), `RemoveHistoryItemsQuery`, `AddHistoryItemQuery` | yes | `history`, `historySections` (1215-1221) |
| Library: uploads (list, delete) | `GetLibraryUploadSongs/Artists/AlbumsQuery`, `DeleteUploadEntityQuery` | yes | `uploadedSongsPage` (1102), `deleteUpload` (1117) |
| Like / unlike song | `RateSongQuery` (`like/like`, `like/removelike`) | yes | `like` (1274) |
| "Not for me" (dislike) | `RateSongQuery` with `LikeStatus::Disliked` (`like/dislike`) | yes | `dislike` (1280) |
| Save / unsave a playlist or album to library | `RatePlaylistQuery` | yes | `setLibrarySaved` (1466), `unsavePlaylist` (1489) |
| Subscribe / unsubscribe artist | `SubscribeArtistQuery`, `UnsubscribeArtistsQuery` | yes | `subscribe` (1477) |
| Create playlist | `CreatePlaylistQuery` (`BasicCreatePlaylist`, `CreatePlaylistFromVideos`, `FromPlaylist`) | yes | `createPlaylist` (1390) |
| Rename / description / privacy | `EditPlaylistQuery::new_title / new_description / new_privacy_status` | yes | `editPlaylist` (1401) |
| Delete playlist | `DeletePlaylistQuery` | yes | `deletePlaylist` (1484) |
| Add songs to playlist (skip duplicates) | `AddPlaylistItemsQuery` (`AddVideosToPlaylist`, `AddPlaylistToPlaylist`, `DuplicateHandlingMode`) | yes | `addSongsToPlaylist` (1303; Android's duplicate rule, #159) |
| Remove songs from playlist | `RemovePlaylistItemsQuery` (needs `SetVideoID`) | yes | `removeFromPlaylist` (1419), `playlistSlots` (1376) |
| Reorder a playlist item | `EditPlaylistQuery::swap_videos_order` | partial: swap, not Android's "move before id" | `movePlaylistItem` (1447) |
| Watch playlist / radio (queue, radio when queue ends) | `GetWatchPlaylistQuery` (from video id, playlist id, or both) | partial: Android's `next` body adds `isAudioOnly`, `enablePersistentPlaylistPanel`, `tunerSettingValue`, `params`, and a reload-continuation step added late 2026 (line 811-816); verify the crate's output carries a continuation | `next` (792) |
| **Home feed (Quick picks, shelves) with continuations** | none (no `FEmusic_home` anywhere in the crate; `rg` found none) | **missing** | `home` (349), `fullHome` (360), `Parser.shelves` (`Parser.kt`) |
| Moods & genres, Explore, Charts | `GetMoodCategoriesQuery`, `GetMoodPlaylistsQuery` exist (`recommendations.rs`); no Explore, no Charts | partial (moods) / missing (explore, charts) | `moodsAndGenres` (391), `explore` (398), `charts` (402), `Explore.kt` |
| Podcasts (F-007, not in the ticket's list) | `GetPodcastQuery`, `GetChannelQuery`, `GetEpisodeQuery`, `GetNewEpisodesQuery`, `GetLibraryPodcastsQuery` | yes | `podcast*` (1231-1272) |
| Lyrics (F-006, not in the ticket's list) | `GetLyricsIDQuery`, `GetLyricsQuery` (plain only) | partial: Android also reads synced lyrics | `lyrics`, `syncedLyrics` (955-964) |
| Account name and picture | none (`account/account_menu`) | missing but not needed: phone sends them | `accountInfo` (1025) |
| Brand channel, second Google account, language and region | none (context fixed) | missing | `InnerTube.kt` `context`, `onBehalfOfUser`, `hl`/`gl`, `X-Goog-AuthUser` |
| Stream URLs | none by design | out of scope: yt-dlp (D-002) | n/a |

## What ytmapi-rs gives and costs

- Gives: auth and request signing, ~60 typed queries with continuation streaming (`YtMusic::stream`), `json_query` / `raw_json_query` that return the raw response for any query (useful for the "record about 20 responses" fixtures in S0.4), MIT licence, edition 2024, active upkeep (release 2026-11-07, commit 2026-11-28).
- Costs: typed outputs follow the crate's idea of a page, not Prism's. Android's `Parser.kt` (567 lines) pulls more detail (shelf styles, artist extras, pins). For screens that must match Android pixel for pixel (F-004 AC-002), plan to read `json_query` output with Prism's own extraction where the typed struct lacks a field.
- Constructing the token makes one network GET; the crate's fixed Firefox user agent is used for that call; some queries in `search.rs` carry `#[deprecated = "... see issue #353"]` (library-scope search), so do not build on those.

## Gap list and sizing for M2

Gaps, in the order the MVP needs them:

1. **Home**: `FEmusic_home` browse plus continuation, shelf parser (`Parser.shelves`). Needed by F-008 AC-003 (Quick picks, shelves). Largest gap.
2. **Moods & genres, Explore, Charts**: `browse` with `FEmusic_moods_and_genres`, `FEmusic_explore`, `FEmusic_charts` (with `formData`). Only moods is named by F-008; explore and charts can wait.
3. **Radio parity**: check `GetWatchPlaylistQuery` against Android's `next` body and continuation; add a custom `next` query if it falls short (S2.2).
4. **Session context**: `visitor_data`, `data_sync_id`, `auth_user`, `hl`/`gl` (custom `AuthToken` or custom queries that set `context`). Not needed for a single personal account, needed for brand channels and the second account.
5. **Playlist move-before**, **search suggestion items**, **synced lyrics**: small custom queries copied from Android.
6. **Cookie normaliser**: the trailing `;` and `3PAPISID` fallback (a few lines, in `core/src/ytm.rs`).

Rough size (estimate, not measured): items 1 to 3 and 5 are about six custom `PostQuery` types of 15 to 40 lines each, plus the Home shelf parser (a port of the shelf part of `Parser.kt`, a few hundred lines). Item 4 is small if done once in a custom `AuthToken`. Total on the order of 500 to 800 lines of Rust and tests, i.e. a small-to-medium slice of M2, with Home the bulk. Everything else in F-003, F-004 and F-005's network needs is a call into an existing query.

## Recommendation for S0.4

- Build `core/src/ytm.rs` as a thin wrapper: cookie normaliser -> `YtMusic::from_cookie`; typed queries where the crate has them; `json_query` for fixture recording.
- First spike checks, cheapest first: (1) cookie with SAPISID last, and with only `__Secure-3PAPISID`; (2) library playlists and a search return data with the phone's cookie; (3) `GetWatchPlaylistQuery` continuation vs Android `next`; (4) a custom `PostQuery` for `FEmusic_home` compiles against the public traits and parses a recorded response; (5) a custom `AuthToken` + `LoggedIn` compiles (decides how brand channels are handled).
- Re-check on upgrade: the crate is pre-1.0 (0.3.x) and its parsers track YouTube's responses; pin the version.

## Sources

- crates.io: https://crates.io/crates/ytmapi-rs (max version 0.3.4, updated 2026-11-07), API `https://crates.io/api/v1/crates/ytmapi-rs`.
- Source: https://github.com/nick42d/youtui, directory `ytmapi-rs/`, commit d381ea4 ("fix!: make PlaylistVideo channel_id optional (#397)"). Files read: `src/auth/browser.rs`, `src/auth/oauth.rs`, `src/auth.rs`, `src/lib.rs`, `src/utils.rs`, `src/query.rs`, `src/query/*.rs`, `src/query/search/filteredsearch.rs`, `src/query/playlist/*.rs`, `src/parse.rs`.
- Android: `connect/Handoff.kt:793` (SIGN_IN_KEYS), `data/innertube/InnerTube.kt` (auth, context, headers), `data/innertube/YouTubeMusic.kt` (line numbers above, at repo HEAD 010b2f2c).
- Project: `product-desktop/decisions/D-002*`, `D-009*`; `features/F-003*`, `F-004*`, `F-005*`, `F-008*`; `build/mvp/plan.md` (S0.4, S1.3, S2.2).
