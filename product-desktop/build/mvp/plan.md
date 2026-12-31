# Build plan: mvp

**In plain words (for the owner)**

1. Prism Desktop is a whole new app, so it gets built in **8 milestones** (M0 to M7). After each one you can run something real on your PC.
2. **The first milestone (M0) is a set of short experiments, not features.** They check that the five risky parts work on Windows before we build on them: Rune drawing Prism's look, mpv playing sound, yt-dlp finding streams fast enough, Prism's own YouTube Music code, ported from the phone app, reading your account (it replaces ytmapi-rs, which could not read it: D-031), and the PC speaking your phone's secure Wi-Fi link. M0 also takes a picture of each approved mockup once, so every screen can be checked against it later.
3. **The first real feature (M1) is "your phone signs the PC in".** The PC pairs with your phone and gets your account and your Prism history. Your current phone app already supports this, because the PC can introduce itself the way a Prism TV does, so **no Android update is needed yet**.
4. **M2 makes it usable for listening**: search, pages, library, the player, the queue and the media keys. **M3** adds word-by-word lyrics, **M4** the full Home and the sound settings, **M5** podcasts.
5. **M6 is two-way sync.** This is the only milestone that changes the Android app: the phone learns to receive from the PC and to keep track of when each item changed.
6. **M7 is the MVP check**: the side-by-side screen comparison and your 7 days of daily use.
7. **Every slice that changes a screen gets an independent design and accessibility review.** The reviewer compares the PC's screen with your approved mockup and flags anything that drifts.
8. **Some decisions need your word before certain milestones start.** They are listed at the end of Risks, each with my recommendation.
9. **One count to confirm:** the MVP feature files hold **46** acceptance criteria, not 49 (F-003: 6, F-004: 4, F-005: 9, F-006: 6, F-007: 6, F-008: 8, F-009: 7). All 46 are mapped below.

## Slices

### Milestone map

This will not fit in one session. Roughly 53 slices, about 28 to 39 build sessions in total (the InnerTube port, D-031, adds S2.7a, S2.8a and S2.10a, about 1,700 Kotlin lines and 3 to 4 sessions to M2; S0.4 ports about 800 lines in 1 to 2 sessions). Each milestone can be merged and shown on its own.

| # | Milestone | What you see running | Main features | Android change? |
|---|---|---|---|---|
| M0 | Foundations and spikes | Welcome page drawn by Rune next to its mockup; a song playing from the command line; phone sees "Prism · <PC>" in Devices | groundwork, F-009 crypto | two Kotlin tests only (link test vectors; InnerTube parity fixtures) |
| **M1** | **Your phone signs the PC in** (J-01) | Real phone pairs by code or QR, "Sign the PC in" works, first-sync progress, your history and playlists in the PC's database | F-009 AC-001, F-003 AC-001/006, F-009 AC-006 (receive side) | **none** (the PC introduces itself as a TV) |
| M2 | Listen | Search, album/artist/playlist pages, library, player, queue, radio, media keys, Home v0 with YouTube Music shelves; a portable zip | F-003, F-004, F-005 (most), F-008 AC-003 | none |
| M3 | Lyrics | Word-by-word lyrics in the six styles, Immersive | F-006 | parity-fixture Kotlin tests only |
| M4 | Home and sound | Full Home, Made for you mixes, Customize Home, Settings, Sound/EQ/crossfade, sleep timer | F-008, F-005 AC-006/007 | parity-fixture Kotlin tests only |
| M5 | Podcasts | Podcasts page, discovery, RSS, new episodes, show pages, resume | F-007, F-008 AC-006 | none (reads the podcast branch) |
| M6 | Two-way sync | Change on either device; it shows on the other within minutes, no button | F-009 rest, F-008 AC-008, F-007 AC-005, F-003 AC-003/005 (sync part) | **yes** |
| M7 | MVP acceptance | Side-by-side screen sheet; the 7-day trial | success measures 1 to 3 | – |

**Build first: M0, then M1.** M1 tests the most unusual dependency (interop with the existing phone protocol) using only Android code that has already shipped. It also gives every later milestone real account data to record test fixtures from.

### Where the code lives (keep it lazy)

```
desktop-rust/                         Cargo workspace (D-004)
  Cargo.toml                     workspace; [patch.crates-io] for Rune at the pinned rev (D-001)
  rust-toolchain.toml            stable, x86_64-pc-windows-msvc
  core/   (lib prism_core)       everything without UI; tests run without GPU or mpv
    src/db.rs  schema.sql        rusqlite; every synced row has changed_at + deleted (tombstone)
    src/link/{crypto,wire,peer,mdns}.rs
    src/sync/{bundle,merge}.rs
    src/ytm/{mod,json,model,parser,read,req,client}.rs   Rust port of Android's data/innertube (D-031)
    src/ytm/music.rs             the YouTubeMusic.kt port; added by the first slice that needs it (S2.7a or S2.9)
    src/stream.rs                yt-dlp runner
    src/player/{queue,mpv,sound}.rs
    src/lyrics/{mod,match,sources/*}.rs
    src/palette.rs  src/prefs.rs src/secrets.rs
    src/home/{sections,mixes}.rs
    src/podcasts/{rss,guard,directory,episodes}.rs
    tests/fixtures/{ytm,lyrics,rss,directory,link,sync,parity}/
  app/    (bin prism-desktop)    Rune UI
    src/main.rs  theme.rs  widgets.rs
    src/screens/{welcome,pair,first_sync,home,customize_home,player,immersive,search,
                 album,artist,playlist,library,podcasts,podcast_discover,show,settings}.rs
    tests/render.rs              headless render: PNG + element tree + Tab-order trace per screen/state
    tests/renders/               output of render.rs (approved snapshots committed)
    tests/mockups/               reference PNGs of the approved mockups (from S0.6), committed
  scripts/fetch-deps.ps1         pinned mpv-2.dll / yt-dlp.exe (+ JS runtime if needed), SHA-256 checked
  scripts/render-mockups.ps1     approved j0*.html mockups to PNG at 1280x800 (S0.6)
  scripts/compare-page.ps1       builds a local side-by-side HTML page: Rune render | mockup (S0.6)
  scripts/package.ps1            portable zip
```

- **Two crates only.** `core` stays testable on CI without a GPU or libmpv. `app` holds the UI.
- **The one abstraction:** a small `Audio` trait (an mpv implementation plus a test fake), because about 10 ACs check mpv settings and timing.
- **Binaries are not committed.** `desktop-rust/vendor/` is gitignored and filled by `fetch-deps.ps1`. The side-by-side page is generated and gitignored.
- **Shared Kotlin/Rust fixtures** live in `desktop-rust/core/tests/fixtures/{link,sync,parity}`. Kotlin tests read and write them through `../desktop-rust/...` (the Gradle test working dir is `app/`).
- **The InnerTube port (D-031)** goes slice by slice: S0.4 (client, library and search readers), S2.2 (radio), S2.7a (search ranking), S2.8a (pages), S2.9 (library paging), S2.10a (account writes), S2.11 (Home), S3.2a (YouTube Music lyrics). S4.2a/b, S5.3 and S5.4 each port the `YouTubeMusic` calls their Kotlin source makes (for example `related` `:953`, `libraryPodcasts` `:1347`, `podcast`/`podcastEpisodes` `:1354-1386`), tested on committed parity bodies. Left out of the MVP: player clients and visionOS (`InnerTube.kt:400-580`; streams stay yt-dlp, D-002), upload and delete of uploads, `LiveStreams`/`webPost`, `heatmap`, `MusicVideoMatch`/`songForVideo`, `credits`/`SongFacts`, `AccountSeen`, `Explore`/charts unless `home.md` names them; the slice whose design names one ports it. ytmapi-rs is dropped.
- **The sync format change (M6)** gets an ADR in `docs/adr/`, following the repo convention (CLAUDE.md, `docs/agents/domain.md`).

### How a slice is checked

Format: **ID: name.** Goal · ACs · files · tests (CT = cargo test, HR = headless render: element-tree snapshot plus PNG next to the mockup, CL = clippy -D warnings plus rustfmt check) · depends on.

Every slice must pass CL, the slices it depends on must be green, and Android `./gradlew testDebugUnitTest` must stay green whenever Kotlin is touched.

**[UI]** marks a slice that changes a screen. Its REVIEW step includes the **UI reviewer** (see Crew). The input is:
- the slice's HR output (PNG, element tree, Tab-order trace);
- the matching mockup PNGs from `app/tests/mockups/`;
- the side-by-side page from `compare-page.ps1`;
- `design/<screen>.md` and `design/system.md`.

The findings go back to BUILD.

### M0: Foundations and spikes
- **S0.1: Workspace skeleton.** `desktop-rust/` workspace, two crates, toolchain, rustfmt/clippy config, a Windows CI job (`.github/workflows/desktop.yml`), `.gitignore` for `desktop-rust/vendor`, `target`. ACs: none. Tests: CT/CL on empty crates. Depends on: nothing.
- **S0.6: Mockup reference PNGs and the side-by-side page** (once per screen; rerun only when a mockup changes).
  - **Capture:** `scripts/render-mockups.ps1` uses a headless browser (driven through ECC `browser-qa` / Playwright, or Edge in headless mode, which ships with Windows). The viewport is **1280×800 at device scale 1**, the same size as the Rune window and headless render. It opens each `product-desktop/design/j0*.html`, selects every screen and state named in the screen `.md` files (the `#anchor` in each Mockup field, plus the state switches the mockup offers), and waits for fonts.
  - **Output:** `app/tests/mockups/<screen>-<state>[-dark|-light].png` and an `index.json` mapping each PNG to its `design/<screen>.md`. `design/system.html` is captured too, as `system.png`.
  - **Compare page:** `scripts/compare-page.ps1` writes a local HTML page that puts each `renders/<screen>-<state>.png` beside its mockup PNG at 1:1. The UI reviewer opens it with `browser-qa`.
  - **Notes:** where a state can't be reached in the HTML, add a `data-state` hook to the mockup without changing its look (Q11).
  - ACs: none (enables UI review and S7.1). Tests: the script runs on CI, and the PNG count equals the number of states listed in the screen `.md` files. Depends on S0.1.
- **S0.2: Rune spike [UI].** Welcome screen (`design/welcome.md`) as the first real screen; render harness in `app/tests/render.rs` (PNG + element tree + Tab-order trace). ACs: none (enables all HR). Tests: HR of Welcome against `mockups/welcome.png`. Depends on S0.1, S0.6.
- **S0.3: Audio spike.** `core/src/stream.rs`, `core/src/player/mpv.rs`, `scripts/fetch-deps.ps1`; the timing numbers are written into the slice notes. Tests: CT plays a local test `.opus` file through mpv; yt-dlp resolve time measured (ignored test, run by hand). Depends on S0.1.
- **S0.4: InnerTube port, part 1 (D-031).** The request side and the library and search readers of Android's `data/innertube/`, the recorder rebuilt on them, and Kotlin parity fixtures. ytmapi-rs (the first spike, `reports/S0.4-spike.md`) is dropped and leaves `core/Cargo.toml`. Depends on S0.1.
  - **Ported (about 800 of the 3,800 Kotlin lines):** `Json.kt` (all). `Models.kt:9-108` (refs, `Song` without `isLive`, the `BrowseItem` kinds Song, Album, Playlist, Artist and Podcast) and `parseDuration` (`Models.kt:401`). `Parser.kt:21-127`, `:145-206` (`responsive`), `:242-333` (`card`, `twoRow`), `:413-416` (`continuation`), `:426-512` (uploads). `SearchRank.count` (`SearchRank.kt:169`). `InnerTube.kt:38-227` and `:295-313` (constants, hl/gl, `onBehalfOfUser`, SAPISIDHASH, context, headers, client-version fetch, `post` with the 400 plain-context retry, `postAnonymous`, `postOnce`). `SearchFilter` (`YouTubeMusic.kt:30-45`, without LIVE). The reading halves of `YouTubeMusic.kt:160-164`, `:403-419`, `:507-522`, `:558-595`, `:626-627`, `:756-774` (songs and continuation only), `:1183-1224`, `:1328`.
  - **Interface:**
    - `Cargo.toml`: remove `ytmapi-rs`. Add `reqwest = { version = "0.12", default-features = false, features = ["rustls-tls", "gzip"] }`, `serde_json = { version = "1", features = ["preserve_order"] }`, `regex = "1"`, `sha1 = "0.10"`, `tokio = { version = "1", features = ["sync"] }`. Dev-deps stay as they are.
    - Below, `Map` is `serde_json::Map<String, Value>`. `ytm/mod.rs` declares `pub mod json; pub mod model; pub mod parser; pub mod read; pub mod req; pub mod client;` and `pub use client::YtError;`.
    - `ytm::json`, all free functions, none panics:
      - `at<'a>(v: Option<&'a Value>, keys: &[&str]) -> Option<&'a Value>`
      - `str_at(v: Option<&Value>, keys: &[&str]) -> Option<String>`: as Kotlin `str`. Strings, numbers and bools give their text; JSON null and missing give `None`.
      - `obj<'a>(v: Option<&'a Value>, keys: &[&str]) -> Option<&'a Map>`
      - `arr<'a>(v: Option<&'a Value>, keys: &[&str]) -> Option<&'a Vec<Value>>`
      - `text(v: Option<&Value>) -> Option<String>`: `simpleText`, else the joined `runs[].text`. `None` if `v` is not an object or has neither.
      - `runs<'a>(v: Option<&'a Value>) -> Vec<&'a Map>`
      - `best_thumbnail(v: Option<&Value>) -> Option<String>`: the last `url` of the first `thumbnails` array found.
      - `find_first<'a>(v: &'a Value, key: &str) -> Option<&'a Value>`
      - `find_all<'a>(v: &'a Value, key: &str) -> Vec<&'a Map>`: depth-first, in document order. Only object values count, and a match is not searched inside.
    - `ytm::model`:
      - Every type derives `Debug, Clone, PartialEq, Serialize` with snake_case field names. This serde output is the parity shape. Every field is always written, and `None` is written as `null`.
      - `ArtistRef { name: String, id: Option<String> }`
      - `AlbumRef { title: String, id: Option<String> }`
      - `Song { id: String, title: String, artists: Vec<ArtistRef>, album: Option<AlbumRef>, duration_sec: u32, thumbnail: Option<String>, is_video: bool, explicit: bool, is_episode: bool, podcast_id: Option<String>, is_upload: bool }`
      - `#[serde(tag = "kind", rename_all = "snake_case")] enum BrowseItem`. The variants:
        - `Song { song: Song, plays: Option<u64> }`
        - `Album { id: String, title: String, subtitle: String, thumbnail: Option<String>, playlist_id: Option<String> }`
        - `Playlist { id: String, title: String, subtitle: String, thumbnail: Option<String>, is_mix: bool, seed_video_id: Option<String>, params: Option<String> }`
        - `Artist { id: String, title: String, subtitle: String, thumbnail: Option<String> }`
        - `Podcast { id: String, title: String, subtitle: String, thumbnail: Option<String> }`
      - `BrowseItem::id(&self) -> &str` and `title(&self) -> &str`. A Song item gives its song's id and title.
      - `Page<T> { items: Vec<T>, next: Option<String> }`
      - `TopPage { card: Option<BrowseItem>, songs: Vec<BrowseItem> }`
      - `Suggestions { texts: Vec<String>, items: Vec<BrowseItem> }`
      - `UploadRows { items: Vec<Song>, rows: usize, next: Option<String>, entities: BTreeMap<String, String> }`
    - `ytm::parser`:
      - `canonical(subtitle: &str) -> String`
      - `parse_plays(text: &str) -> Option<u64>`
      - `count(text: &str) -> u64`: `SearchRank.count`; 0 when there is no number.
      - `parse_duration(text: Option<&str>) -> u32`
      - `is_video_type(vt: Option<&str>) -> bool`
      - `artists_from_runs(runs: &[&Map]) -> Vec<ArtistRef>`
      - `album_from_runs(runs: &[&Map]) -> Option<AlbumRef>`
      - `responsive(r: &Map) -> Option<BrowseItem>`, `two_row(r: &Map) -> Option<BrowseItem>`, `card(r: &Map) -> Option<BrowseItem>`
      - `continuation(root: Option<&Value>) -> Option<String>`
      - `upload_song_rows(root: &Value) -> UploadRows`: no album argument; the album case comes with S2.9.
    - `ytm::read`: offline, no cookie. These are the calls the tests make. They never panic; a wrong shape gives an empty result.
      - `read_json(body: &str) -> Result<Value, YtError>`: `YtError::Json` on failure. It keeps serde_json's recursion limit and never disables it.
      - `library_page(res: &Value) -> Page<BrowseItem>`: `find_all` twoRow items, then responsive items, distinct by id keeping the first. `next` is `parser::continuation(Some(res))`.
      - `library_albums(res: &Value) -> Vec<BrowseItem>` and `library_artists(res: &Value) -> Vec<BrowseItem>`: the Album or Artist items of `library_page`.
      - `playlist_songs(res: &Value) -> Page<Song>`: `YouTubeMusic.kt:160-164`, `:763-770`.
      - `songs(res: &Value) -> Vec<Song>`: `:626-627`.
      - `search(res: &Value) -> Page<BrowseItem>`: `:591-594`.
      - `search_top(res: &Value) -> TopPage`: `:559-563`.
      - `suggestions(res: &Value) -> Suggestions`: `:519-521`.
      - `uploads(res: &Value) -> UploadRows`
      - `lyrics_browse_id(res: &Value) -> Option<String>`: `:936-939`.
    - `ytm::req`: pure builders, no network, no `context`.
      - `pub struct Request { pub endpoint: &'static str, pub body: Value, pub query: String }`. `query` is the URL suffix after `?prettyPrint=false`. It is `""` except for continuations.
      - The endpoint strings live only here: `pub const BROWSE: &str = "browse"; pub const SEARCH: &str = "search"; pub const SUGGESTIONS: &str = "music/get_search_suggestions"; pub const NEXT: &str = "next";`.
      - `browse(browse_id: &str, params: Option<&str>) -> Request`: body `{"browseId"[, "params"]}` (`:404-407`).
      - `continuation(endpoint: &'static str, token: &str) -> Request`: body `{"continuation": token}`, query `&ctoken={token}&continuation={token}&type=next`. Used for `BROWSE` (`:418-419`) and `SEARCH` (`:586-590`).
      - `search(query: &str, filter: SearchFilter) -> Request`: body `{"query"[, "params"]}`, with `"params"` present only when `filter.params()` is `Some` (`:586-589`, `:564`).
      - `suggestions(input: &str) -> Request`: body `{"input"}` (`:509`).
      - `next(video_id: Option<&str>, playlist_id: Option<&str>, params: Option<&str>, continuation: Option<&str>) -> Request`. Body keys in this order: `videoId`, `playlistId` and `params` when `Some`, `continuation` when `Some`, then `"isAudioOnly": true`, `"enablePersistentPlaylistPanel": true`, `"tunerSettingValue": "AUTOMIX_SETTING_NORMAL"` (`:902-912` with `token = null`).
      - `#[derive(Debug, Clone, Copy, PartialEq, Eq)] enum SearchFilter { Top, Songs, Videos, Albums, Artists, FeaturedPlaylists, Playlists, Podcasts, Episodes }`. `Top` is the unfiltered search, as Android's `TOP`. There is no `Option<SearchFilter>`.
      - `params(self) -> Option<&'static str>` returns the string exactly as sent in the body. `%3D` is already decoded to `=`, as Android's `replace("%3D", "=")` does (`:588`):

        | Filter | `params()` |
        |---|---|
        | `Top` | `None` |
        | `Songs` | `"EgWKAQIIAWoMEA4QChADEAQQCRAF"` |
        | `Videos` | `"EgWKAQIQAWoMEA4QChADEAQQCRAF"` |
        | `Albums` | `"EgWKAQIYAWoMEA4QChADEAQQCRAF"` |
        | `Artists` | `"EgWKAQIgAWoMEA4QChADEAQQCRAF"` |
        | `FeaturedPlaylists` | `"EgeKAQQoADgBagwQDhAKEAMQBBAJEAU="` |
        | `Playlists` | `"EgeKAQQoAEABagwQDhAKEAMQBBAJEAU="` |
        | `Podcasts` | `"EgWKAQJQAWoMEA4QChADEAQQCRAF"` |
        | `Episodes` | `"EgWKAQJIAWoMEA4QChADEAQQCRAF"` |

    - `ytm::client`:
      - `pub const ORIGIN: &str = "https://music.youtube.com"`. It is used in the `Origin`, `Referer` and `X-Origin` headers and in SAPISIDHASH, whatever the base URL.
      - `pub const USER_AGENT` (`InnerTube.kt:41-42`), `pub const DEFAULT_CLIENT_VERSION: &str = "1.20260928.13.00"` (`:63`), `pub const REQUEST_TIMEOUT: Duration = Duration::from_secs(20)`.
      - `pub struct Session { pub cookie: String, pub visitor_data: String, pub data_sync_id: String, pub auth_user: u32 }`, `Clone`, with a hand-written `Debug` that prints no cookie.
      - `pub struct Locale { pub hl: String, pub gl: String }`, with `Locale::new(hl: &str, gl: &str) -> Locale` (validation as `InnerTube.kt:82-90`, else `en`/`US`).
      - `authorization(cookie: &str, now_secs: u64) -> Option<String>`. It returns `"SAPISIDHASH {ts}_{sha1_hex(\"{ts} {sapisid} {ORIGIN}\")}"`. `sapisid` is the cookie's `SAPISID`, else `__Secure-3PAPISID`. It is `None` when the cookie has neither.
      - `#[derive(Debug)] enum YtError { Network, Http { status: u16, message: Option<String> }, Json, NotSignedIn }`, which implements `Display` and `std::error::Error`. `message` is YouTube's `error.message` only. No variant holds a body, header or cookie.
      - `InnerTube` is `Send + Sync`. Its interior state is: the plain-context flag as an `AtomicBool`, the client version and fetched visitor id in a `tokio::sync::OnceCell`.
      - `InnerTube::new(session: Option<Session>, locale: Locale) -> InnerTube` is `with_base_url(session, locale, ORIGIN)`.
      - `InnerTube::with_base_url(session: Option<Session>, locale: Locale, base_url: &str) -> InnerTube` is public and test-visible. Requests go to `POST {base_url}/youtubei/v1/{endpoint}?prettyPrint=false{query}`. The one-time version fetch is `GET {base_url}/`. A plain `http://127.0.0.1:<port>` base is accepted.
      - `async post_raw(&self, req: &Request) -> Result<String, YtError>`, `async post(&self, req: &Request) -> Result<Value, YtError>`. Both go as the account, with the 400 rule of `InnerTube.kt:198-216`: on a 400 when not plain, set plain and retry once. If the retry fails, clear plain and return the first error.
      - `async post_anonymous_raw(&self, req: &Request) -> Result<String, YtError>`, `async post_anonymous(&self, req: &Request) -> Result<Value, YtError>`: no cookie, no auth, no `onBehalfOfUser`, no retry (`:223-227`).
      - `async browse(&self, browse_id: &str, params: Option<&str>) -> Result<Value, YtError>`: on 404, once anonymously; that failing returns the first error (`YouTubeMusic.kt:403-416`).
      - `async continue_browse(&self, token: &str) -> Result<Value, YtError>`
      - `payload(&self, body: &Value, anonymous: bool) -> Value`: `{"context": …}` followed by the body's keys. The context is as `InnerTube.kt:125-139`, with the current client version (`DEFAULT_CLIENT_VERSION` until fetched). It never fetches.
      - `visitor_data(&self) -> String`, `signed_in(&self) -> bool`.
      - Before the first `post*`, the client version and visitor id are fetched once; on failure the constant stays.
  - **Recordings (D-030):** `core/examples/record_ytm.rs`, rewritten on `ytm::client`. Unchanged: env `PRISM_YTM_COOKIE`, the secret guard (every cookie value of 8 characters or more, quoted and unquoted; refuse and drop a body that holds one), SAPISID required, staged writes, fixed failure labels only, exit non-zero naming what is missing. Locale from `PRISM_YTM_HL` and `PRISM_YTM_GL`, default `en`/`US`. It records `post_raw(&req::…)` bodies (searches and suggestions with `post_anonymous_raw`) exactly as returned and prints only the name, the byte count and the item count from `ytm::read`. Searches and suggestions go out anonymously, as on Android (`YouTubeMusic.kt:518`, `:576`). Output goes to `desktop-rust/core/tests/fixtures/ytm/`, which is gitignored. Re-record every file: the earlier ytmapi-rs bodies came from different requests.
  - **Fixtures:** one file per request, `desktop-rust/core/tests/fixtures/ytm/<name>.json`, holding the raw body exactly as returned. Nothing else is saved: no request, no headers. The 22 names and their requests: `library_playlists` (`FEmusic_liked_playlists`), `liked_songs` (`VLLM`), `history` (`FEmusic_history`), `library_albums` (`FEmusic_liked_albums`), `library_artists` (`FEmusic_library_corpus_artists`), `library_track_artists` (`FEmusic_library_corpus_track_artists`), `library_uploads` (`FEmusic_library_privately_owned_tracks`), `playlist` (`VL` + id), `album`, `artist`, `home` (`FEmusic_home`), `search_all` (no filter), `search_songs`, `search_albums`, `search_artists`, `search_featured_playlists`, `search_community_playlists`, `search_podcasts` (search.md chips: All, Songs, Albums, Artists, Playlists, Podcasts), `search_suggestions`, `watch_playlist` (`next`, videoId plus `RDAMVM`+id), `lyrics` (browse of the `MPLY` id), plus `ids.json`. The pages, `home`, `watch_playlist` and `lyrics` are read by later slices (S2.8a, S2.11, S2.2, S3.2a).
  - **`ids.json`:** `{ "playlist_id", "album_id", "artist_channel_id", "artist_name", "video_id", "lyrics_id", "search_query" }`, taken through `ytm::read`: the first Playlist whose id starts `PL` or `OLAK`, the first Album, the first Artist of `library_artists` (id and name), the first liked song, `lyrics_browse_id(watch_playlist)`. `search_query` comes from `PRISM_YTM_QUERY`, else the artist name.
  - **Kotlin parity (`app/src/test/java/com/prism/music/desktop/InnerTubeParityTest.kt`, same pattern as `LinkVectorsTest`):** it calls Android's real `YouTubeMusic` methods through `FakeYouTube`, which answers each request from the input body named for it and answers continuations with 404, so each method returns one page: `libraryPlaylists`, `likedSongs`, `history`, `libraryAlbums`, `libraryArtists`, `uploadedSongsPage`, `playlist(id).songs`, `search` per filter, `youtubeTop`, `searchSuggestionsWithItems`. It sets `Locale.setDefault(Locale.US)` and writes `<name>.expected.json` in the model's serde shape.
    - **Input, Kotlin call, Rust reader, and the expected JSON written**, for the committed set in `desktop-rust/core/tests/fixtures/parity/ytm/` (hand-written bodies, invented data only):

      | Input | Contents | Kotlin call | Rust reader | Expected JSON |
      |---|---|---|---|---|
      | `library_grid` | twoRow playlists, including one with 2 subtitle runs (the shape ytmapi-rs broke on), a station and a `VL` id | `libraryPlaylists()` | `library_page(v).items` | array |
      | `library_albums` | twoRow albums plus one playlist | `libraryAlbums()` | `library_albums(v)` | array |
      | `library_rows` | responsive `MPLA` artists, answered for `FEmusic_library_corpus_artists`; track artists get 404 | `libraryArtists()` | `library_artists(v)` | array |
      | `playlist_rows` | a playlist shelf with a continuation | `playlist("PLtest").songs` and `.continuation` | `playlist_songs(v)` | `{items, next}` |
      | `song_rows` | a song with an album, a video, an explicit song, an upload, an episode marked as a song | `history()` | `songs(v)` | array of Song |
      | `search_shelf` | rows with plays | `search(q, SONGS)` | `search(v)` | `{items, next}` |
      | `search_top` | a card plus rows | `youtubeTop(q)` | `search_top(v)` | `{card, songs}` |
      | `suggestions` | text suggestions plus items | `searchSuggestionsWithItems(q)` | `suggestions(v)` | `{texts, items}` |
      | `uploads-tracks`, `uploads-tracks-next`, `uploads-no-uploads`, `uploads-other-shape` | the same-named files of `app/src/test/resources/uploads-handwritten/`, read in place | `Parser.uploadSongRows` | `uploads(v)` | `{items, rows, next, entities}` |

      `uploads-artists`, `uploads-releases` and `uploads-release-detail` wait for S2.9.
    - `requests.json` is written by the same test from `FakeYouTube.sent`:
      - Shape: `{ "context": <the first request's context>, "requests": [{ "name", "endpoint", "body" }] }`, with `context` removed from each body.
      - FakeYouTube's settings have no visitor id and no data sync id, so the Rust side builds the context with `Session { cookie: "SAPISID=abc; __Secure-3PAPISID=abc", visitor_data: "", data_sync_id: "", auth_user: 0 }` and `Locale::new("en", "US")`.
      - Each `name` maps to one Kotlin call and one Rust builder:

        | `name` | Kotlin call | Rust builder |
        |---|---|---|
        | `browse_library` | `libraryPlaylists()` | `browse("FEmusic_liked_playlists", None)` |
        | `browse_liked` | `likedSongs()` | `browse("VLLM", None)` |
        | `browse_continuation` | the next page `libraryPlaylists()` asks for, when `library_grid` carries the token `TOKEN` | `continuation(BROWSE, "TOKEN")` |
        | `search_top` | `youtubeTop("test query")` | `search("test query", Top)` |
        | `search_<filter>` | `search("test query", <filter>)`, one per filter: songs, videos, albums, artists, featured_playlists, playlists, podcasts, episodes | `search("test query", <Filter>)` |
        | `search_continuation` | `search("test query", SONGS, "TOKEN")` | `continuation(SEARCH, "TOKEN")` |
        | `suggestions` | `searchSuggestionsWithItems("test query")` | `suggestions("test query")` |
        | `next_radio` | `next("dQw4w9WgXcQ", "RDAMVMdQw4w9WgXcQ")` | `next(Some("dQw4w9WgXcQ"), Some("RDAMVMdQw4w9WgXcQ"), None, None)` |

      - `FakeYouTube` does not keep the URL query, so the Rust test asserts `query` literally.
    - Local set: runs only if `desktop-rust/core/tests/fixtures/ytm/library_playlists.json` exists (`Assume`), and writes `<name>.expected.json` into that gitignored directory (outputs of the owner's data stay local, D-030).
  - **Tests:**
    - CI, `core/tests/ytm_parity.rs`:
      - Every row of the committed-set table: the Rust reader on `<input>.json`, through `serde_json::to_value`, equals `<input>.expected.json`. Array order is checked.
      - Every `requests.json` entry equals its builder's `endpoint` and `body`.
      - `payload(&json!({}), false)["context"]`, built with the session and locale above, equals `requests.json`'s `context`.
      - `authorization("SAPISID=abc", 1700000000)` equals `"SAPISIDHASH 1700000000_" + sha1_hex("1700000000 abc https://music.youtube.com")`, with the hex written literally in the test.
      - `sources_unchanged`: `sources_unchanged`: SHA-256 (CRLF normalised to LF) of the ported Kotlin files (`Json.kt`, `Parser.kt`, `InnerTube.kt`, `YouTubeMusic.kt`, `SearchRank.kt`, `Models.kt`) equals `fixtures/parity/ytm/sources.json`, else fails with "Android InnerTube changed: mirror the fix, then update sources.json".
    - CI, `core/tests/ytm_client.rs`:
      - Setup: a `std::net::TcpListener` on `127.0.0.1:0`, served from a thread. It answers every request with `Connection: close`: a `GET /` gives 200 with an empty body, and each `POST` gives the next scripted answer.
      - The client is `InnerTube::with_base_url(Some(Session { cookie: "SAPISID=abcSECRET123", visitor_data: "VISITOR", data_sync_id: "BRAND||USER", auth_user: 0 }), Locale::new("en", "US"), &format!("http://{addr}"))`, called through `post(&req::browse("FEmusic_home", None))`.
      - Script 400 (`{"error":{"message":"Request contains an invalid argument."}}`), then 200 `{}`: the first POST body has `context.user.onBehalfOfUser == "BRAND"` and `context.client.visitorData == "VISITOR"`; the second has neither; the result is `Ok`.
      - Script 400, then 400: the result is `Err(Http { status: 400, .. })`. The next call goes out with the context that is not plain.
      - Script 404 on `browse`, then 200: the second POST carries no `Cookie` header.
      - No `YtError` from these runs holds `abcSECRET123` in `Display` or `Debug`.
    - CI, `core/tests/ytm_edges.rs`, rewritten on `read_json` and `ytm::read`: malformed input (truncated, `not json`, NUL, BOM, 20 MB, depth 100 000) gives `Err`; valid JSON of the wrong shape gives `Ok` with an empty result and no panic, as Android's readers do; 16 threads, the same answer twice, and error text never echoing the body stay.
    - Local, `core/tests/ytm.rs`, `#[ignore = "needs local ytm recordings"]`, one test per library and search file, each with its reader:

      | File | Reader |
      |---|---|
      | `library_playlists` | `library_page` |
      | `liked_songs` | `playlist_songs` |
      | `history` | `songs` |
      | `library_albums` | `library_albums` |
      | `library_artists`, `library_track_artists` | `library_artists` |
      | `library_uploads` | `uploads` |
      | `search_all` | `search_top` (card or songs non-empty) |
      | the other 6 `search_*` | `search` |
      | `search_suggestions` | `suggestions` (texts non-empty) |

      For each, the reader returns a non-empty result (`library_uploads` may be empty: the owner's account has none); every item has a non-empty id and title; if `<name>.expected.json` exists, the output equals it.
  - **Owner run, in this order:** 1. `cargo run -p prism_core --example record_ytm`; 2. `./gradlew testDebugUnitTest --tests "*InnerTubeParity*"`; 3. `cargo test -p prism_core -- --ignored`.
- **S0.5: Link crypto, wire and mDNS.** `core/src/link/*`; Kotlin `app/src/test/.../connect/LinkVectorsTest.kt` writes `fixtures/link/vectors.json`. ACs: F-009 AC-001 (protocol part). Tests: CT byte-equality with the Kotlin vectors (X25519, HKDF, proof, Passkey commit/opens, SealedChannel seal/open, transcript string); manual check that the phone lists the PC. Depends on S0.1.

### M1: Your phone signs the PC in (J-01)
- **S1.1: Local database, ready for sync.** `core/src/db.rs`, `core/src/schema.sql`: songs, likes, plays, Prism playlists, folders, saved albums, starred artists, prefs key-value, Home layout, lyrics, podcast shows and progress, downloads list. Every synced row has `changed_at` and `deleted`. `PRAGMA user_version` migrations, `secure_delete=ON`. ACs: groundwork for F-003 AC-003. Depends on S0.1.
  - **Scope:** the schema, opening and migrating. No typed read or write methods: S1.4, S2.10, S3.1, S4.1, S5.x and S6.x add them on `Db` when they need them, and S6.1 settles the sync semantics. The data directory's path is S1.5's.
  - **Interface:**
    - `core/Cargo.toml`: add `rusqlite = { version = "0.32", features = ["bundled"] }` (SQLite compiled in; no system library on Windows). Integration tests use it directly; no re-export.
    - `lib.rs`: `pub mod db;`. `db.rs` holds `const SCHEMA: &str = include_str!("schema.sql");`.
    - `pub const SCHEMA_VERSION: i32 = 1;`
    - `pub const MIGRATIONS: &[&str] = &[SCHEMA];`. Entry `i` takes `user_version` `i` to `i + 1`. A later slice appends a step and bumps `SCHEMA_VERSION`; it never edits a shipped step.
    - `pub const TABLES: &[&str]`: every table below, in the order listed. `pub const SYNCED_TABLES: &[&str]`: the ones marked synced, in the same order.
    - `#[derive(Debug)] pub enum DbError { Sqlite(rusqlite::Error), TooNew { found: i32, supported: i32 } }`, with `Display`, `std::error::Error` and `From<rusqlite::Error>`.
    - `pub struct Db` (owns one `rusqlite::Connection`; `Send`, not `Sync`).
      - `Db::open(path: &Path) -> Result<Db, DbError>`: creates the file if missing, but not missing parent folders (that is `Err(Sqlite)`). Sets `journal_mode=WAL`, `foreign_keys=ON`, `secure_delete=ON`, `busy_timeout=5000`, then calls `migrate`.
      - `Db::open_in_memory() -> Result<Db, DbError>`: the same without WAL (SQLite reports `memory`).
      - `Db::conn(&self) -> &rusqlite::Connection`, `Db::conn_mut(&mut self) -> &mut rusqlite::Connection`.
      - `Db::user_version(&self) -> Result<i32, DbError>`.
    - `pub fn migrate(conn: &mut rusqlite::Connection) -> Result<(), DbError>` is `migrate_steps(conn, MIGRATIONS)`.
    - `pub fn migrate_steps(conn: &mut rusqlite::Connection, steps: &[&str]) -> Result<(), DbError>` (the test hook). It reads `user_version` as `v` and takes `n = steps.len() as i32`. If `v > n`, it returns `TooNew { found: v, supported: n }` and writes nothing. Otherwise it runs each step from `v` on, each in its own transaction that also sets `PRAGMA user_version` to the step's number. A step that fails rolls back its transaction and returns the error; earlier steps stay. At `v == n` it does nothing.
  - **Schema, version 1** (`schema.sql`, plain `CREATE TABLE` and `CREATE INDEX`, no `IF NOT EXISTS`, no `PRAGMA`):
    - Times are `INTEGER` milliseconds since the Unix epoch, UTC, as Android's `System.currentTimeMillis()`. Booleans are `INTEGER NOT NULL` 0 or 1.
    - Every synced table ends with `changed_at INTEGER NOT NULL, deleted INTEGER NOT NULL DEFAULT 0 CHECK (deleted IN (0, 1))`. A removal sets `deleted = 1` and keeps the row (tombstone). Tables not synced have neither column.
    - Columns mirror Android's names (`BringSong`, `BringPlay`, `PrismList`, `SavedAlbum`, `SavedPlaylist`, `PlaylistFolder`) in snake_case.

      | Table | Synced | Columns (before `changed_at`, `deleted`) | Key |
      |---|---|---|---|
      | `songs` | no (song facts; they travel with likes and plays) | `id TEXT`, `title TEXT NOT NULL`, `artist_name TEXT NOT NULL DEFAULT ''`, `artist_id TEXT`, `album_title TEXT`, `album_id TEXT`, `duration_sec INTEGER NOT NULL DEFAULT 0`, `thumbnail TEXT`, `is_video INTEGER NOT NULL DEFAULT 0`, `primary_artist TEXT NOT NULL DEFAULT ''`, `artists_json TEXT` | `id` |
      | `likes` | yes | `song_id TEXT`, `liked_at INTEGER NOT NULL` | `song_id` |
      | `plays` | yes | `song_id TEXT NOT NULL`, `played_at INTEGER NOT NULL`, `played_ms INTEGER NOT NULL`, `source TEXT`, `excluded INTEGER NOT NULL DEFAULT 0`; index `plays_played_at` on `played_at` | `(song_id, played_at)`: the same play twice is one play, as `BringOver` |
      | `playlists` (Prism's own) | yes | `id TEXT`, `title TEXT NOT NULL`, `description TEXT NOT NULL DEFAULT ''`, `smart_json TEXT`, `created_at INTEGER NOT NULL`, `updated_at INTEGER NOT NULL` | `id` |
      | `playlist_songs` | no (travels with its playlist row, whose `changed_at` covers it) | `playlist_id TEXT NOT NULL REFERENCES playlists(id) ON DELETE CASCADE`, `position INTEGER NOT NULL`, `song_id TEXT NOT NULL` | `(playlist_id, position)` |
      | `folders` | yes | `id TEXT`, `name TEXT NOT NULL`, `created_at INTEGER NOT NULL` | `id` |
      | `folder_playlists` | no (travels with its folder) | `folder_id TEXT NOT NULL REFERENCES folders(id) ON DELETE CASCADE`, `position INTEGER NOT NULL`, `playlist_id TEXT NOT NULL` | `(folder_id, position)` |
      | `saved_albums` | yes | `id TEXT`, `title TEXT NOT NULL`, `subtitle TEXT NOT NULL DEFAULT ''`, `thumbnail TEXT`, `playlist_id TEXT`, `saved_at INTEGER NOT NULL` | `id` |
      | `saved_playlists` | yes (Android's `SavedPlaylist`, in the same `prism.json` S1.4 reads) | `id TEXT`, `title TEXT NOT NULL`, `subtitle TEXT NOT NULL DEFAULT ''`, `thumbnail TEXT`, `saved_at INTEGER NOT NULL` | `id` |
      | `starred_artists` | yes | `id TEXT`, `name TEXT NOT NULL`, `thumbnail TEXT`, `starred_at INTEGER NOT NULL` | `id` |
      | `prefs` | yes (S6.2 applies the allowlist; device-only rows are never sent) | `store TEXT NOT NULL`, `key TEXT NOT NULL`, `value TEXT NOT NULL` (Android's typed text: `b:`, `i:`, `l:`, `f:`, `s:`, `ss:`) | `(store, key)`, as Bring's `Map<store, Map<key, value>>` |
      | `home_layout` | yes | `id TEXT` (a section id, or `pin:` + item id), `position INTEGER NOT NULL`, `data TEXT NOT NULL DEFAULT '{}'` (JSON; S4.1 defines it from `HomePrefs`) | `id` |
      | `lyrics` | no (local cache) | `song_id TEXT NOT NULL`, `source TEXT NOT NULL`, `format TEXT NOT NULL`, `body TEXT NOT NULL`, `fetched_at INTEGER NOT NULL` | `(song_id, source)` |
      | `podcast_shows` | yes | `id TEXT`, `kind TEXT NOT NULL CHECK (kind IN ('rss', 'ytm'))`, `feed_url TEXT`, `title TEXT NOT NULL`, `author TEXT NOT NULL DEFAULT ''`, `thumbnail TEXT`, `followed_at INTEGER NOT NULL` | `id` |
      | `episode_progress` | yes | `episode_id TEXT`, `show_id TEXT`, `position_ms INTEGER NOT NULL`, `duration_ms INTEGER NOT NULL DEFAULT 0`, `played INTEGER NOT NULL DEFAULT 0` | `episode_id` |
      | `downloads` | yes (the phone's list; no audio, F-009 AC-005) | `song_id TEXT`, `title TEXT NOT NULL`, `artist_name TEXT NOT NULL DEFAULT ''`, `thumbnail TEXT`, `downloaded_at INTEGER NOT NULL` | `song_id` |

      The key is the `PRIMARY KEY`. Only the two child tables have foreign keys: a like or play may arrive before its song.
  - **Tests** (CT, `core/tests/db.rs`; files in a fresh temp folder per test, made with `std::env::temp_dir()` plus a unique name, removed at the end; no new dev-dependency):
    - Create: `Db::open` on a new file gives `user_version() == SCHEMA_VERSION`. Every name in `TABLES` is in `sqlite_master`, and no other table is (ignoring `sqlite_%`).
    - Columns: by `PRAGMA table_info`, each `SYNCED_TABLES` entry has `changed_at` (INTEGER, not null) and `deleted` (INTEGER, not null, default `0`). Each other table has neither.
    - Pragmas on the file db: `secure_delete` = 1, `foreign_keys` = 1, `journal_mode` = `wal`. On `open_in_memory`: `secure_delete` = 1, `foreign_keys` = 1, `user_version` = 1.
    - Idempotent: open, insert one `likes` row, drop, open again. `user_version` is unchanged, the row is there, and `SELECT sql FROM sqlite_master ORDER BY name` is identical before and after. `migrate` called twice on one connection returns `Ok` both times.
    - Migrate from 0: a file made by plain `rusqlite::Connection::open` (version 0, no tables) opens through `Db::open` at version 1 with every table.
    - Too new: a file with `PRAGMA user_version = 99` gives `Err(DbError::TooNew { found: 99, supported: 1 })`; afterwards its version is still 99 and it has no tables.
    - Failed step: `migrate_steps(conn, &[MIGRATIONS[0], "CREATE TABLE x(a); SELECT no_such_function();"])` on a new in-memory connection returns `Err(DbError::Sqlite(_))`. `user_version` is 1 and table `x` does not exist.
    - Constraints: inserting `deleted = 2` fails. Deleting a `playlists` row removes its `playlist_songs` rows. Inserting `plays` with the same `(song_id, played_at)` twice fails.
    - Missing folder: `Db::open` on `<temp>/no_such_dir/prism.db` gives `Err(DbError::Sqlite(_))`.
- **S1.2: Link server and pairing (the PC shows the code).** Port of `HandoffPeer.serve` (handshake, pair, auth), `PairingCode` (a new code after every try), limits of 5 tries a minute per address and 20 for all (`PAIR_ASKS_PER_MINUTE*`), `LinkGate` caps (6 / 3), LAN-only accept, deadlines (15 s handshake, 180 s pairing). ACs: **F-009 AC-001**. Tests: CT Rust caller against Rust receiver in-process; wrong code refused and a new code issued; the 6th try in a minute refused; transcript matches the Kotlin vectors. Owner end to end in CP1. Depends on S0.5, S1.1.
  - **Ported:** `HandoffPeer.kt:124-424` (`serve`; `request` for `Pair` and `SignIn` only; `confirmCode`; `pairAllowed`; constants `:426-436`), `HandoffLocal` (`HandoffPeer.kt:10-72`, the members `serve` and `request` call), `LinkPeer`, `HandoffResult`, `HandoffExpect`, `HLink.deadline`/`timeout`/`remote` (`HandoffProtocol.kt:286-299`), `HandoffKeys.newCode` and `PairingCode` (`:334-361`), `LinkGate` (`:367-391`), `Lan.isLocal`/`sameNetwork`/`ownNetworks`/`ownAddresses` (`HttpServer.kt:19-66`), the accept loop and caps of `Handoff.startServer` (`Handoff.kt:507-524`, `PORT` `:787`, `MAX_LINKS*` `:797-798`), and the TV's pairing rules (`Handoff.kt:213-230`, `:427`) and storage (`:101-117`). Built on S0.5's `link::crypto` and `link::wire`; nothing there is reimplemented.
  - **Scope:** the PC is the receiver and says `tv=1`. A paired caller's one command after `auth_ok` is dispatched: `ok` ends (pairing only); `sign_in` and `bring_begin` go to `Local` hooks whose defaults answer `Denied` (S1.3 and S1.4 fill them in on `PcLocal`); `move`, `pull`, `remote`, `now`, `add`, `look`, `follow_start` get `Denied { reason: reason::LATEST }` (Risks, Q2). Starting the server and publishing `mdns::Advert::new(pc_name, local.device(), server.port(), &own_ipv4s())` is S1.5's; so are the QR link and every screen state.
  - **Interface:**
    - `core/Cargo.toml`: add `if-addrs = "0.15"` and `socket2 = "0.6"` (both already in `Cargo.lock` through mdns-sd and reqwest). No new dev-dependency.
    - `lib.rs`: `pub mod peer;` inside `pub mod link { … }`. Everything below without a module is `link::peer`.
    - `link::wire`, additions only (S0.5's tests stay as they are):
      - Receive-only `Msg` variants, tags and required fields as Kotlin's `HMsg` (`HandoffProtocol.kt:179-241`), payloads not interpreted: `Move { snapshot: serde_json::Value }`, `Pull`, `Remote { key: Value, #[serde(default)] value: i64 }`, `Now`, `Add { songs: Value, next: bool }`, `Look { code: String }`, `FollowStart { state: Value }`. `{"t":"nope"}` still decodes to `None`.
      - `Link::peer_ip(&self) -> Option<IpAddr>`: the remote address, IPv4-mapped IPv6 turned into IPv4 (`IpAddr::to_canonical`).
      - `Link::set_timeout(&self, d: Duration) -> io::Result<()>`: each read waits at most `d` (`HLink.timeout`).
      - `Link::deadline(&mut self, d: Option<Duration>)`: `d` from the call, the socket is shut down both ways, whatever the link is doing (a reader trickling one byte at a time included). A new call replaces the last one; `None` cancels it; dropping the `Link` cancels it. At most one helper thread per `Link` (`HLink.deadline`).
    - Constants: `PORT: u16 = 47321`, `HANDSHAKE: Duration = 15 s`, `PAIR_WAIT: Duration = 180 s`, `PAIR_ASKS_PER_MINUTE: usize = 5`, `PAIR_ASKS_PER_MINUTE_ALL: usize = 20`, `MAX_LINKS: usize = 6`, `MAX_LINKS_PER_ADDRESS: usize = 3`, `PREFS_STORE: &str = "connect_handoff"`.
    - `pub mod reason`, the English text of the Kotlin strings, sent as `Denied.reason` or returned as `CallResult::Failed.reason`. Every one is a fixed text or a `format!` of display names only, never a key, nonce, code or cookie:
      - `LATEST = "Both devices need the latest Prism"`, `ANOTHER_DEVICE = "Another device"`, `THE_OTHER_DEVICE = "the other device"`, `TOO_MANY_TRIES = "Too many pairing tries. Wait a minute."`, `NO_MATCH = "That code didn't match. Try again for a new one."`, `COULDNT_REACH = "Couldn't reach it"`, `NO_ANSWER = "It didn't answer"`.
      - `not_paired(them, me) -> String` = `"{them} isn't paired with {me} any more"`; `didnt_answer(them)` = `"{them} didn't answer"`; `not_a_tv(them)` = `"{them} isn't a TV: only a TV takes this"`; `pair_first(them)` = `"Pair with {them} first, then sign it in"`.
      - `pairing_closed(me)` = `"{me} isn't pairing now: on the PC, open Settings → Devices and pick Pair with your phone"`. This is the PC's text in place of the TV's `tv_pairing_closed`, whose steps are TV-only.
    - `#[derive(Debug, Clone, Copy, PartialEq, Eq)] pub struct Timing`, all `Duration`, `Default` = Kotlin's values. It is the test hook for every deadline and pause:
      - `handshake` 15 s (`HANDSHAKE_MS`), `first_read` 8 s, `pair_wait` 180 s (`PAIR_WAIT_MS`), `after_code` 10 s (the receiver's wait for `auth` after `paired`; the caller's read timeout once the code is typed), `command` 20 s, `request` 60 s (`REQUEST_MS`), `refused_auth_pause` 400 ms, `wrong_code_pause` 700 ms.
    - `pub type Clock = Arc<dyn Fn() -> u64 + Send + Sync>`: milliseconds since the Unix epoch. `pub fn system_clock() -> Clock`.
    - `pub trait Local: Send + Sync`, this device's side (`HandoffLocal`). Methods take `&self`; an implementation keeps its own locks:
      - `name(&self) -> String`, `device(&self) -> String`, `is_tv(&self) -> bool { false }`.
      - `secret_for(&self, device: &str) -> Option<[u8; 32]>`.
      - `save_pairing(&self, device: &str, name: &str, key: &[u8; 32]) -> bool`: `false` when it could not be stored.
      - `takes_pairing(&self) -> bool { true }`, `pairing_code(&self, from: &str) -> Option<String>`, `pairing_ended(&self, code: &str, matched: bool) -> bool { matched }`, `show_code(&self, code: Option<&str>, from: &str) {}`.
      - `pair_event(&self, e: PairEvent) {}`: a PC addition for `pair.md`'s states; Kotlin has no equivalent.
      - `sign_in(&self, values: &BTreeMap<String, String>, account: &str, from: &str) -> Option<String> { Some(reason::LATEST.into()) }`: `None` when signed in, else why not.
      - `bring(&self, link: &mut Link, size: i64, sha256: &str, chunks: i32, from: &str, from_tv: bool)`: the default sends `Denied { reason: LATEST, unpaired: false }`.
    - `#[derive(Debug, Clone, PartialEq, Eq)] pub enum PairEvent { Asking { from: String }, TooManyTries { from: String }, WrongCode { from: String } }`:
      - `Asking` is raised once `enter_code` is sent.
      - `TooManyTries` is raised when `pair_allowed` refuses.
      - `WrongCode` is raised when `pairing_ended` returns `false`.
    - `#[derive(Debug, Clone, PartialEq, Eq)] pub struct LinkPeer { pub device: String, pub name: String, pub tv: bool }`.
    - `#[derive(Debug, Clone, PartialEq, Eq)] pub enum Served`, what one `serve` did:
      - `Ended`: the connection ended or misbehaved; nothing was answered.
      - `Denied { reason: String, unpaired: bool }`: exactly what was sent.
      - `Done { device: String, name: String, paired_now: bool }`: the caller proved its key; its one command, whatever it was, was handled.
    - `#[derive(Debug, Clone, PartialEq, Eq)] pub enum CallResult { Done { peer: Option<LinkPeer> }, Failed { reason: String }, Unpaired, Cancelled }` (`HandoffResult`). `peer` is `Some` for `Request::Pair` only.
    - `pub enum Request { Pair, SignIn { values: BTreeMap<String, String>, account: String } }`. S1.4 adds `Bring`. `#[derive(Default)] pub struct Expect { pub device: Option<String>, pub repair: bool }`.
    - `pub struct Peer`, `Send + Sync`, shared as `Arc<Peer>` by the server's threads:
      - `Peer::new(local: Arc<dyn Local>) -> Peer` is `Peer::with(local, Timing::default(), system_clock())`.
      - `Peer::with(local: Arc<dyn Local>, timing: Timing, clock: Clock) -> Peer`.
      - `serve(&self, link: &mut Link) -> Served` is `serve_from(link, link.peer_ip().unwrap_or(Ipv4Addr::UNSPECIFIED.into()))`.
      - `serve_from(&self, link: &mut Link, from: IpAddr) -> Served`. This is the address hook: the pairing limits count `from`.
      - `pair_allowed(&self, from: IpAddr) -> bool`: `pairAllowed`, public for tests, and counts the try. Under one lock, with `now = clock()`, it first drops every stored time `< now - 60_000`. It refuses when `from` holds 5 or all addresses together hold 20. Otherwise it records `now` for `from`. A time exactly 60 000 ms old still counts.
      - `request(&self, link: &mut Link, request: Request, expect: &Expect, ask_code: &mut dyn FnMut(&str) -> Option<String>) -> CallResult`: `HandoffPeer.request` for `Pair` and `SignIn` (`:270-338`, `:372`, `answer` `:386-393`). The typed code keeps ASCII digits only and must be 6 long, else `Cancelled`.
    - `serve_from`, step by step (`:159-259`), with `them` = the hello's name trimmed, cut to 60 UTF-16 units without splitting a pair, or `ANOTHER_DEVICE` if blank:
      1. `deadline(handshake)`, `set_timeout(first_read)`. The first message must be `hello`, else `Ended`.
      2. `version != 2`, a `key` that is not 64 hex characters, or a `nonce` that is not 32 characters gives `Denied(LATEST)`. Hex is strict: `+`/`-` signs, which Kotlin's `toInt(16)` takes, are refused.
      3. Send `challenge` with `local.name()`, `local.device()`, a fresh 16-byte nonce in lowercase hex, a fresh X25519 public key and `local.is_tv()`. An all-zero shared secret then gives `Ended`.
      4. Build the transcript with `crypto::Transcript`, the hello's side as caller.
      5. `auth`: compare against `crypto::proof(secret, "c", t)` in constant time. No secret or a mismatch: sleep `refused_auth_pause`, send `Denied { not_paired(them, local.name()), unpaired: true }`.
      6. `pair_request`: `!takes_pairing()` gives `Denied(pairing_closed)`, not counted. Then `!pair_allowed(from)` gives `Denied(TOO_MANY_TRIES)` and `TooManyTries`. `pairing_code(them) == None` gives `Denied(pairing_closed)`. Otherwise send `enter_code` and raise `Asking`. Then `deadline(pair_wait + handshake)`, `set_timeout(pair_wait)`, and the 20 rounds (`confirmCode`: the caller commits and reveals first; the receiver checks each reveal before revealing).
      7. Rounds over: `pairing_ended(code, matched) == false` gives `WrongCode`, a sleep of `wrong_code_pause`, then `Denied(NO_MATCH)`. Otherwise `key = crypto::pairing_key(shared, t)`. `save_pairing` false gives `Ended`. Else send `paired`, `deadline(handshake)`, `set_timeout(after_code)`, and read `auth` proving `key`. Anything else gives `Ended`, with no answer, as Kotlin.
      8. On every exit from step 6 on, a drop guard calls `pairing_ended(code, false)` if the rounds never finished (a panic), then `show_code(None, them)`.
      9. Proved: `deadline(None)`. Send `auth_ok` with `proof(key, "s", t)`. `set_channel(SealedChannel::new(to_caller, to_receiver))` from `crypto::session_keys`. `set_timeout(command)`. Read one command and dispatch it (Scope). `account` is cut to 200 UTF-16 units before `sign_in`. `bring` gets `from_tv = hello.tv`.
      10. Send failures are ignored, as Kotlin's `send` result is; the next read ends the connection.
    - `pub fn new_code() -> String`: 6 digits, `100000..=999999`, uniform. It draws a `u32` from `getrandom`, redraws values `>= 4_294_800_000`, then takes `100_000 + x % 900_000`.
    - `pub struct PairingCode`, `Send + Sync`:
      - `new()` uses `new_code`; `with_generator(next: Box<dyn FnMut() -> String + Send>)` is the test hook.
      - `open(&self) -> String`, `close(&self)`, `value(&self) -> Option<String>`.
      - `ended(&self, code: &str, matched: bool) -> bool`: if `code` is in force, the value becomes `None` when matched, else a new code. It returns `matched && in_force`.
    - `pub struct Gate` (`LinkGate`):
      - `Gate::new(max: usize, per_address: usize, serve: Arc<dyn Fn(TcpStream, IpAddr) + Send + Sync>) -> Gate`.
      - `take(&self, s: TcpStream, from: IpAddr) -> bool`: refused when `from` already has `per_address` running or all together have `max`. A refused stream is closed at once. An accepted one is served on a thread of its own; after `serve` returns or panics, the stream is shut down and the slot freed.
      - `active(&self) -> usize`, `active_from(&self, ip: IpAddr) -> usize`.
    - LAN (`Lan`). Every function first turns an IPv4-mapped address into IPv4:
      - `is_local(ip: IpAddr) -> bool`: loopback; IPv4 10/8, 172.16/12, 192.168/16, 169.254/16; IPv6 fe80::/10, fec0::/10 (Java's site-local), fc00::/7.
      - `same_network(ip: IpAddr, own: &[(IpAddr, u8)]) -> bool`: the first `prefix` bits are equal. Different families or `prefix == 0` give `false`.
      - `accepts(ip: IpAddr, own: &[(IpAddr, u8)]) -> bool` = `is_local(ip) || same_network(ip, own)`.
      - `own_networks() -> Vec<(IpAddr, u8)>`: `if_addrs::get_if_addrs()`, not loopback, prefix counted from the netmask; empty on error.
      - `own_ipv4s() -> Vec<Ipv4Addr>`: the private IPv4s of `own_networks`, for the advert and the QR link.
    - `pub struct Server` (`Handoff.startServer`):
      - `Server::start(peer: Arc<Peer>) -> io::Result<Server>`: `PORT`, else a free port.
      - `Server::start_at(peer: Arc<Peer>, port: u16) -> io::Result<Server>`: `0` = any free port (tests).
      - Binding: one `socket2` listener on `[::]:port` with `only_v6(false)`, so IPv4 phones reach it too (Windows defaults to IPv6 only). If IPv6 is unavailable, `0.0.0.0:port`.
      - Each accept: canonical address; `accepts(ip, &own_networks())` or close; `set_nodelay(true)`; then `Gate::new(MAX_LINKS, MAX_LINKS_PER_ADDRESS, …).take(s, ip)`. The gate's `serve` is `Link::new` then `peer.serve_from(&mut link, ip)`.
      - An accept error while running is retried after 100 ms. Kotlin ends the loop there, which would silently stop the PC's server.
      - `port(&self) -> u16`. `stop(self)` returns once the accept thread has ended; connections in flight run to their end. `Drop` stops too.
    - `pub enum PairState { Closed, Waiting, Asking { from: String }, WrongCode, TooManyTries, Paired { device: String, name: String } }`, for S1.5's `pair.md` states.
    - `pub struct PcLocal`, `impl Local`, the PC's side:
      - Storage: `Arc<Mutex<Db>>` and S1.1's `prefs` table, store `PREFS_STORE`, Android's keys and typed text. `me` holds `s:<uuid>`; `k:<device>` holds `s:<64 lowercase hex>`; `n:<device>` holds `s:<name>`. Rows have `changed_at = clock()` and `deleted = 0`.
      - `PcLocal::open(db: Arc<Mutex<Db>>, pc_name: &str) -> Result<PcLocal, DbError>` is `with(db, pc_name, system_clock(), PairingCode::new())`.
      - `PcLocal::with(db, pc_name: &str, clock: Clock, codes: PairingCode) -> Result<PcLocal, DbError>`: reads `me`, else writes a new UUID v4 (16 `getrandom` bytes, version and variant bits set, lowercase 8-4-4-4-12).
      - `device()` is that id, stable across reopenings. `name()` is `pc_name`. `is_tv()` is `true`.
      - `takes_pairing()` is `code().is_some()`. `pairing_code(_)` is `code()`. `pairing_ended` is `PairingCode::ended`. `show_code` does nothing, as a TV.
      - `secret_for`: the `k:` row, `None` unless it is 64 hex characters.
      - `save_pairing`: upserts the `k:` and `n:` rows in one transaction, then sets `PairState::Paired`. A poisoned lock is recovered as in the rest of the file. A `DbError` gives `false`: the phone gets `reason::COULDNT_SAVE` ("Couldn't save the pairing. Try again."), the PC goes back to `Waiting` with a new code, and `request` returns `failed(COULDNT_SAVE)` (D-033).
      - `pair_event` sets `pair_state`. `sign_in` and `bring` keep the trait defaults until S1.3 and S1.4.
      - `open_pairing(&self) -> String` sets `Waiting`. `close_pairing(&self)` sets `Closed`. `code(&self) -> Option<String>`, `pair_state(&self) -> PairState`.
      - `paired_devices(&self) -> Result<Vec<(String, String)>, DbError>`: (device, name), sorted by lowercased name.
      - `forget(&self, device: &str) -> Result<(), DbError>`: `DELETE`s both rows. There is no tombstone: the store never syncs.
  - **Tests** (CT, `core/tests/link_peer.rs`; loopback only; a test `MemLocal` implementing `Local` for callers; `Timing` with pauses of 0 to 50 ms except where a test times them; receivers are `PcLocal` on `Db::open_in_memory()` unless stated):
    - Pair: over `Server::start_at(peer, 0)`, with `open_pairing()` done, `request(Pair)` with the shown code gives `Done { peer: Some(LinkPeer { device: pc.device(), name, tv: true }) }`. Both sides store the same 32-byte key. `pair_state()` is `Paired`. `code()` is `None` afterwards, and a second `pair_request` gets `Denied(pairing_closed)`.
    - Later connection: the same caller's `request(Pair)` gives `Done` without calling `ask_code`, and `Served::Done { paired_now: false }`.
    - Wrong code: the caller gets `Failed { NO_MATCH }`; nothing is stored on either side; `code()` is a new value (fixed `with_generator`); `pair_state()` is `WrongCode`. The old code then fails, and the new code pairs.
    - Limits:
      - With a fake `Clock`, 5 wrong tries from loopback, then the 6th gives `Failed { TOO_MANY_TRIES }`; `ask_code` is not called, the code is unchanged and the state is `TooManyTries`.
      - At +60 000 ms the 6th is still refused; at +60 001 ms it reaches the code.
      - `pair_allowed` on 4 addresses × 5, then a 5th address is refused (the 20 cap).
      - Asks while pairing is closed are never counted.
    - Proof refused: a caller holding a wrong key for the PC gets `Unpaired`, and keeps its key. The receiver's answer is `Denied { not_paired(..), unpaired: true }`.
    - Bad hello: version 1, a 31-byte key, non-hex key, a 31-character nonce: each gives `Denied(LATEST)`. A first line that is not `hello` gives `Served::Ended` with nothing sent. An all-zero (low-order) key gives a `challenge`, then `Ended`.
    - Transcript, from a scripted phone built only on `crypto` and `wire::Link`, with the private key of `vectors.json` `x25519.keys[0]`:
      - It pairs and proves; the stored secret equals `crypto::pairing_key(shared, Transcript { caller = phone … }.text())`.
      - `auth_ok.mac` equals `crypto::proof(key, "s", t.text())`. The `challenge` carries `tv: true`, `pc.device()`, a 32-character lowercase nonce and a 64-character key.
      - The same proof made with the `tv` bits swapped is refused (`unpaired: true`).
      - After `auth_ok` the scripted phone's `SealedChannel::new(to_receiver, to_caller)` sends a sealed `ok`, and `serve` returns `Done`.
    - Commands after auth: `sign_in`, `bring_begin`, `follow_start`, `move` and `look` each get `Denied(LATEST)` on the sealed channel.
    - Caller rules: `SignIn` to a receiver with `is_tv() == false` gives `Failed { not_a_tv }`; to an unpaired TV, `Failed { pair_first }` with no `pair_request` sent. `Expect { device: Some("other") }` gives `Failed { didnt_answer(them) }`.
    - Deadlines (`handshake` 300 ms, `pair_wait` 500 ms):
      - A caller that sends `hello` then nothing, or trickles a long `hello` one byte per 50 ms, is cut within handshake + 1 s.
      - A caller stalled at the code is cut after `pair_wait`, not after `handshake`; that try counts as wrong and a new code shows.
      - A proved caller idle for 1 s (more than `handshake`, less than `command`) is still served.
    - Gate:
      - `Gate::new(6, 3, blocking serve)`: 3 from one address are taken; the 4th is refused and its peer reads EOF.
      - Takes from other addresses stop at 6 in total. Ending one frees a slot.
      - A `serve` that panics frees its slot.
    - LAN:
      - `is_local` is true for 127.0.0.1, ::1, 10.1.2.3, 172.16.0.1, 172.31.255.255, 192.168.1.2, 169.254.1.1, fe80::1, fc00::1, fd12::1, fec0::1 and ::ffff:192.168.1.2.
      - It is false for 8.8.8.8, 172.32.0.1, 100.64.0.1, 2001:db8::1 and ::ffff:8.8.8.8.
      - `same_network(100.64.0.5, [(100.64.0.2, 24)])` is true; prefix 0 and mixed families are false.
    - Server: `start` while `PORT` is held by the test gives another port. After `stop`, the port refuses connections.
    - Concurrency: two callers typing the same code at once: at most one `Done`.
    - `PairingCode` and `new_code`:
      - `PairingCode` with a fixed generator: open, a stale `ended`, a wrong `ended` (new code), a right `ended` (`None`), `close`.
      - `new_code` over 10 000 draws: 6 ASCII digits within range.
    - `PcLocal`:
      - `device()` is the same after reopening a file db, and is a v4 UUID.
      - The `prefs` rows are as listed. `forget` leaves 0 rows. A malformed `k:` value gives `None`.
      - A hello name of 100 characters is stored as 60.
  - **Risks of this slice:**
    - The pairing keys live in plain SQLite, as Android keeps them in private SharedPreferences. They sit in `prefs`, a synced table: S6.2's allowlist must never include `connect_handoff`; Android's backup drops it too (`Backup.kt:360`).
    - The receive-only `Msg` variants accept any JSON payload where Kotlin would refuse a malformed one; the PC only answers them `Denied`.
    - `LATEST` for unsupported commands and `pairing_closed` are copy the phone shows; M6 (Q2) may change them.
- **S1.3: Sign-in, account and sign-out.** Handle `sign_in` (filter to `SIGN_IN_KEYS`, cookie required); `core/src/secrets.rs` (a key in a DPAPI-protected file in Prism's data folder, the session sealed with it in the db, D-016, D-036); build `ytm::Session` from `cookie`, `visitor_data`, `data_sync_id` and `auth_user` (`Handoff.kt:793`), applied as D-020 says; account name and picture from `account_name` and `account_avatar`, with no request; `Locale` from the Windows user locale; a visitor id the client fetches goes back into the stored session; sign-out deletes the key file, the sealed session and the account-scoped rows, then checkpoints the WAL. ACs: **F-003 AC-001, AC-006**. Tests: CT with a fixture sign-in sent over the link; after sign-out, a scan of the data directory and the db/WAL bytes for the cookie value finds nothing. Depends on S0.4, S1.2.
  - **Ported:** `Handoff.signIn` (`Handoff.kt:472-486`), `SIGN_IN_KEYS` (`:793`), the typed text of `BackupValue.tag`/`put` (`BackupValue.kt:21-46`) for the values the phone sends (`Settings.forBackup`, `Settings.kt:3470-3475`), `AppSettings.isLoggedIn` (`Settings.kt:2042`: the cookie contains `SAPISID`), the visitor-id save of `InnerTube.fetchClientVersion` (`InnerTube.kt:30`, `:176-185`), and the sign-out of `SettingsScreen.signOut` (`SettingsScreen.kt:277-282`) with `Settings.logout` (`Settings.kt:3628-3631`) and `LibraryRepository.forgetAccount` (`LibraryRepository.kt:111-119`). Storage follows D-016, not Android's DataStore.
  - **Scope:** storing, loading and removing the session and the account's name, email, picture and sending phone; the PC's `Local::sign_in`; building the `InnerTube` client for later slices. Not here: drawing the picture (S1.5, S4.3), the Settings account card and its Sign out button (S4.6), `setOnboarded` and the first-run flag (S1.5), `library.syncInBackground` (S2.9), a content-country override of `gl` (the slice that ports that setting). The S1.1 schema holds no account library copy or account Home yet: S2.9 and S2.11 append their `DELETE`s to `ACCOUNT_SCOPED` when they add them.
  - **Interface:**
    - `core/Cargo.toml`: the `windows-sys` features become `["Win32_Networking_WinSock", "Win32_Foundation", "Win32_Security_Cryptography", "Win32_Globalization"]`. `Win32_Security_Credentials` goes. No new crate: AES-GCM, base64, getrandom and serde are already there. DPAPI is called through `windows-sys` 0.61: `CryptProtectData`, `CryptUnprotectData`, `CRYPT_INTEGER_BLOB` and `CRYPTPROTECT_UI_FORBIDDEN` (`Win32_Security_Cryptography`), `LocalFree` and `GetLastError` (`Win32_Foundation`).
    - `lib.rs`: `pub mod account; pub mod secrets;`.
    - `ytm::client`, additions only (S0.4's tests stay as they are):
      - `Session` also derives `PartialEq, Eq`. Its `Debug` stays as it is.
      - `Locale::from_tag(tag: &str) -> Locale`: subtags split on `-` or `_`. `hl` is the first subtag; `gl` is the first later subtag of exactly 2 ASCII letters, else `""`; then `Locale::new(hl, gl)`. So `it-IT` is `it`/`IT`, `zh-Hans-CN` is `zh`/`CN`, `es-419` is `es`/`US` (as Java's country `419` fails `InnerTube.kt:90`), `ca-ES-valencia` is `ca`/`ES`, `en` and `""` are `en`/`US`.
      - `Locale::system() -> Locale`: `from_tag` of `GetUserDefaultLocaleName` on Windows; `en`/`US` if that call fails, and on other targets.
      - `InnerTube::with_visitor_saver(self, save: Arc<dyn Fn(&str) + Send + Sync>) -> InnerTube`, Android's `saveVisitorData` (`InnerTube.kt:30`). `save` is called at most once per client, inside the one-time fetch, with the page's `VISITOR_DATA`, and only when the fetch took one (the session has a blank `visitor_data`, or there is no session; `:181-182`). Without a saver nothing changes.
    - `secrets` (D-016 as amended by D-036: a random key protected with DPAPI in a file in Prism's data folder; the session sealed with it in the db):
      - `pub const KEY_FILE: &str = "session.key"`, the key file's name. The app opens `DpapiFile::new(<data folder>.join(KEY_FILE))`, next to the db; the data folder's path is S1.5's.
      - `pub const AAD: &[u8] = b"prism.session.v1"`.
      - `#[derive(Debug)] pub enum SecretError { Store { code: u32 }, Db(DbError), WalBusy }`, with `Display`, `std::error::Error` and `From<DbError>`. `code` is the Win32 error: `GetLastError()` after a failed DPAPI call, `io::Error::raw_os_error()` after a failed file call (`0` when there is none). No variant holds a key, a cookie or any session value; `Display` names the kind only.
      - `pub trait KeyStore: Send + Sync`, the test hook for the key file:
        - `get(&self) -> Result<Option<[u8; 32]>, SecretError>`: `None` when there is no key or the stored key is not 32 bytes.
        - `set(&self, key: &[u8; 32]) -> Result<(), SecretError>`: creates or replaces.
        - `delete(&self) -> Result<(), SecretError>`: `Ok` when there is no key.
      - `pub struct DpapiFile` (`cfg(windows)`), `impl KeyStore` (D-036; replaces round 1's `CredentialManager`, which goes with `TARGET`, its `Default` impl and its 3 tests):
        - `DpapiFile::new(path: impl Into<PathBuf>) -> DpapiFile`. It touches no file; tests pass a path in their temp folder. No `Default`.
        - `set`: `CryptProtectData` over the 32 key bytes, no description, no entropy, no prompt, `dwFlags = CRYPTPROTECT_UI_FORBIDDEN` (current user: no `CRYPTPROTECT_LOCAL_MACHINE`). The output blob is written to `<path>.tmp`, then `std::fs::rename`d over `path`. The output is freed with `LocalFree`. It does not create the folder: a missing folder is `Err(Store { code: 3 })` (`ERROR_PATH_NOT_FOUND`). A failed write or rename removes `<path>.tmp`, errors ignored.
        - `get`: reads `path`. `NotFound` is `Ok(None)`; any other read error is `Err(Store { .. })`. A blob `CryptUnprotectData` refuses (another user, another PC, a lost DPAPI master key, a damaged or empty file) is `Ok(None)`, and so is a plain result that is not 32 bytes. Its output is freed with `LocalFree`.
        - `delete`: `remove_file` on `path`, then on `<path>.tmp`; `NotFound` is `Ok` for each. It tries both and returns the first error.
      - `#[derive(Default)] pub struct MemoryKeys`, `impl KeyStore`, public so integration tests can use it: `key(&self) -> Option<[u8; 32]>` shows what is held; `fail_writes(&self, on: bool)`: while on, `set` and `delete` return `Err(Store { code: 5 })` and change nothing.
      - `seal_session(key: &[u8; 32], s: &Session) -> Vec<u8>`: AES-256-GCM, a fresh 12-byte nonce from `getrandom`, `AAD`, over the JSON `{"cookie","visitor_data","data_sync_id","auth_user"}`. Output: nonce, then ciphertext and tag.
      - `open_session(key: &[u8; 32], sealed: &[u8]) -> Option<Session>`: `None` when shorter than 28 bytes, on a failed tag, on JSON that is not that shape, or on a blank cookie.
      - The sealed session is the `prefs` row store `account::PREFS_STORE`, key `session`, value `s:` + standard Base64 of `seal_session`, `deleted = 0`, `changed_at = now_ms`.
      - `save_session(keys: &dyn KeyStore, db: &Db, s: &Session, now_ms: i64) -> Result<(), SecretError>`: uses the stored key, else makes one (32 `getrandom` bytes) and `set`s it first; then upserts the `session` row.
      - `load_session(keys: &dyn KeyStore, db: &Db) -> Option<Session>`: `None` when there is no key, no row, a value that is not `s:` + Base64, or `open_session` fails. A store or db error is also `None`.
      - `delete_session(keys: &dyn KeyStore, db: &Db) -> Result<(), SecretError>`: `delete`s the key and hard-deletes the `session` row (no tombstone: the store never syncs). It tries both and returns the first error.
    - `account`:
      - `pub const SIGN_IN_KEYS: &[&str] = &["cookie", "visitor_data", "data_sync_id", "auth_user", "account_name", "account_email", "account_avatar"]` (`Handoff.kt:793`).
      - `pub const PREFS_STORE: &str = "account"`. Its rows: `session` (above), `account_name`, `account_email`, `account_avatar`, `signed_in_from`, each `s:<text>`, `changed_at = clock()`, `deleted = 0`. It is device-only (D-027): S6.2's allowlist never includes it, as `connect_handoff` (D-032).
      - `pub const ACCOUNT_SCOPED: &[&str] = &["DELETE FROM prefs WHERE store = 'account'"]`: run in order, in one transaction, at sign-out and before a new sign-in is written. Later slices append the `DELETE`s for the account's library copy and Home.
      - Values are Android's typed text (`BackupValue.kt:21-46`): the text after the first `:`. A string value is used only with the `s` tag; `auth_user` only with `i` and a `u32`, else `0`; any other tag counts as missing.
      - `#[derive(Debug, Clone, PartialEq, Eq)] pub struct AccountInfo { pub name: String, pub email: String, pub avatar: String, pub from: String }`. `avatar` is the picture's URL as sent; `from` is the phone's name (settings.md: "Signed in through Pixel 9").
      - `#[derive(Debug)] pub enum SignInError { NoCookie, Secret(SecretError) }`, with `Display` and `std::error::Error`, no values.
      - `pub struct Accounts`, `Send + Sync`, shared as `Arc<Accounts>`. It holds the session in memory under one `Mutex`, with an epoch counter. `sign_in`, `sign_out` and the visitor saver hold that lock for their whole run. Lock order: its own lock, then the db's. A poisoned lock is recovered as in `link::peer`.
        - `Accounts::open(db: Arc<Mutex<Db>>, keys: Arc<dyn KeyStore>) -> Accounts` is `with(db, keys, system_clock(), Locale::system())`.
        - `Accounts::with(db, keys, clock: Clock, locale: Locale) -> Accounts`: `read_session`. If the sign-in is gone or unusable (key file missing, refused by DPAPI or the wrong length; row missing or not opening) it clears the half state: `keys.delete()` and `ACCOUNT_SCOPED`, errors ignored. A read error from the key store or the db leaves the key and the rows untouched and starts signed out for this run only (S1.3 round 3).
        - `session(&self) -> Option<Session>`, `locale(&self) -> Locale`.
        - `signed_in(&self) -> bool`: a session whose cookie contains `SAPISID` (`Settings.kt:2042`).
        - `account(&self) -> Result<Option<AccountInfo>, DbError>`: `None` when there is no session; missing rows read as `""`.
        - `sign_in(&self, values: &BTreeMap<String, String>, from: &str) -> Result<AccountInfo, SignInError>`:
          1. Keep only `SIGN_IN_KEYS`. A cookie that is missing, not `s:`, or blank after trimming gives `NoCookie`, and nothing changes. Kotlin checks the tagged text, so `"s:"` passes there; the PC refuses it.
          2. Build `Session { cookie, visitor_data, data_sync_id, auth_user }` and the `AccountInfo`; missing strings are `""`.
          3. A new key each time: make 32 random bytes and `keys.set` them, replacing any old key (an old sealed session becomes unreadable).
          4. One transaction: `ACCOUNT_SCOPED`, then the `session` row and the four info rows. This is Kotlin's `forgetAccount` before `fromBackup` when another account was signed in (`Handoff.kt:478-480`).
          5. Step 3 or 4 failing gives `Secret(..)`. The PC is then signed out: `keys.delete()`, `ACCOUNT_SCOPED` and the session in memory dropped, errors ignored.
          6. Success: the session in memory, the epoch + 1.
        - `sign_out(&self) -> Result<(), SecretError>`, in this order, every step run whatever the one before gave:
          1. The session in memory dropped, the epoch + 1.
          2. `keys.delete()`.
          3. `ACCOUNT_SCOPED` in one transaction.
          4. `PRAGMA wal_checkpoint(TRUNCATE)`. A result row with `busy != 0` is `WalBusy`. This is the S1.1 leftover: `secure_delete` does not clear WAL frames, and `journal_size_limit = 0` makes the WAL file 0 bytes.
          It returns the first error. Nothing is sent to the phone: it stays signed in.
        - `client(self: &Arc<Self>) -> InnerTube` is `client_at(ORIGIN)`. `client_at(self: &Arc<Self>, base_url: &str) -> InnerTube` is for tests: `InnerTube::with_base_url(session if signed_in() else None, locale, base_url)` with a visitor saver. The saver holds a `Weak<Accounts>` and the epoch at build time. It acts only if the epoch is unchanged and the session's `visitor_data` is blank: it sets it in memory and calls `save_session` with the stored key and a new nonce. A save error is ignored, as Kotlin's `edit` is.
    - `link::peer`, additions only (S1.2's tests stay as they are):
      - `reason::COULDNT_SAVE_SIGN_IN = "Couldn't save the sign-in. Try again."` (D-034).
      - `PairState::SignedIn { account: String, from: String }`, Kotlin's `_signedIn.tryEmit(account)` (`Handoff.kt:484`), for S1.5 to move from `pair.md` to `first-sync.md`.
      - `PcLocal::with_accounts(self, accounts: Arc<Accounts>) -> PcLocal`. `open` and `with` keep their signatures.
      - `PcLocal::sign_in(values, account, from)`. Without accounts it keeps the trait default (`LATEST`). With them: `NoCookie` gives `Some(reason::not_a_tv(&self.name()))`, Kotlin's text at `Handoff.kt:476`; `Secret(_)` gives `Some(COULDNT_SAVE_SIGN_IN)`; `Ok` sets `PairState::SignedIn { account, from }` and gives `None`.
  - **Fixture:** `desktop-rust/core/tests/fixtures/link/sign_in.json`, hand-written, invented values only, in the shape `Settings.forBackup` sends: `{ "account": "listener@example.com", "values": { … } }`. The values: `cookie` `s:SAPISID=PrismTestSapisid0001; __Secure-3PAPISID=PrismTestSapisid0001; SID=PrismTestSid0000000001`, `visitor_data` `s:` (blank), `data_sync_id` `s:BRAND123||USER456`, `auth_user` `i:1`, `account_name`, `account_email`, `account_avatar` (`s:`), plus three keys that must not arrive: `account_saved_at` `l:1700000000000`, `discord_token` `s:DiscordMustNotArrive01`, `lastfm_session` `s:LastfmMustNotArrive01`.
  - **Tests** (CT, `core/tests/account.rs`. Files go in a fresh temp folder per test, as in `db.rs`. Keys are `MemoryKeys`, except in the sign-out scan and the DPAPI key file group, which use the real `DpapiFile` on Windows; the clock is fixed. Link tests use S1.2's `Server::start_at(peer, 0)`, a paired `MemLocal` caller and `PcLocal::with(..).with_accounts(..)`):
    - Over the link (AC-001): `request(SignIn { values, account })` from the fixture gives `Done { peer: None }`.
      - `pair_state()` is `SignedIn { account: "listener@example.com", from: <caller name> }`.
      - `account()` holds the fixture's name, email and picture, and `from`.
      - `session()` holds the cookie, `data_sync_id` and `auth_user` 1.
      - The db holds no row and no byte of the three extra keys' values.
    - Refused: a fixture without `cookie`, or with `s:`, `s:   `, `i:5` or `cookie` only under another key, gives `Failed { not_a_tv(pc name) }`. Nothing is in `MemoryKeys`, no `account` row exists, and the state is not `SignedIn`.
    - Save failure: `fail_writes(true)` gives `Failed { COULDNT_SAVE_SIGN_IN }`, signed out, no rows. A test trigger `BEFORE INSERT ON prefs WHEN NEW.store = 'account' BEGIN SELECT RAISE(ABORT, 'x'); END` gives the same, and the key is gone.
    - Typed text: `auth_user` `i:2` is 2; `i:-1`, `i:x`, `s:3` and missing are 0. `s:a:b` is `a:b`.
    - Account applied (D-020): `client_at` a local server (the `ytm_client.rs` setup) sends `Cookie`, `X-Goog-AuthUser: 1` and `context.user.onBehalfOfUser == "BRAND123"`. A session whose cookie lacks `SAPISID` builds a client with `signed_in() == false` that sends no `Cookie`.
    - Visitor id:
      - A blank `visitor_data` and a `GET /` page holding `"VISITOR_DATA":"CgtQcmlzbVZpc2l0b3I%3D"`: after one `post`, `session().visitor_data` is that value. A new `Accounts::with` on the same db and keys loads it.
      - With a visitor id already set, the saver is not called.
      - A client built before `sign_out`, whose first request runs after it, leaves `MemoryKeys` empty and no `account` row.
    - Sign in twice: the second account replaces the first. The key held differs. No row of the first account is left.
    - Sign-out scan (AC-006, D-016, D-036), on a file db. Keys are `DpapiFile::new(<temp>/KEY_FILE)` on Windows (`MemoryKeys` elsewhere), in the same temp folder as the db:
      - Sign in over the link. Before sign-out, no file in the temp folder holds the cookie or any of its values of 8 characters or more. On Windows, the key file exists and its bytes do not hold the 32 key bytes `get` returns.
      - Then `sign_out()` is `Ok`. The key store's `get` is `Ok(None)`, and `prefs` has no `account` row. On Windows, neither `<temp>/session.key` nor `<temp>/session.key.tmp` exists.
      - The `-wal` file is absent or 0 bytes.
      - The bytes of every file in the folder (db, `-wal`, `-shm`, any key file) hold none of: the cookie values, the account's name, email and picture URL, the Base64 text of the sealed session, the 32 key bytes.
      - The test runs no checkpoint of its own.
    - `sign_out` with `fail_writes(true)`: `Err(Store { .. })`; the rows are gone anyway and `signed_in()` is false. `sign_out` when signed out is `Ok`.
    - Start-up: `account` rows without a key, or a key without a `session` row, give `with(..)` signed out with neither left.
    - `secrets`:
      - `open_session(seal_session(k, s))` equals `s`.
      - A wrong key, one flipped byte, a 27-byte input or another AAD give `None`.
      - Two seals of one session differ.
    - `Locale::from_tag`: the cases above, plus `sr-Latn-RS` (`sr`/`RS`), `qps-ploc` (`qps`/`US`), `x-IV` (`en`/`US`), `en_GB` (`en`/`GB`).
    - DPAPI key file (`cfg(windows)`, runs on CI and on the owner's PC; replaces round 1's 3 Credential Manager tests): the real `DpapiFile::new(<temp>/session.key)`, a fresh temp folder per test:
      - Set, read, replaced and deleted: `get` is `None` with no file; after `set`, `get` gives the key back; a second `set` with another key replaces it; after `delete`, `get` is `None` and the file is gone. A second `delete` is `Ok`. No `<path>.tmp` is left after any step.
      - A key of 32 `0x00` bytes and one of 32 `0xFF` bytes survive a `set` and `get`.
      - Two paths in one folder do not share a key.
      - The file's bytes do not hold the 32 key bytes.
      - A file of 0 bytes, and one of 64 random bytes, give `get` `Ok(None)`. `Accounts::with` on such a file plus `account` rows is signed out, with neither the file nor the rows left.
      - `set` on a path whose folder does not exist gives `Err(Store { code: 3 })`, and no file is made.
    - Concurrency: 8 threads mixing `sign_in` and `sign_out` on one `Arc<Accounts>`. In the end, either `load_session` equals `session()`, or there is no key and no row.
    - Leaks: `Debug` and `Display` of `SecretError`, `SignInError` and `Session` never hold the cookie.
  - **Risks of this slice:**
    - The session is a `String` in memory and is not wiped on sign-out; F-003 AC-006 is about disk. The key in memory is not wiped either.
    - `remove_file` does not overwrite the key file's sectors, as `CredDeleteW` did not. D-016 and D-036 accept this: the deleted blob opens only under the same Windows user, and the sealed session it opens is cleared from the db and the WAL (`secure_delete`, the checkpoint).
    - Any program running as the same Windows user can call `CryptUnprotectData` on the key file, as it could read a Credential Manager entry. D-036 accepts this.
    - `Accounts::with` clearing a half state also signs out a listener whose key file is deleted or no longer opens: a data folder copied to another user or PC, or a lost DPAPI master key (a password reset by an admin). That is the intended result.
  - **Owner settled, 2026-12-08:**
    1. A sign-in the PC can't save: the phone shows "Couldn't save the sign-in. Try again." and the PC is left signed out, also when another account was signed in before (D-034).
    2. Sign-out deletes the visitor id with the other six sign-in values; the PC keeps no visitor id while signed out, unlike Android (D-035, follows D-016).
- **S1.4: Bring receive (phone to PC, today's format).** Bring begin/chunk/got/end; size and SHA-256 checks; port of `Backup.readBring` (manifest, `bring/history.json`, `bring/prefs.json`, `files/library/prism.json`, `bring/look.txt`) with zip limits; merge in one transaction. ACs: **F-009 AC-006** (receive side); part of AC-003. Tests: CT on a fixture bundle produced by a Kotlin test with `Backup.writeBring`; link cut mid-way leaves the db unchanged; a corrupted hash is denied with the db unchanged. Depends on S1.1, S1.2.
  - **Ported:** `BringTransfer.receive` and `send` (`BringTransfer.kt:27-133`, constants `:29-35`); the TV's `bringStarting`/`bringProgress`/`bringArrived`/`bringEnded` and `BringingIn` (`Handoff.kt:378-416`); the `Bring` request rules (`HandoffPeer.kt:295-299`, `:374`); `Backup.readBring` and the manifest (`Backup.kt:33-46`, `:227-228`, `:260-270`, `:292-325`); `BringOver` merge side (`BringOver.kt:19-69`, `:80-92`, `:156-298`: `mergeHistory`, `clean`, `mergeSong`, `mergePrefs`, `joinLists`, `decode`); `Song.fromPeer` (`playback/together/Protocol.kt:74-93`); `SongEntity.toSong` and `Song.toEntity` (`data/db/Database.kt:47-85`); `PrismLibrary.mergeFrom`, its file types and limits (`PrismLibrary.kt:19-78`, `:222-264`, `:298-305`). Strings: `strings.xml:4708`, `:4720-4725`.
  - **Scope:** the PC as the receiving TV of today's Bring; the merge into S1.1's tables in one transaction; a Rust caller side (`Request::Bring`) so tests run Rust against Rust (S6.5 reuses it). Not here: the first-sync screen and clearing the finished state after 6 s / 12 s (S1.5); Kotlin's in-memory reloads after a merge (`Backup.kt:214-218`) and the Made for you refresh (`Handoff.kt:406`), which have no PC counterpart yet; applying a Look (open point 3). Sign-out (S1.3) keeps brought data: it is the listener's Prism, not the account's, as on Android (`LibraryRepository.forgetAccount` leaves it).
  - **Decided here (planner):** the bundle is held in memory (at most `MAX_BYTES`), not in a scratch file: nothing is left on disk after a cut, and Kotlin's `bringScratch` failure path (`bring_failed`) has no counterpart. The S1.1 leftover applies: `playlist_songs` and `folder_playlists` are written by delete and reinsert. A tombstoned row (`deleted = 1`) stays removed: the merge never revives it and never writes over it (D-040, owner 2026-12-08), for likes, prefs, playlists, albums, saved playlists and folders, as for plays. A Look code brought later replaces one still waiting. `BringSong.lastPlayed` is not stored: the PC takes it from `plays`.
  - **Interface:**
    - `core/Cargo.toml`: add `zip = { version = "2", default-features = false, features = ["deflate"] }` (read only; the feature name is whatever zip 2.x calls flate2 inflate, nothing else: no aes, bzip2, zstd, time). `flate2` and `crc32fast` are already in `Cargo.lock`. No other crate; `sha2` is there.
    - `lib.rs`: `pub mod bring;` inside `pub mod link { … }`; `pub mod sync { pub mod bundle; pub mod merge; }`.
    - `link::wire`, additions only: `BASE64` becomes `pub` (chunks use the same Kotlin-compatible engine).
    - `link::peer`, additions only (S1.2's and S1.3's tests stay as they are):
      - `reason::BRING_FAILED = "Couldn't finish, try again"`, `BRING_FROM_A_PHONE = "Only a phone can bring its Prism here"`, `BRING_TOO_BIG = "That's too much to bring at once (over 64 MB)"`, `BRING_DIDNT_CHECK_OUT = "What came didn't check out, so nothing was changed"`, `bring_busy(from) = "Already bringing in Prism from {from}"`, `bring_pair_first(them) = "Pair with {them} first, then bring your Prism"`.
      - `Request::Bring { bundle: Vec<u8>, sha256: String }` (Kotlin's `BringSource`: the caller gives the hash; `bring::sha256_hex(&bundle)` makes it). In `request`, as for `SignIn`: `!their_tv` gives `Failed { not_a_tv(them) }`; no kept key gives `Failed { bring_pair_first(them) }` with no `pair_request` sent. After `auth_ok` it calls `bring::send(link, &bundle, &sha256, &them, bring::TRANSFER)`.
      - `PcLocal::with_bring(self, transfer: Duration) -> PcLocal`. Without it `bring` keeps the trait default (`Denied(LATEST)`), so S1.2's test stays. The app passes `bring::TRANSFER`; tests pass a short one.
      - `PcLocal::bring` (with bring on) is `bring::receive(link, Begin { size, sha256, chunks }, self, from, from_tv, transfer)`. `PcLocal` implements `bring::BringLocal`:
        - `starting`: a bring under way (state not `done` and not `failed`) gives `Some(bring_busy(its from))`; else the state becomes `BringIn { from, got: 0, total: size, .. }` and `None`. One lock; Kotlin's `synchronized(_bringIn)`.
        - `progress` sets `got`. `ended(from, ok)` sets `done = ok`, `failed = !ok`, keeping `got`, `total` and `merged`.
        - `arrived(bytes, from)`: `bundle::read_bring(bytes)` failing gives `Some(BRING_FAILED)` (Kotlin's `bringArrived` turns `mergeBrought`'s error into `bring_failed`, `Handoff.kt:402-403`); then `merge::merge(&mut db, &content, clock())`, a `DbError` gives `Some(BRING_FAILED)`; `Ok(m)` stores `merged = Some(m)` and gives `None`. The state lock is not held while merging.
      - `PcLocal::bring_state(&self) -> Option<BringIn>`.
    - `link::bring` (`BringTransfer`):
      - `pub const CHUNK: usize = 256 * 1024`, `MAX_BYTES: i64 = 64 * 1024 * 1024`, `TRANSFER: Duration = 15 min`, `MERGE_WAIT: Duration = 120 s` (the caller's read timeout after `bring_end`, `:79`).
      - `chunks_for(size: i64) -> i64`: `(size + CHUNK - 1) / CHUNK`. Compared with `chunks as i64`, so no overflow.
      - `sha256_hex(bytes: &[u8]) -> String`: lowercase.
      - `#[derive(Debug, Clone, PartialEq, Eq)] pub struct Begin { pub size: i64, pub sha256: String, pub chunks: i32 }`.
      - `#[derive(Debug, Clone, PartialEq, Eq)] pub struct BringIn { pub from: String, pub got: i64, pub total: i64, pub done: bool, pub failed: bool, pub merged: Option<BringMerged> }` (`BringingIn`).
      - `pub trait BringLocal: Send + Sync`, the test hook for the receiver: `starting(&self, from: &str, size: i64) -> Option<String>`, `progress(&self, from: &str, got: i64, total: i64)`, `arrived(&self, bundle: &[u8], from: &str) -> Option<String>`, `ended(&self, from: &str, ok: bool)`.
      - `#[derive(Debug, Clone, PartialEq, Eq)] pub enum Received { Merged, Denied { reason: String }, Ended }`: what `receive` did. `Denied` is exactly what was sent; `Ended` means the link ended with no answer.
      - `receive(link: &mut Link, begin: Begin, local: &dyn BringLocal, from: &str, from_tv: bool, transfer: Duration) -> Received`, step by step (`:91-132`):
        1. `from_tv` gives `Denied(BRING_FROM_A_PHONE)`. `size > MAX_BYTES` gives `Denied(BRING_TOO_BIG)`. `size <= 0`, `chunks as i64 != chunks_for(size)`, or a `sha256` that is not 64 hex characters (either case; no signs) gives `Denied(LATEST)`. `local.starting` `Some(why)` gives `Denied(why)`. In none of these is `ended` called.
        2. `deadline(Some(transfer))`, send `ok`. The per-read timeout stays S1.2's `command`.
        3. For `n` in `0..chunks`: the next message must be `bring_chunk` with that `n`, and `data` must decode with `wire::BASE64`; otherwise `Ended`. A decoded chunk over `CHUNK` bytes, or `got + len > size`, gives `Denied(BRING_TOO_BIG)`. Append to the buffer, update the SHA-256, `progress`, send `bring_got { n }`; a send error gives `Ended`.
        4. The next message must be `bring_end`, else `Ended`.
        5. `got != size`, or the lowercase hex digest not equal in constant time to `sha256` lowercased, gives `Denied(BRING_DIDNT_CHECK_OUT)`.
        6. `arrived(buffer, from)`: `Some(why)` gives `Denied(why)`; `None` sends `ok` and gives `Merged`.
        7. From step 2 on, every exit calls `ended(from, ok)` exactly once (a drop guard, so a panic counts as not ok), `ok` only for `Merged`. The buffer is dropped.
      - `send(link: &mut Link, bundle: &[u8], sha256: &str, them: &str, transfer: Duration) -> CallResult` (`:47-85`). Failures are `Failed { BRING_FAILED }` unless named: `deadline(Some(transfer))`; send `bring_begin { size: bundle.len(), sha256, chunks }`; answer `ok` goes on, `Denied` gives its reason, nothing gives `BRING_FAILED`, anything else `didnt_answer(them)`. Each chunk (Base64, standard, padded) must be answered `bring_got` with its `n`; `Denied` gives its reason; anything else `BRING_FAILED`. Then `bring_end`, `set_timeout(MERGE_WAIT)`: `ok` gives `Done { peer: None }`, `Denied` its reason, else `BRING_FAILED`.
    - `sync::bundle` (`Backup.readBring` and the bundle's types). All types derive `Debug, Clone, PartialEq, Deserialize, Serialize` with `#[serde(rename_all = "camelCase")]`, unknown keys ignored, and Kotlin's defaults as `#[serde(default)]`. A field Kotlin declares without a default is required; JSON `null` in a non-`Option` field is an error, as kotlinx without `coerceInputValues`. Integer types are Kotlin's (`Int` is `i32`, `Long` is `i64`): an out-of-range number is an error.
      - `pub const MANIFEST = "prism-backup.json"`, `HISTORY = "bring/history.json"`, `PREFS = "bring/prefs.json"`, `LIBRARY = "files/library/prism.json"`, `LOOK = "bring/look.txt"`, `FORMAT: i32 = 2`, `UNPACKED_MAX: u64 = 128 * 1024 * 1024`, `LOOK_MAX: usize = 64_000` (UTF-16 units).
      - `Manifest { format: i32 = 1, app: String = "", version_code: i32 = 0, version_name: String = "", created_at: i64 = 0, with_downloads: bool = false, downloads: Vec<LibSong> = [], parts: Option<Vec<String>> = None, bring: bool = false }`.
      - `BringSong { id, title, artist_name: String, artist_id, album_title, album_id: Option<String>, duration_sec: i32 = 0, thumbnail: Option<String>, is_video: bool, liked: bool, liked_at: i64 = 0, last_played: i64 = 0, primary_artist: String = "", artists_json: Option<String> }`.
      - `BringPlay { song_id: String, timestamp: i64, played_ms: i64, source: Option<String> = None, excluded: bool = false }`.
      - `BringGenre { key: String, genre: Option<String>` (required, may be `null`), `fetched_at: i64 }`.
      - `BringHistory { songs: Vec<BringSong> = [], plays: Vec<BringPlay> = [], genres: Vec<BringGenre> = [] }`. Its `serde_json::to_value` equals Kotlin's `BringOver.historyJson` (encodeDefaults): every field written, `null` included.
      - `ArtistRef { name: String, id: Option<String> = None }`, `AlbumRef { title: String, id: Option<String> = None }`.
      - `LibSong` (`Models.Song`): `id`, `title`, `artists = []`, `album = None`, `duration_sec: i32 = 0`, `thumbnail = None`, `is_video`, `explicit`, `is_live`, `is_episode = false`, `podcast_id = None`, `is_upload = false`.
      - `PrismList { id, title, description = "", songs: Vec<LibSong> = [], created_at: i64, updated_at: i64, smart: Option<serde_json::Value> = None }`. `smart` is kept as JSON, not checked against `SmartRules` (Risks).
      - `SavedAlbum { id, title, subtitle, thumbnail = None, playlist_id = None, saved_at: i64 }`, `SavedPlaylist { id, title, subtitle, thumbnail = None, saved_at: i64 }`, `PlaylistFolder { id, name, playlists: Vec<String> = [], created_at: i64 }`.
      - `LibraryFile { lists, albums, playlists, folders }`, each `Vec` defaulting to empty.
      - `pub struct PrefStore { pub name: String, pub values: Vec<(String, String)> }`: one store of `bring/prefs.json`, keys in document order. A key repeated in the JSON keeps its first place and its last value (Kotlin's `LinkedHashMap`; serde_json `preserve_order` does the same). Every value must be a JSON string, else the file is bad.
      - `pub struct BringContent { pub history: BringHistory, pub prefs: Vec<PrefStore>, pub library: Option<String>, pub look: Option<String> }`. `library` stays the raw text, as Kotlin's; `merge` parses it.
      - `#[derive(Debug, Clone, PartialEq, Eq)] pub enum BundleError { NotZip, TooBig, NoManifest, NotABring, TooNew { format: i32 }, BadEntry { name: &'static str } }`, `Display`, `std::error::Error`. No variant holds bundle text.
      - `read_bring(bytes: &[u8]) -> Result<BringContent, BundleError>`. Kotlin returns `null` for every error; the variants exist for tests only, and the phone always gets `BRING_FAILED`:
        - `zip::ZipArchive` over the bytes; failing to open it, or an entry failing to read (truncated, encrypted, bad CRC) is `NotZip`.
        - Entries in archive order. Directories and names other than the five constants are skipped and not counted. Each known entry is read through a running total; past `UNPACKED_MAX` is `TooBig` at once (no entry is inflated beyond the limit + 1 byte).
        - Text is UTF-8, lossy (Java's `toString(UTF_8)` replaces bad bytes too). A later entry of the same name replaces the earlier one.
        - `MANIFEST` not decoding is `BadEntry { name: MANIFEST }`; `HISTORY` or `PREFS` not decoding is `BadEntry` with its name. `LIBRARY` is kept raw. `LOOK` is cut to `LOOK_MAX` UTF-16 units (a pair that would be split is dropped whole).
        - Then: no manifest is `NoManifest`; `app` blank (after trimming) or `!bring` is `NotABring`; `format > FORMAT` is `TooNew { format }`.
        - Missing history is `BringHistory::default()`, missing prefs empty.
    - `sync::merge` (`BringOver.merge` and `PrismLibrary.mergeFrom`):
      - `pub const PREFS_STORES: &[&str] = &["artist_prefs", "song_versions", "lyric_offsets", "best_part_mine", "exclusions", "dislikes"]` (`BringOver.PREFS`). `LIST_KEYS`: `artist_prefs` → `favorites`; `exclusions` → `artists`, `playlists`, `songs`; `dislikes` → `ids`. Limits: `MAX_KEYS = 50_000`, `MAX_KEY = 300`, `MAX_VALUE = 200_000`, `MAX_BROUGHT = 5_000`, `MAX_SONGS = 20_000`. Every length and cut is in UTF-16 units, Kotlin's `length` and `take`; a cut never splits a pair.
      - `#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)] pub struct BringMerged { pub songs: usize, pub likes: usize, pub plays: usize, pub prefs: usize, pub playlists: usize, pub albums: usize }`: what was added, as Kotlin counts it.
      - `#[derive(Debug, Clone, PartialEq, Eq, Serialize)] pub struct SongRow`, the `songs` table's columns in snake_case: `id, title, artist_name, artist_id, album_title, album_id, duration_sec: i32, thumbnail, is_video: bool, primary_artist, artists_json: Option<String>`.
      - `#[derive(Debug, Clone, PartialEq, Eq, Serialize)] pub struct CleanSong { #[serde(flatten)] pub row: SongRow, pub liked: bool, pub liked_at: i64 }`.
      - `pub enum Typed { Bool(bool), Int(i32), Long(i64), Float(f32), Str(String), Set(Vec<String>) }` and `decode(v: &str) -> Option<Typed>` (`BringOver.decode`, tags checked in its order, `ss:` before `s:`): `b:` exactly `true` or `false`; `i:` an `i32`; `l:` an `i64`; `f:` an `f32` after dropping one trailing `f`, `F`, `d` or `D` (Java hex floats refused: Risks); `ss:` a JSON array of strings, kept in order without repeats; `s:` the rest.
      - `artists_of(row: &BringSong) -> Vec<ArtistRef>`: `artists_json` as a JSON array of `ArtistRef` (unknown keys ignored); if it is `None` or does not decode, the legacy rule: `artist_name == "Unknown artist"` with no `artist_id` gives none; else `artist_name` split on `", "`, blanks dropped, the first one taking `artist_id`.
      - `from_peer_thumbnail(t: &str) -> Option<String>`: kept when it starts with `https://`, holds no backslash (`\`), and its host as a WHATWG parser reads it (the `url` crate's `host_str()`), lowercased, ends with `.googleusercontent.com`, `.ggpht.com` or `.ytimg.com`.
      - `clean_song(s: &BringSong) -> Option<CleanSong>` (`clean`): `None` unless `id` matches `^[A-Za-z0-9_-]{11}$`. Then `toSong` (`artists_of`, `album` from `album_title`/`album_id`), `fromPeer` (title cut to 300, artists to the first 10 with names cut to 200, album title cut to 300, `from_peer_thumbnail`), `toEntity`:
        - `artist_name` is the names joined by `", "`, or `"Unknown artist"` when that is blank.
        - `primary_artist` is the first name or `""`; `artist_id` is the first artist's id.
        - `artists_json` is the artists as compact JSON, `id` written only when not null (kotlinx without encodeDefaults): `[{"name":"A","id":"UC1"},{"name":"B"}]`.
        - `duration_sec` is kept when `> 0`, else 0. `liked` is kept; `liked_at` is `max(liked_at, 0)` when liked, else 0.
      - `clean_lib_song(s: &LibSong) -> Option<SongRow>`: `fromPeer` then `toEntity` of a playlist's song, under the same id, cut and thumbnail rules; `None` for an id that does not match.
      - `merge_prefs(name: &str, mine: &[(String, String)], theirs: &[(String, String)]) -> Vec<(String, String)>` (`mergePrefs` and `joinLists`, `:221-265`): `mine` is the store's live rows as typed text. Empty when `name` is not in `PREFS_STORES`. The first `MAX_KEYS` of `theirs`; a key that is blank, over `MAX_KEY`, starts with `local:`, or a value over `MAX_VALUE` or not decoding is skipped. A list key is joined; any other key is taken only when `mine` lacks it. The joins:
         - A joined list value keeps whole entries and is always a valid JSON list: the PC's own entries first in order, then brought ones while the value stays within `MAX_VALUE`; an entry that does not fit is skipped; if the PC's own alone pass the limit, the value stays as it is (S1.4 review, orchestrator rule in reports/S1.4-tests-r4.md).
        - `artist_prefs`: `mine` (an `s:` JSON list of `{id, name, thumbnail, at}`; anything else counts as empty) plus theirs whose `id` is not blank, at most `MAX_KEY`, and new; name cut to 200, thumbnail through `from_peer_thumbnail` (security review). All sorted by `at` descending, stable. Output `s:` + JSON written with every field (`{"id","name","thumbnail","at"}`, `null` included). Nothing new gives no output.
        - `exclusions`: theirs whose `id` is at most `MAX_KEY` and that match no entry of `mine` by `id` (or, for key `artists`, by `name` equal ignoring case, Kotlin's `equals(ignoreCase = true)`: same length and each character equal, or equal after upper-casing, or after lower-casing), distinct by `id`, name cut to 200. Output `s:` + JSON of `mine` then the new ones, `{"id","name","thumbnail"}`.
        - `dislikes`: `mine` must be `ss:` (else empty); theirs filtered to the 11-character id pattern. All already in `mine` gives no output; else `ss:` + JSON of `mine` then the new ones, in order.
        - Output in the order of `theirs`. A value taken unchanged is written as sent (not re-encoded).
      - `same_playlist(a: &str, b: &str) -> bool`: equal after removing one leading `VL` from each.
      - `merge(db: &mut Db, content: &BringContent, now_ms: i64) -> Result<BringMerged, DbError>`: one `IMMEDIATE` transaction, rolled back on any error. Every row written gets `changed_at = now_ms`, `deleted = 0`; a row left as it was keeps its `changed_at`. "Live" means `deleted = 0`. In this order:
        1. Songs: `clean_song` each, distinct by id keeping the first. A new id inserts its `SongRow` (`songs += 1`). An existing row only gets `thumbnail` if it is `NULL`, `primary_artist` if it is blank, `artists_json` if it is `NULL` (`mergeSong`). A `liked` song: no live like inserts or revives `likes(song_id, liked_at)` (`likes += 1`); a live like takes the smaller of the two times that are `> 0` (0 when neither is), and is written only when that changes it.
        2. Plays: only of songs kept in step 1 and with `timestamp > 0`; `played_ms` clamped to `0..=86_400_000`; `source` cut to 80. `INSERT OR IGNORE` on the key (`plays += 1` per row inserted). The same play twice is one play; a tombstoned play stays as it is.
        3. Genres: decoded, not stored (D-037).
        4. Prefs: each `PrefStore` in `PREFS_STORES`; `merge_prefs(name, live rows of that store, values)`; each output pair upserted (`prefs += count`). Other stores (`account`, `connect_handoff`, anything else) are never read or written.
        5. Library, when `content.library` is `Some` and parses as `LibraryFile` (serde_json, strict JSON). Text that does not parse is skipped, with no error and no count, as Kotlin's `0 to 0`:
           - Lists, the first `MAX_BROUGHT`: only ids starting `prism:` and at most 80 long. A live playlist with `updated_at >=` theirs is left. Otherwise the row is written (title cut to 200, description to 2 000, `smart_json` the compact JSON of `smart` or `NULL`), its `playlist_songs` deleted and reinserted from the songs that are not `local:`, pass `clean_lib_song`, distinct by id, first `MAX_SONGS`, positions from 0; each such song's `SongRow` is inserted into `songs` if missing, under step 1's fill rule if present. No live row before gives `playlists += 1`.
           - Albums, the first `MAX_BROUGHT`: id at most 80 and no live `saved_albums` row: inserted (title and subtitle cut to 300, thumbnail through `from_peer_thumbnail`), `albums += 1`.
           - Saved playlists, the first `MAX_BROUGHT`: id at most 120 and no live row with `same_playlist`: inserted with the same cuts. Not counted.
           - Folders, the first `MAX_BROUGHT`, id at most 80. `placed` starts as every `playlist_id` in live folders. `fresh` is the folder's ids at most 120 long with no `same_playlist` in `placed` (checked before adding them; a repeat inside one folder is written once, unlike Kotlin, since `folder_playlists` has one row per list). They join `placed`. An existing live folder gets `fresh` appended after its last position and a new `changed_at` (only when `fresh` is not empty); a new one is inserted with its name cut to 100 and `fresh` as its playlists.
        6. Look: `Some` writes the `prefs` row of D-039.
  - **Fixtures** (`desktop-rust/core/tests/fixtures/sync/bring/`, committed, invented values only), written by **`app/src/test/java/com/prism/music/desktop/BringFixtureTest.kt`** (`@RunWith(RobolectricTestRunner::class)`, as `InnerTubeParityTest`; `BackupPart` reads strings). Run with `./gradlew testDebugUnitTest --tests "*BringFixture*"` from the repo root; it writes through `../desktop-rust/...`. Each file is rewritten only when missing or when its content differs, so runs leave git clean:
    - `bring.zip`: `Backup.writeBring(out, content, "com.prism.music")` of a fixed `BringContent`. "Differs" means `Backup.readBring` of the committed file differs in `historyJson`, `prefsJson`, `library` or `look` (the manifest's `createdAt` and zip times change on every run). The content holds at least:
      - Songs: a liked song with two artists in `artistsJson`, one name holding a comma, a Google image thumbnail and an album; a song with no `artistsJson`, `artistName` `"A, B"` and an `artistId`, an `http://` thumbnail, a 400-character title; a song with 12 artists and a thumbnail on another host; a liked `local:` song; a song whose id is 10 characters; the first song again with another title.
      - Plays: one play twice; a play with `playedMs` 100 000 000, a 100-character source and `excluded`; plays of the `local:` song, of a song not in `songs`, and at `timestamp` 0. One genre.
      - Prefs: `artist_prefs` `favorites` (two artists, one with an `http://` thumbnail) and one more key; `song_versions`, `lyric_offsets` (`i:`), `best_part_mine`; `exclusions` `artists`; `dislikes` `ids` (`ss:` with a valid id and a bad one); a `local:` key; a value `x:1`; a 301-character key; and the stores `account` and `connect_handoff`, which must never land.
      - Library: a `prism:` list with a `local:` song and a repeated song; a smart `prism:` list; a list whose id does not start `prism:`; two albums, one with an `http://` thumbnail; a saved playlist `VLPL…`; a folder holding the first list and `PL…` (the saved one without `VL`). Look: a short code.
    - `bring.content.json`: `{ "history": <historyJson as JSON>, "prefs": <prefsJson as JSON>, "library": <the raw text, a JSON string>, "look": <string or null> }` of `Backup.readBring(bring.zip)`.
    - `songs_clean.json`: `[{ "in": <BringSong JSON>, "out": <object or null> }]` for every song of `bring.zip` plus edge cases (`Unknown artist` with and without `artistId`, an `artistsJson` that does not decode, `durationSec` -5, `HTTPS://` and `https://user@x.ytimg.com:443/` thumbnails). `out` is `{id, title, artist_name, artist_id, album_title, album_id, duration_sec, thumbnail, is_video, primary_artist, artists_json, liked, liked_at}` of Kotlin's `entity().toSong().fromPeer()?.toEntity()` with the like fields of `clean`, built by the test (`clean` is private; the steps are public).
    - `prefs_merge.json`: `[{ "name", "mine": {key: typed text}, "theirs": {key: typed text}, "out": {key: typed text} }]`, `out` from `BringOver.mergePrefs(name, mine decoded by BringOver.decode, theirs)`. Cases: each join with and without something new, a corrupt `mine` list, an `artists` exclusion matching by name in another case, a key already in `mine`, every skip rule, a store not in `PREFS`.
    - Edge zips, written with `ZipOutputStream` and every `ZipEntry.time` fixed so the bytes repeat; the test asserts `Backup.readBring` gives `null` for each except the last: `no-manifest.zip`, `not-a-bring.zip` (`bring: false`), `blank-app.zip`, `newer-format.zip` (`format: 3`), `bad-history.zip` (`{"songs":5}`), `bad-prefs.zip` (a number as a value), `bomb.zip` (one `bring/history.json` entry inflating to 129 MiB), `truncated.zip` (the first half of `bring.zip`), `unknown-entries.zip` (the bundle plus a `files/other.bin` and a directory entry; it reads).
  - **Tests** (CT; files in a fresh temp folder per test, as `db.rs`; "db unchanged" means every `TABLES` table's rows, ordered, equal before and after; link tests use S1.2's `Server::start_at(peer, 0)`, a paired `MemLocal` caller and `PcLocal::with(..).with_bring(..)` on `Db::open_in_memory()` with a fixed clock):
    - `core/tests/bring_bundle.rs`:
      - `read_bring(bring.zip)`: `to_value(history)` equals `bring.content.json` `history`; `prefs` as an object equals `prefs`, in key order; `library` and `look` equal.
      - Edge zips: `no-manifest` `NoManifest`; `not-a-bring` and `blank-app` `NotABring`; `newer-format` `TooNew { format: 3 }`; `bad-history` `BadEntry { name: HISTORY }`; `bad-prefs` `BadEntry { name: PREFS }`; `bomb` `TooBig`; `truncated` and `b"not a zip at all"` `NotZip`; `unknown-entries` `Ok`, equal to `bring.zip`'s content.
      - `songs_clean.json`: `clean_song` of each `in`, through `serde_json::to_value`, equals `out`.
      - `prefs_merge.json`: `merge_prefs` of each case equals `out`, in order.
      - `decode`: `b:TRUE`, `i:2147483648`, `l:x`, `ss:[1]` are `None`; `f:1.5f`, `f:NaN`, `f:1.0E10` decode.
    - `core/tests/bring_merge.rs`:
      - Into an empty db: `BringMerged` equals the counts the fixture gives (tester computes them from the content); one row per expectation of the list above (the bad-id, `local:`, repeated and stray cases absent; cuts and clamps applied; `account` and `connect_handoff` rows absent; `starred_artists` empty).
      - Twice: the second `merge` gives `BringMerged::default()` and the db is unchanged, `changed_at` included.
      - Onto existing rows: a live like with an earlier time keeps it, a later one takes the bundle's; a tombstoned like, pref, playlist, album, saved playlist or folder stays removed and unchanged (D-040); an existing pref key is not overwritten; a playlist with a newer `updated_at` is left, songs and all; a playlist already in a folder stays there; a `VL` saved playlist matches its plain id.
      - Library text that is not JSON: history and prefs still merge, no library row, no error.
      - Rollback: a test trigger `BEFORE INSERT ON playlists BEGIN SELECT RAISE(ABORT, 'x'); END` gives `Err(DbError::Sqlite(_))` and the db unchanged.
    - `core/tests/bring_link.rs` (F-009 AC-006, receive side):
      - Happy path: `request(Bring { bundle: bring.zip, sha256 })` gives `Done { peer: None }`; `bring_state()` is `done` with `merged` equal to `bring_merge.rs`'s counts and `got == total == size`; the db equals a direct `merge` of the same content.
      - A bundle over one chunk (the content padded with plays to more than 2 × `CHUNK`) arrives whole.
      - Corrupted hash: the right bytes with one hex digit of `sha256` changed give `Failed { BRING_DIDNT_CHECK_OUT }`; the db unchanged; state `failed`. An upper-case hash of the right bytes is taken.
      - Cut mid-way, by a scripted phone built on `crypto` and `wire::Link` (as S1.2's transcript test): `bring_begin` for 3 chunks, 1 chunk, then the socket closed. `serve` returns; `ended(ok = false)`; db unchanged; state `failed`. The same with a `bring_chunk` out of turn, one that is not Base64, and no `bring_end` (each `Ended`, db unchanged).
      - Size: a chunk over `CHUNK`, or bytes past `size`, give `Denied(BRING_TOO_BIG)`; fewer bytes than `size` across the announced chunks give `Denied(BRING_DIDNT_CHECK_OUT)`; db unchanged.
      - Begin refused, with `ended` never called and no state change: `size` 0, -1 and `chunks` off by one give `Denied(LATEST)`; `MAX_BYTES + 1` gives `Denied(BRING_TOO_BIG)`; a 63-character and a `+`-signed hash give `Denied(LATEST)`; a caller whose `is_tv()` is true gives `Denied(BRING_FROM_A_PHONE)`.
      - Busy: a phone stalled after its first chunk; a second paired phone gets `Failed { bring_busy(first name) }`. Once the first is cut, a new bring is taken.
      - Deadline: `with_bring(300 ms)` and a phone trickling a chunk one byte per 50 ms is cut within 300 ms + 1 s; db unchanged.
      - Unreadable bundle: a correctly hashed `b"not a zip"` gives `Failed { BRING_FAILED }`, db unchanged.
      - Caller rules: `Bring` to a receiver with `is_tv() == false` gives `Failed { not_a_tv }`; to an unpaired TV `Failed { bring_pair_first }` with no `pair_request` sent.
      - Without `with_bring`, S1.2's `bring_begin` test still gets `Denied(LATEST)`.
  - **Owner run, in this order:** 1. `./gradlew testDebugUnitTest --tests "*BringFixture*"` (commit any changed fixture); 2. `cargo test -p prism_core --test bring_bundle --test bring_merge --test bring_link`.
  - **Risks of this slice:**
    - `zip::ZipArchive` reads the central directory; Java's `ZipInputStream` reads local headers in stream order. A crafted zip whose two lists disagree can read differently. The hash check means only a paired phone's bytes reach the reader.
    - The bundle (64 MB) and its unpacked entries (128 MB) sit in memory at once, as on Android.
    - kotlinx's `isLenient` (manifest and library) takes some non-standard JSON that serde_json refuses; the phone writes standard JSON. `smart` is not checked against `SmartRules`, so a list Android would reject (dropping the whole library) is taken here; the slice that ports smart playlists checks it on read.
    - `f:` values: Java's hex floats are refused. The host rule for thumbnails is hand-written, not `java.net.URI`; `songs_clean.json` pins the cases.
    - Bring never revives a tombstone (D-040); S6.1 settles removals both ways.
  - **Owner settled, 2026-12-08:**
    1. Genres: decoded, not stored; S4.2a adds the table (D-037).
    2. Starred artists stay in `prefs` `artist_prefs` as Android keeps them; `starred_artists` unused until S6.1 (D-038).
    3. The Look code is stored as `prefs` store `looks`, key `brought`, value `s:<code>`, in the merge's transaction; the Looks slice applies it once and deletes the row (D-039).
- **S1.5: UI shell plus the Pair and First sync screens [UI].** `app/src/theme.rs` (port of `ui/theme/Tokens.kt`, `Theme.kt`, `ColorMath.kt` basics, `WindowLayout.kt` breakpoints), rail, title bar, `screens/pair.rs` (code + QR `prism://pair?h&p&n&c&s=1` per `Handoff.pairingLink`; all pair.md states), `screens/first_sync.rs` (first-sync.md states, with the parts today's bundle carries). ACs: F-009 AC-001 (UI). Tests: HR of each state against `mockups/pair-*.png` and `first-sync-*.png`. UI review: `pair.md`, `first-sync.md`, `welcome.md`. Depends on S0.2, S0.6, S1.2 to S1.4.
  - **Ported:** `Theme.kt:40-261` (`PrismViolet`, `AccentSwatches`, `isNeutralSeed`, `hsl`, `neutralScheme`, `schemeFromSeed` with `exact = false`, `inkOn`, `tonalScheme`) and `prismTypography` (`:271-306`); `Spectrum.kt` `InkLevels` (`:139-150`), `contrastRatio`, `readableOn` (`:320-345`) and the `toHsl` they use; `ColorMath.kt` (all but `Readability`); `Tokens.kt` `PrismUi` corners and gaps (`:28-73`, defaults only); `WindowLayout.kt:14-51`. The TV's pairing page flow (`TvLinkPages.kt:30-67`: a code opened with the page and closed with it, the last code kept once paired, the sign-in moving on) and steps (`TvSetup.kt:73-90`); `Handoff.pairingLink` (`Handoff.kt:236-244`) and `Lan.ownAddress` (`HttpServer.kt:46-49`); the QR code's settings (`BlendScreens.kt:127-129`: ECC M, margin 4); `tvWelcomeDue` (`TvRoot.kt:293`) and `setOnboarded(true)` at sign-in (`Handoff.kt:481`); the avatar's initial (`AccountScreens.kt:92-95`).
  - **Scope:** the window shell (title bar, rail, a Home placeholder until S2.11), the theme port, Welcome moved onto it, Pair and First sync with every state below, and the start-up that wires S1.1 to S1.4 together: the data folder, the db, `Accounts`, `PcLocal`, the link server and the mDNS advert. The four leftovers of Other risks assigned here: the accept wait after S1.2's poll, hello names shown as plain text, the account picture fetched over `https:` only, and starting the server and the advert. Not here: light mode (first-run screens are dark in every mockup; Home brings Windows light/dark, S2.11), Settings → Devices and pairing from there (S4.6, S6.7), MEDIUM and COMPACT layouts (the window's minimum keeps it EXPANDED), a start-up error page, a bring arriving after the first run (merged silently, D-010; S6.7 shows status), applying a brought Look (D-039).
  - **Decided here (planner):**
    - Data folder: `%LOCALAPPDATA%\Prism Desktop\`, created at start; `prism.db` and `session.key` (S1.3's `KEY_FILE`) live in it. Not beside the exe: the DPAPI key is per Windows user, and so is this folder.
    - The PC's name is `COMPUTERNAME`, through `text::plain`, cut to 40 characters (the advert's cut, so the phone's list and the challenge agree); blank gives `This PC`.
    - The first-run flag is the `prefs` row store `device`, key `welcomed`, value `b:true`. Store `device` is device-only, like `account` and `connect_handoff`: S6.2's allowlist must never include it. It is set at sign-in (Android's `setOnboarded`) and by **Continue without an account**.
    - Core events reach the UI by polling, every `POLL` = 200 ms, from one thread: `Services::snapshot()`, then `AppHandle::update_if(|s, _| s.observe(&snap, now_ms))`. The UI calls core through the `Port` trait, synchronously. No callbacks are added to `PcLocal`.
    - The first sync screen latches its end states: Done goes to Home after `HOME_AFTER` = 6 s (Kotlin's `bringEnded` 6 s); Dropped stays until the listener acts or a new bring starts. `PcLocal`'s bring state is not cleared (S1.4's "6 s / 12 s" leftover needs no core change: nothing on the PC reads a cleared state).
    - Every S1.5 screen is drawn dark, at the mockups' default settings (seed Prism Violet, contrast 0, not pure black). The window's minimum size is 840 × 600, so the layout is always EXPANDED; the slice that builds MEDIUM lowers it.
    - Back on Pair is Esc (pair.md); the mockup draws no back button, so none is added.
    - The not-found hint uses the mockup's text ("…and Prism is open on it."), the approved PNG's wording; pair.md's line drops "on it".
    - The title bar is Rune's custom title bar, 32 px, in the page colour (system.md); Windows' caption buttons are Rune's, not drawn by the app and not in the Tab order.
  - **Interface:**
    - `core/Cargo.toml`: `tokio` features become `["sync", "rt"]` (a current-thread runtime for the avatar fetch; reqwest already enables `net` and `time`). No new crate.
    - `app/Cargo.toml`: add `prism_core = { path = "../core" }`, `qrcodegen = "1.8"`, `image = { version = "0.25", default-features = false, features = ["jpeg", "png"] }` (already in `Cargo.lock` through Rune). Dev-dependencies: add `rqrr = "0.9"` (decodes the drawn QR in tests). `serde_json` stays.
    - `link::peer`, additions only (S1.2 to S1.4's tests stay as they are):
      - `pub fn pairing_host(own: &[Ipv4Addr]) -> Option<Ipv4Addr>`: the first `192.168/16` address, else the first `10/8`, else the first `172.16/12`, else the first; `None` when empty. (Kotlin takes the first Wi-Fi one; Windows has no Wi-Fi-first order, and Hyper-V and WSL adapters are `172.16/12`.)
      - `pub fn uri_encode(s: &str) -> String`: Android's `Uri.encode(s, null)`: UTF-8 bytes, every byte outside `A-Z a-z 0-9 _ - ! . ~ ' ( ) *` written as `%XX`, upper-case hex.
      - `pub fn pairing_link(host: Ipv4Addr, port: u16, name: &str, code: &str) -> String`: `prism://pair?h={host}&p={port}&n={uri_encode(name)}&c={uri_encode(code)}&s=1` (`signIn = true`, the only mode the PC uses).
      - `Server`: the accept loop no longer polls. The listener stays blocking; after each `accept` the loop checks `stopping` before anything else (a connection taken then is dropped). `halt` sets `stopping`, then wakes the loop by connecting to `127.0.0.1:port`, else `[::1]:port` (each `connect_timeout` 1 s), then joins. If neither wake connects, `halt` returns without joining and the thread ends at the next accept. An accept error still sleeps 100 ms and retries (S1.2). `start`, `start_at`, `port`, `stop` and `Drop` keep their signatures.
    - `account`, additions only (S1.3's tests stay as they are):
      - `#[derive(Debug, Clone, Copy, PartialEq, Eq)] pub struct AvatarLimits { pub max_bytes: usize, pub timeout: Duration, pub https_only: bool }`, `Default` = 1 MiB, 10 s, `true`.
      - `#[derive(Debug, Clone, PartialEq, Eq)] pub enum AvatarError { NotAllowed, Network, Status(u16), TooBig }`, `Display` (the kind only, never the URL) and `std::error::Error`.
      - `pub fn fetch_avatar(url: &str) -> Result<Vec<u8>, AvatarError>` is `fetch_avatar_with(url, sync::merge::from_peer_thumbnail, AvatarLimits::default())`: the picture is fetched only over `https://` and only from Google's image hosts (the S1.4 rule, already tested).
      - `pub fn fetch_avatar_with(url: &str, allow: fn(&str) -> Option<String>, limits: AvatarLimits) -> Result<Vec<u8>, AvatarError>` (test hook): blocking, on its own current-thread runtime. `allow(url)` `None` gives `NotAllowed` with no connection. A fresh `reqwest::Client`: no cookie store, no `Cookie` header, `https_only(limits.https_only)`, `timeout(limits.timeout)`, `Accept: image/jpeg, image/png`, redirects at most 3, each hop passing `allow` (else `NotAllowed`). A non-2xx answer gives `Status`. The body is read chunk by chunk; past `max_bytes` gives `TooBig` at once. Any other failure is `Network`.
    - `app` (crate `prism_desktop`), modules under `app/src/`:
      - `lib.rs`: `pub mod theme; pub mod text; pub mod shell; pub mod avatar; pub mod run; pub mod fixtures; pub mod screens { pub mod welcome; pub mod pair; pub mod first_sync; }`. `OUTFIT` stays. `pub fn view(s: &State, cx: &mut Cx<State>) -> El` dispatches on `s.screen` and wraps it in `shell::window`.
      - `theme` (colours are sRGB-encoded floats, as Compose's; Rune gets linear through `to_rune`):
        - `#[derive(Debug, Clone, Copy, PartialEq)] pub struct Srgb { pub r: f32, pub g: f32, pub b: f32, pub a: f32 }`, with `from_argb(u32)`, `to_argb(self) -> u32` (rounded), `alpha(self, a: f32) -> Srgb`, `to_rune(self) -> rune::Color` (sRGB to linear per channel, alpha kept).
        - `pub const PRISM_VIOLET: u32 = 0xFF7C5CFF;` `pub const ACCENT_SWATCHES: [u32; 12]` (`Theme.kt:42-45`, in order).
        - `pub mod color_math`: `argb`, `alpha`, `red`, `green`, `blue`, `parse_hex(&str) -> Option<u32>`, `to_hex(u32) -> String`, `to_hsv(u32) -> [f32; 3]`, `from_hsv(h, s, v, alpha: u8) -> u32`, `to_hsl(u32) -> [f32; 3]`, `from_hsl(h, s, l, alpha: u8) -> u32`, `luminance(u32) -> f64`, `contrast(u32, u32) -> f64`, `mix(u32, u32, t: f32) -> u32`, each as `ColorMath.kt`.
        - `pub fn hsl(h: f32, s: f32, l: f32) -> Srgb` (`Theme.kt:54`, `ColorUtils.HSLToColor` rounding to 8 bits), `pub fn is_neutral_seed(argb: u32) -> bool`, `pub fn contrast_ratio(a: Srgb, b: Srgb) -> f32`, `pub fn readable_on(color: Srgb, background: Srgb, min_ratio: f32) -> Srgb`.
        - `#[derive(Debug, Clone, Copy, PartialEq)] pub struct Scheme` with every role `tonalScheme` sets, snake_case: `primary, on_primary, primary_container, on_primary_container, inverse_primary, secondary, on_secondary, secondary_container, on_secondary_container, tertiary, on_tertiary, tertiary_container, on_tertiary_container, background, on_background, surface, on_surface, surface_variant, on_surface_variant, surface_tint, inverse_surface, inverse_on_surface, outline, outline_variant, surface_bright, surface_dim, surface_container_lowest, surface_container_low, surface_container, surface_container_high, surface_container_highest` (all `Srgb`). `Scheme::ink2(&self, contrast: usize) -> Srgb`, `ink3`, `hairline`: `on_background` at `InkLevels` alpha (`contrast` clamped to 0..=2).
        - `pub fn scheme_from_seed(seed: u32, dark: bool, pure_black: bool) -> Scheme` (`schemeFromSeed`, `exact = false`, `minRatio = 4.5`), with `neutral_scheme` and `tonal_scheme` private as in Kotlin. `pub fn first_run_scheme() -> Scheme` = `scheme_from_seed(PRISM_VIOLET, true, false)`.
        - `#[derive(Debug, Clone, Copy, PartialEq, Eq)] pub enum TypeRole { DisplayLarge, DisplayMedium, DisplaySmall, HeadlineLarge, HeadlineMedium, HeadlineSmall, TitleLarge, TitleMedium, TitleSmall, BodyLarge, BodyMedium, BodySmall, LabelLarge, LabelMedium, LabelSmall }` and `pub fn type_style(role: TypeRole) -> rune::tok::TextStyle`: size, line height and weight of `prismTypography` (`Theme.kt:284-304`), tracking in px = em × size.
        - `pub mod ui`: `TILE = 16.0`, `CARD = 22.0`, `ART = 14.0`, `SMALL_ART = 10.0`, `PILL = 999.0`, `CARD_WIDTH = 152.0` (`PrismUi` defaults; the Corners and Density settings come with S4.6).
        - `#[derive(Debug, Clone, Copy, PartialEq, Eq)] pub enum WidthClass { Compact, Medium, Expanded }`; `#[derive(Debug, Clone, Copy, PartialEq)] pub struct WindowLayout { pub width: f32, pub height: f32 }` with `width_class()` (600 / 840), `landscape()` (`width > height`), `rail()`, `two_pane_player()` (`landscape && != Compact || == Expanded`), `list_detail()`. No tabletop or hinge.
        - `pub const MIN_WINDOW: (f32, f32) = (840.0, 600.0);`
      - `text`:
        - `pub fn plain(s: &str, max_chars: usize) -> String`, for every text that comes from another device or account (hello names, the account name, the PC name): each Unicode `Cc` character becomes a space; these are removed: U+061C, U+200B to U+200F, U+202A to U+202E, U+2060 to U+2064, U+2066 to U+2069, U+FEFF, U+FFF9 to U+FFFB; runs of whitespace become one space; trimmed; over `max_chars` `char`s it is cut to `max_chars - 1` and `…` is added. The result goes into Rune `text()` only, never into anything that reads markup or links.
        - `pub fn phone_name(raw: &str) -> String` = `plain(raw, 60)`, or `reason::ANOTHER_DEVICE` when that is empty. `pub fn person_name(raw: &str) -> String` = `plain(raw, 80)`.
        - `pub fn initial(name: &str, email: &str) -> Option<char>`: the first `char` of `plain(name)`, else of `plain(email)`, upper-cased (first `char` of `to_uppercase`); `None` when both are blank.
        - `pub fn format_code(code: &str) -> String`: six digits as `"185 557"`; anything else unchanged.
      - `avatar`: `pub const SIDE: u32 = 104;` (2× the 52 px circle). `pub fn decode(bytes: &[u8]) -> Option<(u32, Vec<u8>)>`: JPEG or PNG by content; `None` if either side is over 4096 (checked from the header, before decoding), or on any error; else centre-cropped to a square and scaled to `SIDE`, as RGBA.
      - `shell`:
        - `pub fn window(scheme: &Scheme, page: El) -> El`: the title bar, then `page`, filling the window in `scheme.background`.
        - `pub fn title_bar(scheme: &Scheme) -> El`: key `title-bar`, height 32; the mark (key `title-mark`, 16 px, the S0.2 box-filtered image) and the text `Prism` (key `title-name`) at `ink3`.
        - `#[derive(Debug, Clone, Copy, PartialEq, Eq)] pub enum Dest { Home, Library, Search }`. `pub fn rail(scheme: &Scheme, selected: Dest) -> El`: key `rail`, 88 wide, items with keys `rail-home`, `rail-library`, `rail-search`, labels `Home`, `Library`, `Search`, each a focusable `button` with its icon from `design/icons/`; the selected one has the 56 × 32 pill in `surface_container_high`.
        - `pub fn home_placeholder(scheme: &Scheme, dest: Dest) -> El`: the rail and a page with heading 1 (key `home-heading`) naming `dest`. Pressing a rail item selects it. It is replaced by S2.11.
      - `screens::welcome`: as S0.2, colours and type from `theme`, title bar from `shell`. Its buttons call `Port` (below).
      - `lib.rs` state:
        - `#[derive(Debug, Clone, Copy, PartialEq, Eq)] pub enum Choice { SignIn, WithoutAccount }` stays.
        - `pub trait Port: Send + Sync { fn open_pairing(&self) -> Opened; fn close_pairing(&self); fn mark_welcomed(&self); }`.
        - `#[derive(Debug, Clone, PartialEq, Eq)] pub struct Opened { pub code: String, pub link: Option<String> }`.
        - `#[derive(Debug, Clone, PartialEq)] pub struct Avatar { pub side: u32, pub rgba: Arc<[u8]> }`.
        - `#[derive(Debug, Clone, PartialEq)] pub struct Snapshot { pub pair: PairState, pub code: Option<String>, pub link: Option<String>, pub bring: Option<BringIn>, pub account: Option<AccountInfo>, pub avatar: Option<Avatar> }`; `Snapshot::default()` is `Closed` and all `None`.
        - `#[derive(Debug, Clone, PartialEq)] pub enum Screen { Welcome, Pair(PairView), FirstSync(SyncView), Home(Dest) }`.
        - `pub fn first_screen(welcomed: bool, signed_in: bool) -> Screen`: `Welcome` when `!welcomed && !signed_in` (`tvWelcomeDue`), else `Home(Dest::Home)`.
        - `pub struct State { pub screen: Screen, pub pc_name: String, pub now_ms: u64, pub choice: Option<Choice>, /* private: port, last snapshot */ }`. `State::new(port: Arc<dyn Port>, pc_name: &str, screen: Screen) -> State`. `State::observe(&mut self, snap: &Snapshot, now_ms: u64) -> bool` applies the rules of the screens below and returns whether anything shown changed.
        - Rune's `AppSpec::init` is a `fn() -> State`: `main.rs` builds `Services` first and puts it in a `OnceLock` that `run::init_state` reads.
      - `screens::pair`:
        - `#[derive(Debug, Clone, PartialEq, Eq)] pub enum PairStatus { Waiting, Asking { from: String }, Paired { name: String }, WrongCode, TooManyTries }`.
        - `#[derive(Debug, Clone, PartialEq)] pub struct PairView { pub code: String, pub link: Option<String>, pub status: PairStatus, pub opened_ms: u64, pub asked: bool }`.
        - `pub const NOT_FOUND_AFTER: Duration = 30 s.` `PairView::hint(&self, now_ms: u64) -> bool`: `link.is_none()`, or `status == Waiting && !asked && now_ms - opened_ms >= 30_000`.
        - `pub fn steps(pc_name: &str) -> [String; 4]`: the text set the owner picks (D-041).
        - `pub fn qr_pixels(link: &str, max_px: u32) -> Option<(u32, Vec<u8>)>`: `qrcodegen` byte mode, ECC Medium, no ECC boost, smallest version; a quiet zone of 4 modules; module size `max_px / (size + 8)` whole pixels (at least 1); square RGBA, black on white. `None` if the text does not encode. On screen `max_px` is 288 (the mockup's 360 box less 36 padding each side).
      - `screens::first_sync`:
        - `#[derive(Debug, Clone, Copy, PartialEq, Eq)] pub enum Part { Account, LooksAndSettings, Home, Library, History, Podcasts, Downloads }`, in that order, labels `Your account`, `Looks and settings`, `Home`, `Library and playlists`, `Listening history`, `Podcasts`, `Downloads list`.
        - `pub const SHOWN: &[Part]`: the parts drawn (D-042: `[Account, Library, History]`). `pub const CARRIED: &[Part] = &[Library, History]`: what one bring fills. `pub const GO_HOME_NEEDS: &[Part] = &[Account, LooksAndSettings, Home]` (first-sync.md); **Go to Home** shows when each of them that is in `SHOWN` is done.
        - `#[derive(Debug, Clone, Copy, PartialEq, Eq)] pub enum Mark { Waiting, Bringing, Done, Failed }`; drawn `○` at `ink3`, the spinner, `✓`, `!`.
        - `#[derive(Debug, Clone, Copy, PartialEq, Eq)] pub enum Phase { WaitingForPhone, Bringing, Done { since_ms: u64 }, Dropped, PhoneIsNew }`.
        - `#[derive(Debug, Clone, PartialEq)] pub struct SyncView { pub phone: String, pub account: String, pub initial: Option<char>, pub avatar: Option<Avatar>, pub phase: Phase, /* private: the bring seen on entry */ }`; `SyncView::mark(&self, p: Part) -> Mark`: `Account` is `Done` always; a `CARRIED` part is `Waiting` in `WaitingForPhone`, `Bringing` in `Bringing`, `Done` in `Done` and `PhoneIsNew`, `Failed` in `Dropped`; the others `Waiting`.
        - `pub const HOME_AFTER: Duration = 6 s.`
      - `run` (start-up; not drawn):
        - `pub fn data_dir(local_app_data: Option<&OsStr>) -> Option<PathBuf>`: `<it>\Prism Desktop`; `None` when missing or empty. `pub fn pc_name(computer_name: Option<&OsStr>) -> String` (Decided here). `pub fn mdns_host(pc_name: &str) -> String`: lower-case ASCII letters and digits kept, every other run of characters becomes one `-`, `-` trimmed from both ends, cut to 63; empty gives `prism-pc`.
        - `pub const POLL: Duration = 200 ms.` `pub const DEVICE_STORE: &str = "device";` `pub const WELCOMED: &str = "welcomed";`
        - `#[derive(Debug)] pub enum StartError { Folder(io::Error), Db(DbError) }`, `Display`, `std::error::Error`.
        - `pub struct Services`, `Send + Sync`, `impl Port`:
          - `Services::start(dir: &Path, pc_name: &str) -> Result<Services, StartError>` is `start_with(dir, pc_name, Arc::new(DpapiFile::new(dir.join(KEY_FILE))), system_clock())`.
          - `Services::start_with(dir, pc_name, keys: Arc<dyn KeyStore>, clock: Clock) -> Result<Services, StartError>` (test hook): `create_dir_all(dir)`; `Db::open(dir.join("prism.db"))` into one `Arc<Mutex<Db>>`; `Accounts::with(db, keys, clock, Locale::system())`; `PcLocal::with(db, pc_name, clock, PairingCode::new())?.with_accounts(accounts).with_bring(bring::TRANSFER)`. No server yet.
          - `is_welcomed(&self) -> bool` (the row is `b:true`), `signed_in(&self) -> bool`.
          - `start_link(&self) -> io::Result<u16>`: once; later calls return the same port. `Server::start(Arc::new(Peer::new(pc)))`, then `Advert::new(pc_name, pc.device(), port, &own_ipv4s()).publish(&mdns_host(pc_name))`; an advert error is ignored (the code and the QR still work), the daemon is kept until `stop_link` or drop.
          - `link_port(&self) -> Option<u16>`, `stop_link(&self)`.
          - `snapshot(&self) -> Snapshot`: `pc.pair_state()`, `pc.code()`, `pairing_link(pairing_host(&own_ipv4s())?, port, pc_name, code)` when the server runs and there is a code, `pc.bring_state()`, `accounts.account()` (an error reads as `None`), and the avatar once fetched. When an account with a new `avatar` URL appears, one thread runs `fetch_avatar` then `avatar::decode`; a failure leaves `None` (the initial shows) and is not retried this run.
          - `Port`: `open_pairing` runs `start_link` (a failure leaves `link` `None`), then `pc.open_pairing()`; `close_pairing` is `pc.close_pairing()`; `mark_welcomed` upserts the `device`/`welcomed` row (`changed_at = clock()`), an error ignored.
        - `pub fn init_state() -> State`: `State::new(services, &pc_name, first_screen(is_welcomed, signed_in))`.
        - `main.rs`: `data_dir(env LOCALAPPDATA)`, `Services::start`, then `rune::run` with `min_size: Some(MIN_WINDOW)` and the custom title bar; the poll thread (`POLL`) calls `observe` through `AppHandle::update_if`. A `StartError` or no data folder: the process exits with code 1 before any window (risk below). `start_link` runs at start when `paired_devices()` is not empty (open point 3).
      - `fixtures` (`#[doc(hidden)] pub`, the render and state tests' hook):
        - `pub struct FakePort { pub calls: Mutex<Vec<&'static str>>, pub opened: Opened }`, `impl Port`, recording `"open_pairing"`, `"close_pairing"`, `"mark_welcomed"`.
        - `pub const PC: &str = "LIVING-ROOM-PC"`, `PHONE = "Pixel 9"`, `ACCOUNT = "Alex"`, `CODE = "185557"`, `NEW_CODE = "730214"`, `LINK = "prism://pair?h=192.168.1.20&p=47321&n=LIVING-ROOM-PC&c=185557&s=1"`.
        - `pub const RENDERS: &[&str]`: the render names of the table below, in its order. `pub fn state(name: &str) -> Option<State>`: that state built with a `FakePort` and the values above, `now_ms` fixed; `None` for other names.
    - **Screens, states and render names.** Each render is `app/tests/renders/<name>.{png,tree.json,tab.txt}` (S0.2's `check`), judged against `app/tests/mockups/<name>.png` where one exists (S0.6). All at 1280 × 800, dark, spinners at time 0. Texts are exact; `{pc}`, `{phone}`, `{account}` come from `fixtures`.

      | Render name | Mockup | Shown | Tab order |
      |---|---|---|---|
      | `welcome-default-dark`, `welcome-focus-continue-dark` | yes | S0.2's, on `theme` and `shell` | `sign-in`, `continue` |
      | `pair-waiting-dark` | yes | heading 1 `Sign in with your phone` (key `pair-title`, `DisplayMedium` at weight 300); `steps(pc)` as `pair-step-1` to `pair-step-4`; `185 557` (key `pair-code`, Outfit 600 64/70, tracking 0.08 em); status (key `pair-status`, role `status`) `Waiting for your phone…` in `primary`; QR (key `pair-qr`, image, label `QR code for pairing`) in a 360 white box, radius 28; `Or scan this with your phone's camera` (key `pair-qr-caption`) | none |
      | `pair-phone-pairing-dark` | yes | status: spinner (key `pair-spinner`) and `Your phone is pairing…` | none |
      | `pair-paired-dark` | yes | status `Paired with {phone}. Say yes on your phone to sign this PC in.` | none |
      | `pair-wrong-code-dark` | yes | code `730 214`; status `That code didn't match. A new one is on screen.` in `#FF8A9B` | none |
      | `pair-not-found-30-s-dark` | yes | status `Waiting for your phone…`; hint (key `pair-hint`, `ink2`: text needs 4.5:1, S1.5 UI review) `Not finding your phone? Check it's on the same Wi-Fi and Prism is open on it.` | none |
      | `pair-too-many-tries-dark` | no (judged against `pair-wrong-code-dark.png`) | code unchanged; status `Too many tries. Wait a minute and try again.` in `#FF8A9B` | none |
      | `first-sync-waiting-dark` | no (D-042) | as Bringing, phase `WaitingForPhone`: carried parts `○`; note (key `sync-note`) per D-042; **Go to Home** | `go-home` |
      | `first-sync-bringing-dark` | yes | avatar (key `sync-avatar`, image, label `{account}`, 52 px circle `#1E8E6E` with the initial, or the picture); heading 1 `Bringing your Prism` (key `sync-title`, 30/36 weight 300); `from {phone} · {account}` (key `sync-from`; ` · {account}` left out when blank); one row per `SHOWN` part (key `part-<account|looks|home|library|history|podcasts|downloads>`, name `<label>: <waiting|bringing|done|didn't arrive>`); **Go to Home** (key `go-home`, primary, the default button) and `The rest keeps coming in the background.` | `go-home` |
      | `first-sync-done-dark` | yes | heading `You're all set`; every shown part `✓`; note `Taking you to Home…`; no button | none |
      | `first-sync-dropped-dark` | yes | heading `The connection dropped`; carried parts `!`; note and buttons per D-042 (approved: `The connection to {phone} dropped. Nothing was changed. Prism will try again by itself.`, **Try now** key `try-now` tonal, **Go to Home** text) | `go-home` only (D-042; the mockup still draws Try now, an expected difference for the UI review) |
      | `first-sync-phone-is-new-dark` | yes | heading `Your phone's Prism is new too`; `Nothing to bring yet. You're all set.`; no rows; **Go to Home** primary | `go-home` |
      | `shell-home-dark` | no (rail judged against the left 88 px of `home-default-dark.png`) | title bar, rail with Home selected, heading `Home` | `rail-home`, `rail-library`, `rail-search` |

      - Pair layout: two columns as `.pair` (padding 64 / 120, the right column 380, gap 56). Below 1100 px wide the QR and its caption go under the hint in one column, so nothing leaves the window at 840 × 600.
    - **Rules `observe` and the keys apply:**
      - Welcome: **Sign in with your phone** sets `choice`, calls `open_pairing`, and shows `Pair` with `Waiting`, `opened_ms = now`. **Continue without an account** sets `choice`, calls `mark_welcomed`, and shows `Home(Home)`.
      - Pair: Esc calls `close_pairing` and shows `Welcome`. A snapshot `code` that is `Some` replaces the shown code and `link`; `None` keeps the last (once paired none is in force). `pair` changes, compared with the last snapshot: `Waiting` gives `Waiting`; `Asking { from }` gives `Asking { phone_name(from) }` and `asked = true`; `WrongCode` gives `WrongCode`; `TooManyTries` gives `TooManyTries`; `Paired { name, .. }` gives `Paired { phone_name(name) }`.
      - `SignedIn { account, from }`, new since the last snapshot, while `Welcome` or `Pair` shows: `close_pairing` and `mark_welcomed`, each once; `FirstSync` in `WaitingForPhone` with `phone_name(from)`, `person_name` of the account info's name, `initial(name, email)`, the snapshot's avatar. Shown on `Home`, it changes nothing.
      - First sync: the `bring` held on entry is ignored until it changes. Then: running (not done, not failed) gives `Bringing`, from any phase; `done` with `merged == Some(BringMerged::default())` gives `PhoneIsNew`; any other `done` gives `Done { since_ms: now }`; `failed` gives `Dropped`. `Done` for `HOME_AFTER` (at `now - since_ms >= 6_000`) shows `Home(Home)`. **Go to Home** shows `Home(Home)`; the bring carries on in the core. An avatar arriving later replaces the initial.
  - **Tests:**
    - CI, `core/tests/link_peer.rs` additions:
      - No accept wait: a `Server::start_at(peer, 0)` left idle 250 ms, then a caller's `hello`: the `challenge` is read within 30 ms of the connect, in each of 5 rounds (S1.2's poll gives a 0 to 100 ms wait).
      - `stop` returns within 1 s and the port then refuses connections; S1.2's tests stay green.
      - `pairing_link(192.168.1.20, 47321, "LIVING-ROOM-PC", "185557")` equals `fixtures::LINK`. `uri_encode`: `"Simone's PC · 2"` is `Simone's%20PC%20%C2%B7%202`; `"a&b=c?#/%+"` is `a%26b%3Dc%3F%23%2F%25%2B`; `-_.!~*'()` and letters and digits are kept.
      - `pairing_host`: `[172.17.0.1, 10.0.0.5, 192.168.1.20]` gives 192.168.1.20; `[172.20.1.1, 10.0.0.5]` gives 10.0.0.5; `[172.20.1.1]` gives it; `[]` gives `None`.
    - CI, `core/tests/avatar.rs` (a `std::net::TcpListener` on `127.0.0.1:0`, as `ytm_client.rs`; `fetch_avatar_with(.., |u| Some(u.into()), AvatarLimits { https_only: false, timeout: 2 s, .. })` unless stated):
      - `fetch_avatar` of `http://lh3.googleusercontent.com/a`, `https://evil.example/a`, `data:image/png;base64,AA`, `file:///C:/a.png`, `javascript:x` gives `NotAllowed`, with no connection made (a listener named in the URL sees none).
      - 200 with a small PNG gives its bytes; the request has no `Cookie` header.
      - A chunked body over `max_bytes` gives `TooBig`; 404 gives `Status(404)`; a 302 to a URL `allow` refuses gives `NotAllowed`; four redirects give `Network`; a server that answers nothing gives `Network` within `timeout` + 1 s.
      - No `AvatarError`'s `Display` or `Debug` holds the URL.
    - CI, `app/tests/state.rs` (no GPU; `fixtures` and `FakePort`; snapshots built by hand):
      - Each Welcome button: the screen, `choice` and the `calls` above. Esc on Pair: `Welcome` and `close_pairing`.
      - Pair sequence `Waiting`, `Asking`, `WrongCode` (with `NEW_CODE` and a new link), `TooManyTries`, `Paired`, `SignedIn`: the status at each step; then `FirstSync` `WaitingForPhone` and `calls` ending with `close_pairing`, `mark_welcomed`, once each, however many snapshots repeat `SignedIn`.
      - Hint: false at `opened_ms + 29_999`, true at `+ 30_000`; never after an `Asking`; true at once when `link` is `None` (and `pair-qr` is absent from the tree).
      - Code kept: after `Paired`, a snapshot with `code: None` keeps `185 557`.
      - First sync: a stale finished bring on entry stays `WaitingForPhone`; running gives `Bringing`; done with non-zero `merged` gives `Done`, still shown at `+ 5_999` ms and `Home` at `+ 6_000`; done with `BringMerged::default()` gives `PhoneIsNew` and stays; failed gives `Dropped`; a new running bring then gives `Bringing`. `SignedIn` while `Home` shows changes nothing.
      - `first_screen` for the four flag pairs.
      - `text`: `plain` removes U+202E, U+200B, U+2066 and keeps the letters around them; `"a\n\tb"` is `a b`; 100 characters cut to 60 end with `…`; a name of only bidi marks gives `Another device`; `<b>x</b>` and `[a](http://x)` reach the element tree unchanged. `initial("  alex", "")` is `A`; `initial("", "zoe@x")` is `Z`; `("", "")` is `None`. `format_code`.
      - `run`: `data_dir(Some("C:\\Users\\x\\AppData\\Local"))` ends `Prism Desktop`; `None` and `""` give `None`. `pc_name`: `None` and `"  "` give `This PC`; 50 characters give 40. `mdns_host("Living Room PC!")` is `living-room-pc`; `"ÆØÅ"` gives `prism-pc`.
      - `avatar::decode`: a 3 × 2 PNG and a JPEG give `SIDE` × `SIDE`; garbage gives `None`; a PNG header claiming 10 000 × 10 000 gives `None` without allocating it.
      - Layout at 840 × 600: for `pair-waiting-dark` and `first-sync-bringing-dark`, every element's bounds lie inside the window.
    - CI, `app/tests/run.rs` (a fresh temp folder per test, `MemoryKeys`, a fixed clock; loopback only):
      - `start_with` makes `prism.db` and no other file; twice on one folder works; `is_welcomed` is false, then true after `mark_welcomed` and in a new `Services` on the same folder; the row is store `device`, key `welcomed`, value `b:true`.
      - `start_link` twice gives one port. `open_pairing` gives 6 digits; `link` is `Some` exactly when `own_ipv4s()` is not empty, and then equals `pairing_link(pairing_host(..), port, pc, code)`.
      - End to end without a window: a Rust caller (a test `Local`, as S1.2's `MemLocal`) on `127.0.0.1:port` pairs with the shown code, then sends S1.3's `sign_in.json`, then S1.4's `bring.zip`. A `State` fed `snapshot()` after each step goes `Pair` `Paired`, `FirstSync` `WaitingForPhone`, then `Done`; the account shown is the fixture's.
    - CI, `app/tests/theme.rs`, against `desktop-rust/core/tests/fixtures/parity/theme/theme.json` (below): every `color_math` case equal (hue ± 0.01, others ± 0.0001, ARGB exact); every scheme role within ± 1 per 8-bit channel; `readable_on` within ± 1; `to_rune(Srgb::from_argb(0xFF7C5CFF))` equals S0.2's `ACCENT` within 0.0005; `WindowLayout` at 599, 600, 839, 840 wide.
    - CI, `app/tests/render.rs` (S0.2's harness): `check(name, ..)` for every `fixtures::RENDERS` name; the Tab orders of the table; Enter on `first-sync-bringing-dark` shows `Home`; the drawn QR region of `pair-waiting-dark`, decoded with `rqrr`, equals `fixtures::LINK`, and so does a link whose name is 40 characters with a `·`. S0.2's Welcome tests change only where the screen now moves on (`each_button_makes_its_choice` uses two fresh states). A render without an approved copy fails until the owner approves it (S0.2's rule); the Welcome renders are re-approved because the title bar changed.
    - Kotlin, `app/src/test/java/com/prism/music/desktop/ThemeParityTest.kt` (`@RunWith(RobolectricTestRunner::class)`; `ColorUtils` needs it), writing `theme.json` only when its content differs (as `BringFixtureTest`): `color_math` (for the 12 swatches, `#000000`, `#FFFFFF`, `#808080`: `toHsl`, `toHsv`, `toHex`; `fromHsl`/`fromHsv` for 20 fixed triples; `contrast` for 10 pairs; `parseHex` of `#38F`, `3a86ff`, `#803A86FF`, `#12`, `zz`), `schemes` (each swatch × dark / light × not pure black, plus each swatch dark pure black: every role as `#AARRGGBB` of `schemeFromSeed(seed, dark, pureBlack)`), `readable_on` (10 colour / background pairs at 4.5 and 3.0). Run: `./gradlew testDebugUnitTest --tests "*ThemeParity*"`.
  - **Owner run, in this order:** 1. `./gradlew testDebugUnitTest --tests "*ThemeParity*"` (commit `theme.json` if it changed); 2. `cargo test -p prism-desktop`, then open the compare page and approve the renders (`UPDATE_RENDERS=1 cargo test -p prism-desktop`); 3. CP1 on the real phone: `cargo run -p prism-desktop`, allow Windows' firewall question on a private network, pair once by typing the code and once by scanning the QR, sign in, say yes to the bring.
  - **Risks of this slice:**
    - Windows Defender Firewall asks the first time the server and mDNS listen. Refused, or allowed on public networks only, the phone never connects: the 30 s hint is all the listener sees.
    - `pairing_host` guesses the Wi-Fi adapter by address range; a PC on a `172.16/12` home network next to a Hyper-V switch may put the wrong address in the QR. The typed code still works (the phone finds the PC by mDNS). The advert's `a=` list is read once at start; a network change needs a restart until S6.7.
    - Start-up failures (no `LOCALAPPDATA`, a db `TooNew`, a folder that can't be made) exit with no window and no message. A start-up error page needs a design.
    - The blocking accept is woken by a loopback connection; if that connect fails, `stop` returns with the accept thread still holding the port until the next connection or process exit.
    - Theme functions land in `app/src/theme.rs`. S2.4 plans `schemeFromSeed`, `tonalScheme`, `neutralScheme`, `readableOn` in `core/src/palette.rs`: S2.4 must move them there and re-export rather than port them twice.
    - The poll adds up to 200 ms between a phone's action and the screen; `observe` runs every 200 ms even when idle (cheap: three mutex reads and no redraw unless something changed).
    - `FirstSync` takes `merged == BringMerged::default()` as "the phone's Prism is new"; a phone whose every item the PC already holds reads the same, which on a first run cannot happen (the db is new).
    - `text::plain` strips the known bidi and invisible characters only; a name can still use look-alike letters (it is the paired phone's own name).
    - Store `device` joins `account` and `connect_handoff` as device-only `prefs` stores; S6.2's allowlist must leave all three out.
  - **Owner settled, 2026-12-08** (each recommendation taken):
    1. Pair steps use the words today's phone shows; the approved wording returns in M6 (D-041).
    2. First sync: 3 rows, no counts, the waiting state, Dropped with Go to Home only; the full design returns in M6 (D-042).
    3. The server and advert start the first time Pair opens, then at every start once a phone is paired (D-043).

### M2: Listen (J-02 player part, J-03)
- **S2.1: Stream and engine.** yt-dlp runner (fixed args, id validated, headers handed to mpv, URL cache with expiry, pre-resolve the next song); engine on tokio; `Audio` trait plus fake. ACs: **F-005 AC-001**. Tests: CT plays a recorded stream from a local HTTP server; a timed headless run under 3 s with the fake resolver; the UI tick is never blocked during a 5 s fake resolve. Depends on S0.3.
  - **Built and reviewed (2026-12-25):** `stream.rs` (`Resolver`: the visionOS request, yt-dlp behind it with a 45 s limit, bounded output and no `PYTHON*` variables, links kept until 10 minutes before they expire), `player/engine.rs` (`Engine`, `Audio`, `MpvAudio`), tests `stream.rs` and `engine.rs`, and `timing.rs` on the real engine.
  - **Time to sound** (this PC, YouTube itself, muted): 0.22 to 0.57 s for five songs, 0.06 s with the link already kept. By yt-dlp: 11.1 s, and one song of two refused with a bot check.
  - **Differs from the plan:** yt-dlp's request headers are not handed to mpv: googlevideo served its links without them (206, two songs of two). The quality is always High until S4.6 brings the setting.
  - **Left for later slices:** no screen plays anything yet (S2.5, S2.7); a failed link is dropped, and asked for again only when the song is played again (S2.3); age-restricted and Premium-only songs, which Android asks for with the account, have only yt-dlp signed out.
- **S2.2: Queue and radio.** Port of Android's queue rules (`playback/` queue code; `HandoffSnapshot.cleaned` shows the shuffle-order semantics), repeat one/all, play next, reorder, remove; radio from the watch playlist: port `YouTubeMusic.next` (`:894-946`, with the second request for `reloadContinuationData`) and `Parser.panelVideo` (`:335-348`). Interface: `read::next(&Value) -> NextPage { songs, next, lyrics_id, related_id, counterparts }`, `Music::next(video_id, playlist_id, params, continuation)`. ACs: **F-005 AC-004, AC-005**. Tests: CT unit tests; the recorded `watch_playlist` (ignored); committed parity `next_radio`, `next_reload`. Depends on S2.1, S0.4.
  - **Built and reviewed (2026-12-25):** `player/queue.rs` (`Queue`: Android's rules at Android's default settings), `ytm::read::next` and `InnerTube::next`, and the queue and radio inside `player/engine.rs` (`Engine::edit(|q| ...)`, `Engine::previous`, the `Radio` trait), so the music goes on when the window doesn't draw. Tests: `queue.rs`, `engine.rs`, the parity set `next_radio` and `next_reload` written by Android's own code, the recorded radio (by hand), and one song into its radio on YouTube itself (by hand).
  - **Differs from the plan:** no `music.rs`, as `next` is one method on the client; `counterparts` holds the other half's song, not only its id.
  - **Differs from Android:** a radio that didn't answer is asked once more when the queue ends, and its songs then play; Android would stop. Rows are named by a key, not by their place. The queue is given its autoplay switch, but it isn't kept between starts until Settings (S4.6).
  - **Left for later slices:** the queue is not saved between starts; Undo after a removal and the edits of several rows (S2.5); a long list's later pages (S2.8, S2.9); disliked songs passed over (S2.10); songs heard in the last 4 hours kept out of the radio, and the listener's own music mixed in (they need the play history); the settings that change the rules (S4.6); Smart Shuffle and "No repeats this session" are in no slice.
- **S2.3: Stream retry.** Port of 1.8.7 retry from `PlaybackService.kt` (same position, re-resolve on an expired URL, wait while offline, never skip). ACs: **F-005 AC-009**. Tests: CT local server that cuts the stream at 30 %; offline flag. Depends on S2.1.
  - **Built and reviewed (2026-12-25):** `player/retry.rs` (Android's `NetworkRetry`: 0.5, 2 and 5 s, ten waits without a network, all tries back after 30 s of playing), `net.rs` (Windows' own word on the network), `Phase::Reconnecting` and `Phase::Waiting` with the place it plays on from. mpv calls a lost connection an end, so a sound that ends 2 s or more before the song's end counts as cut. Tests: `f005_ac009_*`, one with mpv and a server that stops at 30 %.
  - **Found on YouTube itself:** about one new anonymous visitor id in four gets links that are refused (403) past the first 512 KB, and every later link of that id too. After a refusal the next link has a new visitor id, and the last try asks yt-dlp first. By hand, 36 songs of 36 went on into their radio, 8 of them after a refusal; before, such a song stopped.
  - **Differs from Android:** out of tries, the song stays, and Play tries again from its place; Android skips it.
  - **Left:** a network that is there but has no internet counts as online, as on Android, so it ends in the error after the three tries; while mpv itself reconnects the state still says Playing; not tried by unplugging a real network.
  - **Review of S2.1 to S2.3 (2026-12-25), one for bugs and one for security, by two agents that did not build it.** Fixed, each with a test: a Next pressed as a song ends skipped two songs (`Engine::next`, which the player's button must use, not `edit(Queue::next)`), as did an end that mpv told late; a stream cut before its length was known skipped the song; one failed lookup while reconnecting gave up; a refusal in the middle of a song passed for a cut; Radio on a failed song did nothing; a seek was lost while loading, after the end and after a failure; a file shorter than it says stopped the queue. For security: a link could name another server than the one checked, and a stream that is a playlist could make mpv open a Windows share or a server on the local network; what a stream names is now opened over HTTPS only.
  - **Known and left (low):** mpv still follows a server's redirect, also to the local network; a program that yt-dlp started (its QuickJS) can outlive it until it finishes, for which a Windows job object is the fix; a new song on a network that is there but silent fails after yt-dlp's own limit, and Play tries again.
- **S2.4: Palette and colour scheme.** `core/src/palette.rs` (androidx Palette port), `schemeFromSeed`, `tonalScheme`, `neutralScheme`, `readableOn`. ACs: **F-005 AC-002** (logic). Tests: CT parity with the Kotlin output for 12 fixture covers (±1 per channel). Depends on S0.1.
  - **Built (2026-12-25), not reviewed yet:** `core/src/palette.rs` has the theme's colours, moved from `app/src/theme.rs`, which passes them on (`Srgb::to_rune` is the trait `ToRune` there, as only the app knows Rune). `core/src/palette/cover.rs` takes a cover's colours: `Palette::of` (androidx Palette 1.0.0 at its defaults), `accent` (`pickSwatch`: Vibrant, Muted or Dominant, and "Always colorful"), `mesh` and `blurred` for the player's background.
  - **Tests:** `PaletteParityTest.kt` draws 12 covers and writes what Android takes from them; `core/tests/palette.rs` compares. Swatches, their pixel counts and picks are equal; accents, meshes and blurred covers are within 1 a channel. No real cover is in the repository, so real ones are first compared by eye in S2.5.
  - **Left for S2.5:** the cover made small as Android asks for it (160 px for the accent, 120 for the mesh, 128 for the blur), off the UI's thread and kept; the shade over the mesh (`drawDeepening`) and its blur; one accent for an album's songs. "Your background" needs Appearance (S4.6). Android's Cover gradient and One color backgrounds are in no slice.
- **S2.5: Player and mini player [UI].** `screens/player.rs` (two panes; mesh/blur/your background; layouts Standard/Cover/Lyrics; `PlayerPrefs` options; Up next pane; keyboard; loading and reconnecting states; deferred buttons hidden), mini player 78 px. ACs: **F-005 AC-002** (render), **AC-003**. Tests: HR per option against `mockups/player-*.png`. UI review: `player.md` plus the mini player rule in `system.md`; deeper focus check on the shortcut map in player.md, and focus while media keys act from another app. Depends on S2.1 to S2.4.
  - **Built:** the player over the whole window (cover, controls, Up next), the 78 px mini player, the keyboard map of `player.md`, covers fetched off the UI's thread and kept (64 MB), mesh and blurred backgrounds, and Android's stored options by their own keys (`PlayerPrefs`). Up next plays, removes with Undo (8 s, also Ctrl+Z) and moves songs by mouse and keyboard. Tried in the real app with a real song and its radio.
  - **Icons:** Prism's icons did not draw in the desktop app before this slice (Rune reads no `<style>`), not even in the approved Home render, whose 0.5% allowance hid it. The render tests now check that every visible icon draws.
  - **Differs from the design:** Like, More, Immersive and Video are hidden until their slices. Quiet text is brighter than the mockup, and a blurred cover is shaded as much as white text needs, both for 4.5:1. The focus ring is white on the cover's colours. On the PC the Cover layout is a big cover beside the controls, where Android's wide window always uses Standard.
  - **Left for later slices:** lyrics (S3.4), so the player opens on Up next; "Your background" (S4.6, the mesh until then); long titles are cut, not scrolled (`player_title_scroll`); `artwork_change` Instant and Slow; the mini player is opaque, not glass, until Home has something behind it; moving songs without dragging or the keyboard, and edits of several rows, wait for the menus; video covers keep their black bars.
  - **For the owner:** shuffle and repeat show only with Android's `player_shuffle_repeat`, which is off by default, so there is no button for them yet. `system.md` takes the accent from the playing cover by default, Android does not; the app follows Android.
  - **Tests:** `app/tests/player.rs`, `app/tests/covers.rs`, nine renders, and `CoverParityTest.kt` for the covers' addresses.
- **S2.6: Windows media keys and overlay.** SMTC via the `windows` crate using the HWND from Rune. ACs: **F-005 AC-008**. Tests: CT on the state mapping; the owner checks on Windows. Depends on S2.1, S0.2.
  - **Built:** `app/src/media.rs`, a port of upstream's `MediaSessionSync.kt`, `WindowsMedia.kt` and `Smtc.kt`: play, pause, stop, next, previous and seeking from Windows, whichever app has focus; the overlay shows title, artist, album, cover and position. Windows downloads the cover by itself, so only addresses on YouTube's picture hosts are given to it. The window comes from Rune's `on_window`; `windows` is the version Rune already builds.
  - **Tests:** `app/tests/media.rs`, with upstream's cases. Tried in the real app through Windows' media session manager: every control, two toggles 60 ms apart, and the session gone after closing.
  - **AC-008:** the owner confirmed the media keys and the overlay on 2026-12-30. The app has no Windows app identity yet (it shows as `prism-desktop.exe`), so the overlay may not show Prism's name and icon.
- **S2.7a: Search ranking (core).** Port `SearchRank.kt` (486 lines, with the video-card rules of I320), `SearchAccount.kt`, and `searchTop`, `searchAsked` and `searchSuggestionsWithItems` (`YouTubeMusic.kt:507-595`). Interface: `Music::{search(query, filter, continuation) -> Page<BrowseItem>, search_top(query, &Taste) -> TopSearch, suggestions(query)}`, `search_rank::{rank, Taste}`. ACs: groundwork for F-004 AC-001. Tests: CT parity with cases a Kotlin test exports from `SearchRankTest` into `fixtures/parity/ytm/search_rank.json`; the recorded `search_*` (ignored). Depends on S0.4.
  - **Built (2026-12-30):** `ytm/search_rank.rs` and `ytm/music.rs`. `search_top` sends six requests at once, without the account; an empty song, video or top search is asked again with it. Unlike Android, a search that finds nothing is an empty result, not an error.
  - **Tests:** 600 rankings and 300 scores equal Android's, on made-up results that `InnerTubeParityTest` writes; `SearchAccount.kt` is pinned in `sources.json`. The real YouTube Music, signed out, gave the right top result for six searches, in about half a second each. That run came before the I320 rules went in, which the parity cases cover; later the same day Google refused every signed-out request from this network (403, its "Sorry..." page), so it was run again with S2.7: the same six right answers, before the refusals came back.
  - **Left for later slices:** the album looked up for a title track (S2.8a); live streams, which don't play on the PC; `Taste` from the local history (S2.7). A refused search took up to 20 seconds to fail: S2.7 must show that it is waiting, and a clear error with Try again.
- **S2.7: Search [UI].** Suggestions, recent searches (local), filters, grouped results; video results do nothing; built on S2.7a, `Taste` from the local history. ACs: **F-004 AC-001**. Tests: CT with recorded responses; HR against `mockups/search-*.png`. UI review: `search.md`. Depends on S2.7a, S1.5.
  - **Built (2026-12-30):** `core/src/search.rs`, a worker that asks YouTube Music and keeps the recent searches and what was opened on this PC only; `core/src/taste.rs`, a port of Android's `searchTaste`; `app/src/search.rs` and `app/src/screens/search.rs`, the page. Suggestions with ↑, ↓ and Enter, the six chips, a top result beside the songs, a row per kind, more songs as the list is scrolled, Ctrl+K from anywhere. A search waits 25 seconds at most, with the spinner and placeholders, then says why it didn't load, with Try again. Explicit songs stay hidden and nothing is kept while history is paused, as on the phone.
  - **Differs from Android:** results are asked for on Enter, not while typing, since each search is six requests; "Search for ..." shows only when there is nothing to suggest.
  - **Tests:** `core/tests/search.rs` against a YouTube Music on this PC, `app/tests/search.rs`, seven renders (approved by the owner on 2026-12-30), and `TasteParityTest.kt`, which runs Android's own code on the same plays. In the real app: suggestions, waiting, the refusal and Try again against YouTube; grouped results and a chip against recorded answers, because YouTube Music refused the app's searches (403) that day. A plain search from a test was refused as well, so it is this network, not the page.
  - **Left for later slices:** albums, artists and playlists have no page yet (S2.8): picked from the suggestions or the landing page their name is searched for, among the results they do nothing; podcasts (S5); "In your library", lyrics and on-phone matches; moods, Explore and Arrange; the settings for sections and chips (S4.6); the library's artists in the taste (S2.9). Videos do nothing. A search with results from YouTube itself was seen in the app on 2026-12-30, signed out.
- **S2.8a: Page readers (core).** Port `album` (`YouTubeMusic.kt:629-705`, with `pairAlbumTracks` `:384-401`), `parsePlaylistHeader` (`:65-108`), `playlist`, `playlistPage` and `playlistAll` (`:756-836`, keeping the seen-token stop), `artist` (`:852-890`), and `Parser.shelves`, `parseItem`, `mood`, `episode`, `startsRadios` (`Parser.kt:129-143`, `:212-236`, `:351-411`). Interface: models `CollectionPage`, `ArtistPage`, `Shelf`, `MoodItem`, `Episode` (`Models.kt:110-300`); `Music::{album, playlist, playlist_all(id, limit) -> (CollectionPage, bool /*complete*/), artist}`; `parser::shelves(&Value) -> Vec<Shelf>`. ACs: groundwork for F-004 AC-002. Tests: CT parity with committed synthetic pages; the recorded `album`, `artist`, `playlist` (ignored). Also the album that `searchTop` looks up for a title track (`namesItsAlbum` and `withAlbumOnTop` in `SearchRank.kt`), left out of S2.7a. Depends on S0.4.
  - **Built (2026-12-30):** the pages in `ytm/read.rs` and `ytm/music.rs`, the shelves, episodes and moods in `ytm/parser.rs`, and the album of a title track in a search. Also from today's Kotlin: mixes and temporary queues, whose page comes empty, are read through `next`; `playlist_page` gives a long playlist's next songs; `artist_id_by_name` finds an artist that a song names without a link.
  - **Differs from Android:** a mix that doesn't load is an error, not an empty page, and `playlist_all` says that a radio, or a queue cut short, is not whole. An album page that lists music videos gets its songs back from its own playlist as on Android, but where the two differ in length only by the same title (`pickSongForVideo` is part of the songs for videos, left out).
  - **Tests:** `core/tests/ytm_pages.rs`: Android's own code reads the same made-up pages, signed in and signed out (`InnerTubeParityTest.kt` writes `pages.expected.json`). The recorded `album`, `artist` and `playlist` give what Android gives, and the real YouTube Music gave an album, its artist and a whole playlist.
  - **Left for later slices:** the stars on an album's most played tracks (`popularTracks`, S2.8; `track_plays` is there); the pages of uploaded albums and artists; removing or moving one of two copies of a song in a playlist (`ownedPlaylistWhole`, S2.10a).
- **S2.8: Album, artist and playlist pages [UI].** Android's parts and order; play, shuffle, radio, add to playlist, pin to Home (written to the Home layout table), save/follow; a non-blocking load with an error and Try again. ACs: **F-004 AC-002, AC-003, AC-004**. Tests: HR against `mockups/{album,artist,playlist}-*.png` (element-tree order as listed from Android's screens); scripted input; CT with a delayed and a failing fake response while the UI tick stays alive. UI review: `album.md`, `artist.md`, `playlist.md`. Depends on S2.2, S2.7, S2.8a.
  - **Built (2026-12-30):** `core/src/pages.rs`, a worker that loads the pages, the rest of a long playlist and the radios; `core/src/library.rs`, what is saved, followed, pinned and in Prism's own playlists, in the database as Android writes it; `core/src/about.rs`, the About text and its credit; `app/src/pages.rs` and `app/src/screens/pages.rs`, the pages. They open over each other from Search and from links on them; back by the button, Escape, Alt+Left and the mouse's Back, to the same place and focus. A song's menu and the page's: play next, add to queue, radio, add to playlist (or a new one), go to artist or album, pin to Home. A menu opens by its button, a right-click, the Menu key or Shift+F10. The songs that come later of a long playlist join the queue that plays it.
  - **Differs from Android and the design:** an album or playlist has no copy for when there is no network; an artist's page does, as the design has it. Saving and following stay on this PC until S2.10a. A playlist of Prism's says how many songs it has, not "synced with your phone", until M6. The pages that didn't load keep the back button. On an album the playing song has the cover's colour. An artist's pin is in the ⋯ menu. Play on an artist's page starts at once and the rest of the top songs join, where Android waits up to 3 seconds for them. While a playlist's songs are still coming, the page's own play next, add to queue and add to playlist wait for them.
  - **Tests:** `core/tests/library.rs`, `core/tests/pages.rs`, `core/tests/queue.rs`, `app/tests/pages.rs`, ten renders (approved by the owner on 2026-12-30), and `InnerTubeParityTest.kt`, which checks the most played tracks, the newest-first order and the credit against Android's own code. The order of an artist's rows (`ArtistSections`) and More from (`MoreBy`) are private in Kotlin, so they have tests by hand, not a parity fixture. In the real app with YouTube Music, signed out: an artist, an album and two playlists, a radio, a pin, a save and a new playlist (read back from the database); without a network, the error and the artist as last seen.
  - **Left for later slices:** opening your own playlists (S2.9, their page is built), with Add songs on one that has songs already; the full list behind an artist's Albums, Singles and other rows, which needs a page of its own (S2.9); the "Latest release" card; Edit, moving and removing songs, and Like (S2.10); saving to the account (S2.10a); podcasts (S5); music videos, genres, downloads, your own covers, a sort order that is kept, and the rest of Android's artist menu.
- **S2.9: Library (read) [UI].** Tabs, list/grid, columns, folders, pins, starred artists, account and Prism items; deferred tiles hidden. Adds `Music::{library_playlists, library_albums, library_artists, liked_songs(limit) -> LikedRead { songs, complete }, history, uploaded_songs_page(token)}` with the paging loops of `YouTubeMusic.kt:1174-1224` (20 pages at most); when `complete` is false the library is not taken as everything. ACs: **F-003 AC-002, AC-004**. Tests: CT with recorded responses; HR per option against `mockups/library-*.png`. UI review: `library.md`. Depends on S0.4, S1.3, S1.4.
  - **Built (2026-12-30):** `core/src/my_library.rs`, the listener's library as Library shows it (tabs, folders, pins, order, options), in the database as Android writes it; the account's playlists, albums, artists, likes, history and uploads in `ytm/music.rs`, asked for as the account only; `app/src/library.rs` and `app/src/screens/library.rs`, the page. Playlists, Songs, Albums, Artists and History; covers or a list; New playlist and Open a link; a tile's menu (play, shuffle, play next, add to queue, pin, folder, hide); the listener's own order by dragging or Alt with an arrow; a page for a folder, for the uploads and for the whole of an artist's row (See all). Add songs is on a playlist of Prism's that has songs. Sign in opens pairing, which has a way back when it was asked for here. The account's library also counts in Search's own taste. A song and its video, both liked, show once (`core/src/liked_merge.rs`, `LikedMerge.kt`).
  - **Differs from Android and the design:** the number of columns is the PC's own setting (`library_columns_pc`: as many as fit, 3, 4, 5, 6 or 8), because the phone's two to four don't fit a window. An account's list that didn't load keeps what was read last and says so under it. The account's own history is asked for only when it is looked at. A folder is made by moving a playlist to a new one; there is no way to make an empty one. As on Android, a list whose later pages fail is taken as far as it came.
  - **Tests:** `core/tests/my_library.rs`, `app/tests/library.rs`, seventeen renders (approved by the owner on 2026-12-30), and `InnerTubeParityTest.kt`, whose library, history and uploads the Rust readers read the same. In the real app with YouTube Music, signed out: a new playlist, a playlist from a link, saving it, playing it from its tile, a folder made and taken apart, the list, an artist's albums, and pairing opened and left; the playlist was there after a restart. Not tried with a signed-in account.
  - **Left for later slices:** photos of the artists known only from liked songs (`loadArtistThumbs`), the pairs of a song and its video that only YouTube knows, a search field in Library, "Recently added" for albums, the filter by kind of album, the first tab to show (S4.6), smart playlists, renaming a folder, and the pages of uploaded albums and artists. The newest 1,000 plays of History are shown.
  - **History recording (from S0.4, owner 2026-12-07):** the owner's history response was refused by the recorder's secret guard (a cookie value or a data sync id part in the body; nothing saved). The recorder names what matched by cookie name or "datasync part", never the value; a non-auth cookie (e.g. PREF) may be left out of the guard on the owner's yes; then the owner records history and `s0_4_history` runs locally.
- **S2.10a: Account writes (core).** Port `PlaylistEdits.kt` and `YouTubeMusic.kt:1387-1645`: like, dislike, add (chunks), remove (slot and video id), move, create, edit, delete, save or unsave, subscribe; video ids filtered through `videoIdsFor` (`:109`). Interface: `req::{like, dislike, add_songs, create_playlist, edit_playlist, remove_from_playlist, move_item, delete_playlist, set_saved, subscribe}` as pure builders, plus the matching `Music::` calls returning `PlaylistAdd { added, already_there, refused }` and `Option<String>` for create. ACs: groundwork for F-003 AC-005. Tests: CT body equality with `fixtures/parity/ytm/writes.json`, written by a Kotlin test from `FakeYouTube.sent`. Write answers are not recorded (recording would change the owner's account). Depends on S0.4.
  - **Built (2026-12-30):** `core/src/ytm/req.rs`, the ten builders; `core/src/ytm/playlist_edits.rs` (`PlaylistEdits.kt`), what an answer to an edit says; in `core/src/ytm/music.rs` `like`, `dislike`, `add_to_playlist`, `remove_from_playlist`, `remove_all_from_playlist`, `move_playlist_item`, `create_playlist`, `edit_playlist`, `delete_playlist`, `set_saved`, `subscribe`, and `owned_playlist` (`ownedPlaylistWhole`), which gives each copy of a song its own slot. The Kotlin is now at `YouTubeMusic.kt:1676-1941`, `videoIdsFor` at `:125`. Nothing on screen calls them yet. `PlaylistAdd` also has Android's `unsure`: the songs YouTube never said no to, worth another try. Songs go in and out 50 to a request.
  - **Differs from Android:** signed out nothing is sent (`YtError::NotSignedIn`). A change to a playlist that YouTube refuses in its answer is an error (`YtError::Refused`, with its message); Android looks only when adding. Ids that aren't YouTube's are left out of an add and count as refused, and are not liked. A playlist that can't be read to its end never says that a song isn't in it. A write that is refused, sent again and then cut off is `Network`, as it may have gone in.
  - **Tests:** `core/tests/ytm_writes.rs`, against `fixtures/parity/ytm/writes.json` (`InnerTubeParityTest.s210aWritesTheWrites`: 19 requests, 12 answers, an owned playlist with a song in it three times) and a server on this PC with made-up answers: refusals, a batch asked again song by song, a connection dropped midway, answers that don't say, slots out of date, signed out, no network. Never tried on a real account.
  - **Left for later slices:** the UI, the pages' saving and following, and what Library shows after a change (S2.10).
  - **Settled in S2.10 (2026-12-30):** (1) a request refused with a 400 is sent again without the visitor id and the language, but always as the same brand account, so nothing is ever read or changed as the main account; (2) a slot that is out of date is no longer swapped for another copy's: when the copy asked for is gone, nothing is taken out.
- **S2.10: Library (write) [UI].** Make, rename, edit and delete playlists; like / not for me. Account playlists go through S2.10a; every local change stamps `changed_at`; anonymous playlists and saved albums stay local. ACs: **F-003 AC-003, AC-005** (YouTube Music and local part). Tests: CT with recorded responses; CT on the local database; HR of the dialogs and menus. UI review: `library.md` plus the dialog and menu rules in `system.md`. Depends on S2.9, S2.10a.
  - **Built (2026-12-30):** `core/src/pages/writes.rs`, every change to the library, one after the other: the ones to the account go to YouTube, and without an account they stay in the database (`library.rs`: likes, songs taken out and moved, name and description, removal; each stamps `changed_at`, and what is removed keeps its row). `core/src/like_waiting.rs` (`LikeWaiting.kt`): a like that YouTube didn't take is kept and sent again. Library shows a change at once, and keeps it over an account's list that doesn't have it yet, for ten minutes. In the app: a heart and a ⋯ on every song and in the player; Edit and Delete on your own playlists, moving songs by their handle or Alt with an arrow, Remove from this playlist, Remove from library, Not for me, and who can open a playlist of the account's. Songs marked Not for me are left out of radios and passed over when they would start by themselves (`player/queue.rs`).
  - **Differs from Android and the design:** a playlist is deleted only if it is the listener's own; Android tries to delete any and then only takes it out of the library. What the listener presses shows at once, over what the core says until it has handled it. Android's dialog can undo a rename made meanwhile; here only what was changed in it is sent. Changes other than likes are not kept to be sent later: without a network they say so and nothing changes. A playlist that has a song in it twice, or isn't loaded to its end, can't be rearranged, and says why. Moving is on the page itself, as in the design, not in a mode of its own. The dialogs open at the button they belong to, like the menus. The player's own settings for Like and the other buttons aren't read yet.
  - **Tests:** `core/tests/changes.rs` (an account with made-up answers: refusals, partial adds, answers that don't say, no network, another account signed in midway), `core/tests/like_waiting.rs`, `core/tests/library.rs`, `core/tests/queue.rs`, `app/tests/pages.rs`, `LibraryParityTest.kt` (`fixtures/parity/library_changes.json`: 144 kinds of waiting like, and new playlists that YouTube doesn't list yet), and eight new renders. The owner approved all pictures in advance on 2026-12-30, the changed ones too: the player has a heart and a ⋯, your own playlist a pencil, and New playlist says where it goes. In the real app with YouTube Music, signed out: a playlist made, filled from an album, put in another order with the pointer, renamed, a song taken out, deleted after Cancel and then Delete; a like, Not for me, an album saved and taken out again; all of it was there after a restart. Never tried on a real account.
  - **Left for later slices:** choosing several songs at once, a playlist's own cover, undo after a removal, the player's buttons as chosen on the phone (S4.6), and liking from the mini player and Windows' own media controls.
- **S2.11: Home v0 [UI].** Header, shortcut tiles (Liked, recent), YouTube Music shelves, hide videos / hide podcasts, offline state. Ports `home` and `fullHomePages` (`YouTubeMusic.kt:423-463`) on `parser::shelves`; Quick picks, Speed dial and Listen again come from Android's own shelf flags (`rows`, `stacked`, `startsRadios`). ACs: **F-008 AC-003**. Tests: CT with recorded responses for signed-in and anonymous (the recorded `home`, ignored); parity with the synthetic home `HomeQuickPicksParityTest` uses; HR against `mockups/home-*.png` for the parts present. UI review: `home.md` (partial: sections not yet built are expected missing). Depends on S0.4, S2.8a, S1.5.
  - **Built (2026-12-31):** `core/src/home.rs`, which of YouTube Music's shelves show, which one is Quick picks, and what the tiles are of; `home` in `core/src/ytm/music.rs`, a page of Home at a time; `Ask::Home` in `core/src/pages.rs`, which reads three pages, and signed in up to eight until Quick picks has come, reads again when Home is shown after half an hour, reads again when what Home goes by changes (the phone's settings, the account's name) or when a part didn't come, says within a second that the network is gone and goes on by itself once it is back, and keeps nothing for another account; `app/src/home.rs` and `app/src/screens/home.rs`, the page. The date, the greeting and the name; Continue with the album played last; Liked songs and the last albums as tiles; Quick picks, each of which starts its radio; YouTube Music's other shelves, with See all where there is more. Signed out, Sign in stands where the account's picture does. The greeting, the tiles, Continue and the kinds of shelf to leave out follow the phone's settings (`greeting_text`, `greeting_show_name`, `home_shortcuts`, `home_recent_tiles`, `home_continue`, `home_hide_kinds`).
  - **Plays (2026-12-31, the owner's decision):** this PC keeps what is played on it, by Android's rule (`core/src/plays.rs`: ten seconds or what the listener chose, not while history is paused, not episodes). The player counts what was heard, not how far the song is, and tells it when the song changes, ends or Prism closes. They show in Library's History and make Home's tiles. They were not sent to YouTube Music's history until S2.14.
  - **Differs from Android and the design:** five recent tiles, not three, to fill two rows of three. Music videos are left out of the shelves, since the PC doesn't play them from there, and so are podcasts themselves, which have no page. The last Home is not kept on disk, so a start without a network shows the tiles and says why the rest is missing. When a refresh is cut short, the whole Home from before stays; Android shows the part that came. Shelves that were read before stay under that message. The page has no coloured glow at its top, as the other pages built so far. The mockup's Podcasts and Customize buttons wait for their pages, and the account's picture is not a button yet.
  - **Tests:** `core/tests/home.rs`, `core/tests/plays.rs`, `core/tests/engine.rs`, `app/tests/home.rs`, `app/tests/run.rs`, five renders (approved by the owner on 2026-12-31), and `InnerTubeParityTest.s211WritesHome`: the Home that Android's in-app tests recorded signed out, page by page, and made-up shelves for Quick picks in other languages; and `TasteParityTest.writesThePlaysForTheDesktop` (`fixtures/parity/plays.json`), which plays are kept and which say nothing of the taste. In the real app with YouTube Music, signed out: Home, a playlist from it, a song heard for 24 seconds and kept as Prism closed, its tile at the next start, and the song played from the tile. Not tried with a signed-in account.
  - **Left for later slices:** plays to the YouTube Music history; Prism's own mixes (S4.2) and the order of the sections (S4.1); Speed dial's own look, moods, pinned playlists, the other shortcuts and the light pictures (S4.3); Android's own blend for Quick picks.
- **S2.12: Portable build.** `scripts/package.ps1`: exe, mpv-2.dll, yt-dlp (+ JS runtime if needed), fonts from `app/src/main/res/font/`, licences. ACs: none. Tests: script smoke test on CI. Depends on S2.1.
  - **Built (2026-12-31):** `desktop-rust/scripts/package.ps1` makes `target/package/Prism Desktop` (or the folder given with `-Out`), about 200 MB: the program, `vendor/` with libmpv, the unpackaged yt-dlp and QuickJS-NG, `licenses/` and a README with the commit it was made from. It replaces an older one, but not a folder that holds something else, nor one whose Prism is open. The program needs no Visual C++ runtime, doesn't hold the name of the user who built it, and opens without a console window; what stops it, or its player, from starting is said in a message box, until there is a page for it. The listener's data stays in `%LOCALAPPDATA%\Prism Desktop`, the same as a build made while developing.
  - **Differs from the plan:** a folder, not a zip. Outfit is inside the program; Android's other fonts are not in the folder, as nothing can choose them yet (S4.6).
  - **Tests:** `scripts/package-test.ps1`, which `desktop.yml` runs: what is in the folder, that yt-dlp and QuickJS run, and that Prism opens from it with its own libmpv. In the real app from the folder, signed out: a song found in Search played, and Prism closed. The folder's yt-dlp found a link for a song on its own. Not tried on another PC, nor with a signed-in account.
  - **Left for later slices:** the yt-dlp updater of D-018, which no slice has: until then a newer yt-dlp means new pins in `fetch-deps.ps1` and a new folder; the program's own icon; a zip.
- **S2.13: Tried signed in (2026-12-31).** Prism Desktop from the portable folder, with the owner's account: the phone signed it in, a song played with sound, a playlist was made, filled, renamed and deleted, a song liked and unliked, and it stayed signed in when reopened. Nothing needed fixing. Not tried: skipping, and dragging the progress bar.
- **S2.14: Plays to YouTube Music.** Signed in, a song played on the PC goes in the account's YouTube Music history, as on Android (`PlaybackService.loadExtras`, `YouTubeMusic.playerExtras` and `registerPlayback`). ACs: none. Depends on S2.10a, S2.11.
  - **Built (2026-12-31):** `ToAccount` in `core/src/plays.rs`, which the player runs beside each play and drops when the next song begins; `Music::register_play`, which asks YouTube where to tell it of a play and tells it, naming the brand account; `core/src/ytm/player_js.rs`, the number of YouTube's current web player, asked for without the account and at most once an hour. It follows the phone's settings: nothing while history is paused (`history_paused_until`), and with "Same for your YouTube Music history" on (`play_count_account`) only once the song counts as played.
  - **Differs from Android:** the account hears of a song once it sounds, not as it is lined up, so one that never plays is not in the history. The settings are read before YouTube is asked anything, so while history is paused no request is made. The session goes only to an https address of YouTube's.
  - **Tests:** `core/tests/account_plays.rs`, `core/tests/engine.rs`, and `InnerTubeParityTest.s214WritesThePlay` (`fixtures/parity/ytm/play.json`): the requests with their headers, which answers count as sent, and how long a song sounds first.
  - In the real app with YouTube Music, signed out: a song found in Search played. From the portable folder with the owner's account: a song played for about 20 seconds was the newest in the account's history. Not tried in the real app: pausing history, and "Same for your YouTube Music history".
  - **Left for later slices:** the two settings have no page on the PC (S4.6). A phone with "YouTube Music (live)" on takes the PC's plays for plays made elsewhere, as it does those of any other app; once plays sync with the phone (M6) it must not count them twice.
- **S2.15: The yt-dlp updater.** D-018 as settled in `docs/adr/0001-yt-dlp-updates-in-the-data-folder.md`: the stable channel, looked at once a day at start and at once when yt-dlp can't get a song; the release from GitHub, its signed checksums checked against yt-dlp's key pinned in the app, tried before it is used, the previous version kept to go back to. Its version, last check and Check now in Settings are S4.6's. ACs: none. Tests: CT against a server on this PC: a bad signature, a bad checksum, a cut download, a failed self-test that goes back, offline. Depends on S2.1, S2.12.
  - **Built (2026-12-31):** `core/src/updater.rs`. The newest release is read from where GitHub's "latest" page leads, not from its API, which allows few asks an hour. Its `SHA2-256SUMS` must be signed by yt-dlp's key (its number is in `yt_dlp_key.bin`; a test works out its fingerprint), checked with `ring`, which the program already had. The zip must match, goes in `%LOCALAPPDATA%\Prism Desktop\yt-dlp\<version>`, and is used only once it has said that very version and taken Prism's options. Two updates are kept, and the yt-dlp that came with Prism; one that no longer runs gives way to the one before. After a failed song GitHub is asked at most every ten minutes, or every minute when it could not be reached.
  - **Differs from D-018:** QuickJS-NG is not updated by it, and a new version is tried before it takes over, not after. The note shows for the first ten seconds of a song that had to wait for the update, not of one that was ready before its turn.
  - **Tests:** `core/tests/updater.rs`, with releases signed by a made-up key: a bad signature, a bad checksum, a cut download, a release that fails its try, an old one passed off as new, offline, once a day, other addresses, and a song that plays after the update. In `updater.rs`, the real signature of yt-dlp 2026.12.12. In the real app, signed out in a scratch folder: 2026.11.23 was replaced by 2026.12.12 in 6 s; and with a yt-dlp that didn't run, a song waited about 18 s, played from the new one's link and said why.
  - **Reviewed (2026-12-31)** by two agents that did not build it, one for the standards and one for the spec. Fixed, each with a test but the last two: going back to an older version was called an update; a song looked up ahead lost the note; one refused twice could wait for two updates; what a cut update left stayed for ever; a cut download was not tried again for ten minutes; one slow try threw a good version away.
  - **Found on YouTube itself:** for some songs yt-dlp, old or new, gets no format in many tries ("Requested format is not available", YouTube's "SABR-only" experiment): one such song failed in about half of some thirty tries. Play tries again. The updater can't help there.
  - **Left for later slices:** the version, the last check and Check now in Settings (S4.6).

### M3: Lyrics
- **S3.1: Lyrics model, timing and local cache.** Port of `data/lyrics/Lyrics.kt` and `WordTiming.kt` formats; `lyrics` table. ACs: **F-006 AC-006**. Tests: CT a second play with the network off is served from the db. Depends on S1.1.
- **S3.2a: Sources, part 1.** Better Lyrics, LyricsPlus, LRCLIB, YouTube Music/LyricFind, Genius; order and on/off from `LyricsSource` (`Settings.kt:56`) and `LyricSearch.kt`. The YouTube Music source ports `lyrics` and `syncedLyrics` (`YouTubeMusic.kt:1057-1084`) and `InnerTube.androidMusicPost` (`InnerTube.kt:366-398`); the recorded `lyrics`. ACs: **F-006 AC-002** (part). Tests: CT with recorded responses per source. Depends on S3.1.
- **S3.2b: Sources, part 2.** BiniLyrics, QQ, NetEase, KuGou, Unison (QRC/KRC/YRC decoding). ACs: **F-006 AC-002**. Tests: as S3.2a. Depends on S3.2a.
- **S3.3: Wrong-song checks.** Port of `SongMatch.kt` (1.8.7). ACs: **F-006 AC-003**. Tests: CT on mismatched fixtures plus Kotlin parity cases. Depends on S3.1.
- **S3.4: Lyrics rendering [UI].** Six `LyricsStyle`s and their options; per-word highlight driven by mpv `time-pos` plus interpolation; weight axis. ACs: **F-006 AC-001, AC-004**. Tests: HR at fixed positions (the word lit at t is correct within 100 ms); HR per style. UI review: `player.md` lyrics pane and the lyrics type rules in `system.md`. Depends on S2.5, S3.2a.
- **S3.5: Immersive [UI].** ACs: **F-006 AC-005**. Tests: HR against `mockups/immersive*.png`. UI review: `immersive.md`. Depends on S3.4.

### M4: Home and sound (J-02 Home, J-05)
- **S4.1: Home sections model.** `HomeSections.initial`/`defaults`, `HomePrefs` (`Settings.kt:503`, `:1403` onwards), Replay and Downloads hidden (D-007), holiday seasons, pins. ACs: **F-008 AC-001, AC-007**. Tests: CT with fixed dates. Depends on S2.11.
- **S4.2a: Mixes, part 1.** Daily Mixes, time-of-day mix, On Repeat, Forgotten favorites (`data/foryou/MadeForYou.kt`, `MixMaker.kt`, `YourMusic.kt`, `Variety.kt`, `Exclusions.kt`). ACs: **F-008 AC-002** (part). Tests: CT parity with the Kotlin output on a fixture history (fixed clock and seed). Depends on S1.4.
- **S4.2b: Mixes, part 2.** Release Radar, New to you, Deep cuts, On this day, holiday mixes (`ReleaseRadar.kt`, `Discover.kt`). ACs: **F-008 AC-002**. Tests: as S4.2a. Depends on S4.2a.
- **S4.3: Full Home screen and options [UI].** Header greeting/picture/height, shortcut tiles, recent and pinned playlist tiles, Continue line, Podcasts and Customize buttons, EXPANDED layout, and what S2.11 left: Speed dial's own look and Moods & genres. ACs: **F-008 AC-001** (render), **AC-005**. Tests: HR per option against `mockups/home-*.png`, dark and light. UI review: `home.md`. Depends on S4.1, S4.2a.
- **S4.4: Customize Home [UI].** Show/hide, drag reorder, rename, restyle, pin; kept after restart. ACs: **F-008 AC-004**. Tests: scripted input, restart, then the element tree; HR against `mockups/customize-home-*.png`. UI review: `customize-home.md`; deeper check that sections can be reordered from the keyboard without dragging. Depends on S4.3.
- **S4.5: Sound and sleep timer.** `SoundPrefs` through mpv: crossfade and curve (two handles), normalisation, speed, pitch, skip silence for episodes, pause fade, EQ (port of `playback/ParametricEq.kt` to an lavfi chain); sleep timer fade then stop. ACs: **F-005 AC-006, AC-007**. Tests: CT asserts the `af`/property strings on the fake; a 2 s timer test; the owner listens. Depends on S2.1.
- **S4.6: Settings [UI].** List and detail; groups; search index; "This PC only" notes; Devices; Account; the UI for every option the ACs touch. ACs: supports F-003 AC-004, F-005 AC-003/006, F-006 AC-004, F-008 AC-005. Tests: HR against `mockups/settings-*.png`; keyboard and focus trace. UI review: `settings.md`; deeper check of searching settings and keyboard movement between the list and the page. Depends on S4.5.

### M5: Podcasts (J-04). Needs Q1 answered.
- **S5.1: RSS and RssGuard.** Port of `data/podcast/RssFeed.kt`, `RssGuard.kt`, `RssPodcasts.kt`. ACs: **F-007 AC-002**. Tests: CT with a good feed and a refused feed (private address, oversize, bad scheme). Depends on S1.1.
- **S5.2: Apple directory.** Port of the branch's `PodcastDirectory.kt`. ACs: **F-007 AC-003**. Tests: CT with recorded responses for one country. Depends on S0.1.
- **S5.3: New episodes.** 14 days, played ones left out, newest first, RSS shows plus YouTube Music followed shows; the Home section. ACs: **F-007 AC-004, F-008 AC-006**. Tests: CT with fixture feeds and fixed dates. Depends on S5.1, S4.1.
- **S5.4: Podcasts, Discover and Show screens; episode playback [UI].** Speed, ±10 s, skip silence, resume (port of `data/EpisodeProgress.kt`). ACs: **F-007 AC-001, AC-006**, AC-005 (local part). Tests: HR against `mockups/{podcasts,podcast-discover,show}-*.png` and the player's episode controls; CT on mpv settings. UI review: `podcasts.md`, `podcast-discover.md`, `show.md`, `player.md` (episode controls). Depends on S5.1 to S5.3, S4.5.

### M6: Two-way sync (Android side included)
- **S6.1: Sync bundle v3 spec and shared fixtures.** ADR in `docs/adr/`: the bring format plus per-item `changedAt` and tombstones for likes, playlists, folders, saved albums, starred artists, history, podcast shows and progress, Home layout, the allowlisted settings, and the downloads list. `fixtures/sync/{a,b,expected}`. ACs: groundwork. Tests: the fixtures parse in both languages. Depends on S1.4.
- **S6.2: Rust merge.** Newest wins per item, removals included; device-only keys never sent or applied: the `prefs` stores `connect_handoff` (D-032) and `account` (D-016, S1.3) are never sent or applied, with a test for each. ACs: **F-009 AC-003, AC-004; F-008 AC-008; F-007 AC-005; F-003 AC-003, AC-005** (sync part). Tests: CT on the fixture states. Depends on S6.1.
- **S6.3: Android change times.** Room migration (`sync_changes` table: kind, key, changedAt, deleted); hooks in the library, the `PrismLibrary` file, the prefs in `BringOver.PREFS`, the Settings allowlist, `EpisodeProgress`, `RssPodcasts`, the Home layout. ACs: **F-009 AC-007** (part). Tests: new Robolectric tests; the existing suite stays green. Depends on S6.1.
- **S6.4: Android merge.** Kotlin merge under the same rules (extends `BringOver.merge` without breaking TV Bring). ACs: **F-009 AC-003** (Kotlin), **AC-007**. Tests: a Kotlin test on the same fixtures gives the same `expected`. Depends on S6.3.
- **S6.5: Sync exchange protocol.** New sealed messages: both sides send their bundle (reusing the chunk/hash scheme in `BringTransfer.kt`), both check, only then does each merge; merges are idempotent so a retry converges. Android accepts a PC peer for sync (a `pc`/desktop flag; see Q2) and can be the caller. ACs: **F-009 AC-006, AC-007; F-008 AC-008**. Tests: CT and Kotlin tests for a cut link and a corrupted bundle on each side (nothing changes); a Rust-to-Rust two-peer test. Depends on S6.2, S6.4.
- **S6.6: Downloads list [UI].** The phone exports its download index; the PC stores and shows it (see Q5: a count on first sync and in Settings → Devices). ACs: **F-009 AC-005**. Tests: CT sync test; no audio is transferred; HR of the Devices row. UI review: `settings.md` (Devices), `first-sync.md`. Depends on S6.5.
- **S6.7: Auto sync [UI].** mDNS discovery of the paired phone; sync on start and every 5 min; backoff; status in Settings → Devices ("Synced 2 min ago", Forget this phone); the Android side syncs when the app opens. ACs: **F-009 AC-002**. Tests: CT two local peers with a fast clock; HR of the Devices page states. UI review: `settings.md` (Devices page). Depends on S6.5.
- **S6.8: First sync, every part [UI].** Home, looks, podcasts and the downloads list on the first-sync screen; the done, error and empty states. ACs: J-01 complete. Tests: HR against `mockups/first-sync-*.png`. UI review: `first-sync.md`. Depends on S6.5.

### M7: MVP acceptance
- **S7.1: Render parity sheet [UI].** The compare page covers every screen and state: Rune PNG beside the mockup PNG from S0.6 (and the Android screenshot from `docs/screenshots/` where one exists). The UI reviewer goes over all screens at once, looking for inconsistencies between them; then you sign off (measure 3).
- **S7.2: The 7-day daily-use trial** (measure 1), with fixes as slices. Fix slices that touch a screen are [UI] too.

### AC coverage (46 of 46)

| AC | Slices | AC | Slices |
|---|---|---|---|
| F-003 AC-001 | S1.3 (+S1.2) | F-006 AC-001 | S3.4 |
| F-003 AC-002 | S2.9 | F-006 AC-002 | S3.2a, S3.2b |
| F-003 AC-003 | S2.10, S6.2 | F-006 AC-003 | S3.3 |
| F-003 AC-004 | S2.9 (+S4.6) | F-006 AC-004 | S3.4 |
| F-003 AC-005 | S2.10, S6.2, S6.5 | F-006 AC-005 | S3.5 |
| F-003 AC-006 | S1.3 | F-006 AC-006 | S3.1 |
| F-004 AC-001 | S2.7 | F-007 AC-001 | S5.4 |
| F-004 AC-002 | S2.8 | F-007 AC-002 | S5.1 |
| F-004 AC-003 | S2.8 (pin shown by S4.3) | F-007 AC-003 | S5.2 |
| F-004 AC-004 | S2.8 | F-007 AC-004 | S5.3 |
| F-005 AC-001 | S2.1 | F-007 AC-005 | S5.4, S6.2 |
| F-005 AC-002 | S2.4, S2.5 | F-007 AC-006 | S5.4 |
| F-005 AC-003 | S2.5 | F-008 AC-001 | S4.1, S4.3 |
| F-005 AC-004 | S2.2 | F-008 AC-002 | S4.2a, S4.2b |
| F-005 AC-005 | S2.2 | F-008 AC-003 | S2.11 |
| F-005 AC-006 | S4.5 | F-008 AC-004 | S4.4 |
| F-005 AC-007 | S4.5 | F-008 AC-005 | S4.3 |
| F-005 AC-008 | S2.6 | F-008 AC-006 | S5.3 |
| F-005 AC-009 | S2.3 | F-008 AC-007 | S4.1 |
| F-009 AC-001 | S0.5, S1.2, S1.5 | F-008 AC-008 | S6.2, S6.5 |
| F-009 AC-002 | S6.7 | F-009 AC-005 | S6.6 |
| F-009 AC-003 | S6.2, S6.4 | F-009 AC-006 | S1.4, S6.5 |
| F-009 AC-004 | S6.2 | F-009 AC-007 | S6.3, S6.4, S6.5 |

### Owner checkpoints

- **CP0** after M0: spike results, the Welcome render beside its mockup, go/no-go.
- **CP1** after M1: the real phone pairs and signs the PC in.
- **CP2** after M2: a portable zip for daily music.
- **CP3** after M3: lyrics.
- **CP4** after M4: Home, mixes, sound.
- **CP5** after M5: podcasts.
- **CP6** after M6: two-way sync, measure 2.
- **CP7** after M7: the screen sheet sign-off (measure 3) and 7 days of use (measure 1).

## Risks

### Spikes to run first (M0)

| Spike | What it proves | Kill / adjust signal |
|---|---|---|
| **S0.2 Rune** | At the pinned rev: a 1280x800 window; Outfit variable font with a 200 to 700 weight axis; corners; GPU blur/glass; colour mesh; network images; scrolling carousels; text input; drag to reorder; **headless render to PNG + element tree**, including focus order after scripted Tab presses; raw HWND (needed for Windows media controls) | Missing blur, variable weight or headless render means we need your word (Q3) |
| **S0.3 Audio** | libmpv linked on MSVC (mpv-2.dll + an import lib made from mpv.def; `libmpv2` crate or `-sys`). Time from click to sound with yt-dlp vs the 3 s budget (F-005 AC-001). Whether current yt-dlp needs a **JavaScript runtime (Deno)** for YouTube, which recent versions do (adds tens of MB to ship). lavfi filters: `equalizer`, `rubberband`, `silenceremove`, volume ramps. Crossfade via **two mpv handles**, since mpv has no native cross-file crossfade. Set `ytdl=no` so mpv does not call yt-dlp a second time | Over 3 s: pre-resolve the next songs and cache stream URLs until they expire |
| **S0.4 InnerTube port** (ytmapi-rs dropped, D-031) | Rust readers equal Android's on the owner's recordings and on committed synthetic bodies; signed-in requests accepted (SAPISIDHASH, context, the 400 retry) | Local parity fails on a file: fix the port before M1. A request refused after the retry: compare with `requests.json`, then with what the phone sends |
| **S0.5 Link** | Port of `connect/LinkCrypto.kt` (X25519, HKDF-SHA256 with zero salt as default, HMAC proofs, Passkey 20 rounds, AES-GCM with a counter IV in bytes 4 to 11). Port of `HandoffProtocol.kt` (JSON lines, `"t"` discriminator, `e:`+Base64 sealed lines, 16 KB plain / 4 MB sealed line limits). Kotlin test vectors byte-equal. mDNS advertising of `_prismconnect._tcp` with TXT `id`, `v=2`, `tv=1`, `a=` IPv4s (`mdns-sd`); the real phone lists the PC | Vectors not matching blocks M1 |
| **S0.6 Mockup PNGs** | Each approved mockup state captures cleanly at 1280x800 with the right fonts and icons; the compare page opens in `browser-qa` | If a state can't be selected in the HTML, add a `data-state` hook to the mockup, without changing how it looks (Q11) |

### Other risks

- **Left over from S1.1's reviews (2026-12-08):** S1.3 adds an explicit `wal_checkpoint(TRUNCATE)` on sign-out and its test drops the manual checkpoint (`secure_delete` does not clear WAL frames; `journal_size_limit=0` is set). S6.2 adds `changed_at` indexes, reverse-lookup indexes (`playlist_songs.song_id`, `folder_playlists.playlist_id`, `episode_progress.show_id`) and weighs STRICT tables. Writers of `playlist_songs`/`folder_playlists` delete and reinsert (the position key rejects `position = position + 1`). The bundled SQLite (3.46, rusqlite 0.32) predates CVE-2025-6965 and CVE-2025-29087/29088 fixes; no path reaches them while all SQL is fixed text, so bump when a slice touches the dependency. Only `journal_mode=WAL` retries on BUSY in `Db::open`.
- **Left over from S1.2 (owner, 2026-12-08):** the non-blocking accept loop (100 ms poll, so `stop` never hangs) adds about 100 ms to each accept after the first, and a connection not yet accepted when `stop` runs is reset (10054); S1.5 removes the wait right after an accept. Not fixed: an overall deadline after the proof (the 3 / 6 caps bound it, Kotlin parity), wall-clock pairing limits, no test for a failed deadline-thread spawn. S1.5 shows the hello name as plain text (control or bidi characters possible). S6.2 keeps `connect_handoff` out of sync (D-032).
- **Left over from S1.3 (2026-12-08):** S4.6 drops or rebuilds any `InnerTube` at sign-out (one built before keeps the cookie in memory). S1.5 and S4.3 fetch `account_avatar` only over `https:`. Not done: zeroing the plaintext key (no new crate), the blocking locks and file I/O inside the visitor saver's async init and its dropped save result (revisit when S2.x runs the client on the UI runtime), the state lock held across the DPAPI write in `sign_in`. The S1.3 round-3 verify tests were written after the tester read `account.rs`, so they match the fix list and the code, not a blind spec.
- **Left over from S1.4 (2026-12-08):** not done: peak memory of the bundle copy (128 MiB unpacked plus copies), `from_utf8_lossy` replacing bad UTF-8, one `BRING_FAILED` text and no logging for every failure in `arrived`, the 15-minute deadline able to fire while `arrived` commits (sender and PC can disagree), ignored send results in `receive`/`deny`, `expect()` calls in merge.rs. A brought `looks`/`brought` row comes back after removal (D-039 row, Looks slice). The S1.4 builder used the `deflate` zip feature, which also pulls `zopfli`. The orchestrator's first joined-pref rule (a byte cut) was wrong and cost a round; rules that cut structured values cut whole entries.
- **Rule from S1.5's UI review (2026-12-08):** every text, including quiet text, meets 4.5:1 against its background (WCAG 1.4.3); `ink3` (0.38 alpha, about 3.2:1) is for non-text marks only.
- **Owner, S1.5 render review (2026-12-08):** on Pair, the status line under the code ("Waiting for your phone…", "Paired with {phone}…", and every other Pair status) is drawn in the accent `primary`, as the approved j01 mockup shows.

- **The PC says it is a TV (`tv=1`).** The phone only sends sign-in and Bring to `tv` peers: `HandoffPeer.request` lines 291 to 299 and `Handoff.answerLinkPair` line 292. The `tv` bit is also part of the key transcript (`HandoffPeer.transcript`). The catch: the phone may then offer "play on TV" (Follow) to the PC. The PC answers `Denied` (F-013 is later). See Q2.
- **Bring today only adds** (`data/BringOver.kt`: "a like on either side is a like"). It has no change times and no removals. D-006 needs both, so M6 adds per-item change times on Android: a Room migration plus hooks in every writer. This is the largest Android change and is reviewed by the database reviewer.
- **Settings have no change times.** They are a single DataStore (`data/prefs/Settings.kt` `forBackup`/`fromBackup`). Settings sync uses an **allowlist** (looks, listening, Home), never the sign-in keys. Device-only options stay out.
- **Matching Android exactly** (mixes, palette, lyric matching): this is only checkable through Kotlin-generated parity fixtures with a fixed clock and seed. The Android rules contain randomness; we fix seeds, or for shuffle compare rules rather than exact sequences.
- **Palette:** Android uses `androidx.palette` (`ui/player/CoverGradient.kt`, `ui/components/Frosted.kt`). Port the quantizer and targets (Apache-2.0, compatible with GPL).
- **Normalisation** needs YouTube's loudness value. Take it from yt-dlp's info JSON if S0.3 shows it there; otherwise S4.5 ports `playerExtras` (`YouTubeMusic.kt:1085`) and `signedInPlayer` (`InnerTube.kt:453-510`).
- **Key order in the InnerTube port:** without serde_json `preserve_order`, items come in a different order than Android's, with no error. The feature is in S0.4 `Cargo.toml`, and parity checks order.
- **Drift from Android's InnerTube:** fixes keep landing in Kotlin. `sources_unchanged` fails CI until the fix is mirrored and `sources.json` is updated.
- **CI guards only synthetic YouTube Music bodies** (D-030). Real-account parity runs on the owner's PC at each checkpoint (the three S0.4 owner commands).
- **TLS on MSVC:** reqwest `rustls-tls` (ring). If aws-lc-rs gets pulled in, it needs CMake and NASM on Windows: a build-fix job, not a design change.
- **The cookie in requests** lives only in `Session` in memory: `Debug` redacted, `YtError` carries no body, the recorder prints labels only. The security reviewer checks S0.4, S1.3 and S2.10a.
- **Silent partial reads:** Kotlin's `runCatching` becomes quiet stops in Rust (library paging, `likedSongs.complete`, the 404 fallback). The silent-failure hunter checks S0.4, S2.8a and S2.9.
- **The podcast branch is not in this working tree.** It exists only as `origin/feat/podcast-new-episodes-and-discovery` (`PodcastDirectory.kt` is not under `app/src/main`). See Q1.
- **Phone reachability for auto-sync:** the phone's server runs only while it is "available for handoff" (`Handoff.setAvailable`) and while the app process is alive. See Q4.
- **Tombstones grow without end.** S1.1 keeps every `deleted = 1` row; S6.1 decides when one may be pruned (after both sides have seen it). Plays never get removed on Android, so they are the large table, not tombstones.
- **The S1.1 schema is a guess at later shapes** (`home_layout.data`, `podcast_shows`, `episode_progress`, `lyrics`). A slice that needs another shape appends a migration step; shipped steps are never edited.
- **The session secret** must not stay on disk after sign-out (F-003 AC-006). Per D-016 and D-036: a random key in a DPAPI-protected file (current user) in Prism's data folder, the session sealed with it (AES-256-GCM) in the `prefs` store `account`; sign-out deletes both and ends with `wal_checkpoint(TRUNCATE)`.
- **Network inputs** (RSS, bundles, lyrics, the directory) are untrusted. Port `RssGuard`'s checks, the bundle size and unpacked limits (64 MB / 128 MB, from `Backup.kt`), and validate song ids against `[A-Za-z0-9_-]{11}` before calling yt-dlp (no shell).
- **Mockup vs render drift is judged, not pixel-diffed.** HTML and Rune draw text and blur differently, so the UI reviewer flags visible drift (layout, spacing, colour, type, states) rather than pixel differences. The element-tree snapshots pin structure and order objectively.
- **browser-qa only reaches the mockup side.** The app is native Rune, so no browser can drive it. The UI reviewer's evidence for the app is the headless render's PNG, element tree and Tab-order trace. `browser-qa` captures the mockups (S0.6) and opens the side-by-side compare page. Live interaction on the real window (hover, drag feel, media keys) is checked by the owner at checkpoints.

### Open points that need the owner's word

1. **The podcast branch** exists only as `origin/feat/podcast-new-episodes-and-discovery`; it is not in this tree. Should it be merged into main before M5, with the Android M6 work based on it? *Recommendation: yes, merge before M5.* The Rust port reads its code, and podcast sync needs its data model on the phone.
2. **How the PC introduces itself to the phone.** For M1 to work with your current phone app, the PC must say it is a TV (`tv=1`). The side effect: the phone may offer "play on TV" to the PC, which the PC politely refuses. *Recommendation: say `tv=1` for M1, and add a "desktop" flag in the M6 Android update so the phone shows it as a computer.*
3. **If the Rune spike falls short** (no GPU blur, no variable font weight, or no headless render at the pinned rev): bump the rev, build the missing piece ourselves, or reopen D-001? *Recommendation: decide at CP0 with the spike's findings; building small missing pieces is fine, reopening D-001 only if headless render is missing.*
4. **The phone's side of auto-sync.** The phone answers only while Prism is open, or running with "available for handoff" on. Is "syncs when Prism is open on the phone, and every 5 min while it runs" enough? *Recommendation: yes. That matches AC-002 ("while both run") and adds no battery-hungry background job on the phone.*
5. **Where the PC shows the phone's downloads list** (F-009 AC-005), while the Downloads page stays hidden until F-010 (D-007). *Recommendation: count it on first sync and in Settings → Devices ("12 downloads on Pixel 9"); the full list page comes with F-010.*
6. **Settled by D-016 (2026-12-03), amended by D-036 (2026-12-08):** a key in a DPAPI-protected file in Prism's data folder (not Windows Credential Manager), the session sealed with it in the database.
7. **"Looks like Android" checks:** element-tree tests pin parts and order automatically, the UI reviewer judges visual drift, and pixel matching across two frameworks isn't possible. You approve each screen's PNG once; after that, tests flag any change. *Recommendation: yes, approval snapshots.*
8. **Keeping yt-dlp current.** YouTube changes often break old yt-dlp versions. *Recommendation: the app runs yt-dlp's own signed self-update weekly, with Settings showing the version.* If current yt-dlp needs a JavaScript runtime (Deno), that ships too, about +40 to 80 MB.
9. **Android release vehicle.** The M6 Android changes ship as a normal Prism update on their own branch and PR, merged before CP6. *Recommendation: yes.* The PC refuses two-way sync with an older phone and says "update Prism on your phone".
10. **The AC count:** confirm 46 (the feature files) rather than 49.
11. **Small hooks in the approved mockups**, only if S0.6 can't reach a state otherwise: may we add invisible `data-state` attributes to the `j0*.html` files? *Recommendation: yes; they don't change how anything looks.*

## Crew

Who builds mvp, on which model, and why. The owner approves this crew with the plan; a change
to it after approval needs a new yes.

| Role | Agent | Model | Why |
|---|---|---|---|
| Planner | planner | opus | Plans the slices and settles disagreements; this crosses Rust, Kotlin, protocol and design (and the InnerTube port split), so it needs depth |
| Tester | tdd-guide | sonnet | Turns clear ACs and parity fixtures into tests; opus for S0.5, S1.2, S6.2, S6.5 (crypto vectors, merge semantics). Sonnet suffices for S0.4: its parity pattern and fixture list are fixed in the plan |
| Builder | builder | sonnet | Ports with parity fixtures and screens once patterns exist (S2.7a, S2.8a, S2.10a are mechanical ports with Kotlin oracles); opus for all of M0 (S0.4 sets the port's patterns: json helpers, client, async, key order), S1.2 to S1.5 (S1.5 on the owner's yes, 2026-12-08: first use of Rune's title bar, min_size, update_if), S2.1, S2.3, S4.5, S6.3 to S6.5 (unknown Rune API, FFI, concurrency, cross-language protocol) |
| Security reviewer | security-reviewer | opus | Crypto, a live account cookie in request headers and untrusted network input need depth; every slice, deepest on S0.4 (cookie, recorder guard), S0.5, S1.2 to S1.4, S2.1 (yt-dlp args), S2.10a (account writes, id filtering), S3.2 (decoders), S5.1, S5.2, S6.5, S6.6 |
| Code reviewer | ponytail-review | sonnet | Keeping the code simple, and the port no bigger than Android's, is judgement, not depth; every slice |
| Language reviewer | rust-reviewer | sonnet | Idiomatic Rust, errors, async; opus for S0.3/S2.1 (unsafe/FFI), S1.2, S6.5, S6.7 (tokio concurrency) |
| UI reviewer | a11y-architect | opus | With design:design-critique, design:accessibility-review and browser-qa: built screens against the approved mockups, states and accessibility, on every [UI] slice (S0.2, S1.5, S2.5, S2.7 to S2.11, S3.4, S3.5, S4.3, S4.4, S4.6, S5.4, S6.6 to S6.8, S7.1, UI fixes in S7.2). Flags defects only; deeper focus checks on S2.5 (shortcuts, media keys), S4.4 (keyboard reorder), S4.6 (Settings search, list/page navigation). Visual PNG comparison needs the strongest image reasoning |
| QA | qa | sonnet | Added 2026-12-06 with Chef 0.6.0 (owner's yes): uses the running app like a listener and checks every AC and screen state with evidence, never the code; at each checkpoint and on [UI] slices |
| Build-fix | rust-build-resolver | sonnet | Compile and link errors; the libmpv link (S0.3), Rune rev bumps and rustls/ring on MSVC (S0.4) are the likely calls |
| Test coverage | pr-test-analyzer | sonnet | Coverage gaps against the ACs, at the end of each milestone; checks each ported reader has a parity fixture |
| Silent failures | silent-failure-hunter | sonnet | Swallowed errors in fallbacks: S0.4 (400 retry, 404 fallback), S2.1, S2.3, S2.8, S2.8a, S2.9 (paging, `complete`), S3.2a/b, S5.1, S6.5, S6.7 |
| Database reviewer | database-reviewer | sonnet | Schema, transactions, migrations: S1.1, S1.4, S6.2; opus for S6.3 (Room migration on the live Android app) |
| Android reviewer | kotlin-reviewer | sonnet | The Kotlin side: vector and fixture tests in S0.4 (`InnerTubeParityTest`, FakeYouTube use), S0.5, S1.4, S2.4, S2.7a, S2.10a, S3.3, S4.2a/b; opus for S6.3 to S6.5 (shipping Android sync changes, existing suite must stay green) |
| Verify runner | general-purpose | haiku | Mechanical gate: rustfmt, clippy, cargo test, the Gradle unit tests when Kotlin changes; every slice |

<!-- Sources relied on: product-desktop/{mvp,vision}.md, toolset.json, features/F-003..F-009, decisions/D-001..D-010, questions/Q-003, design/system.md + screen .md files + j01..j05 html; app/src/main/java/com/prism/music/connect/{Handoff,HandoffPeer,HandoffProtocol,LinkCrypto,BringTransfer}.kt, data/{Backup,BringOver,EpisodeProgress}.kt, data/prefs/Settings.kt, data/podcast/Rss*.kt, data/foryou/*, data/lyrics/*, playback/ParametricEq.kt, ui/theme/*; app/src/test/java/com/prism/music/connect/{LinkSecurityTest,BringTransferTest,HandoffTest}.kt -->
