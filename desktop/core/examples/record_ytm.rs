//! Records the owner's YouTube Music responses for the S0.4 tests (D-030). The recordings stay on this PC:
//! `core/tests/fixtures/ytm/` is gitignored.
//!
//! In PowerShell, without the cookie landing in shell history:
//! `$env:PRISM_YTM_COOKIE = Read-Host -MaskInput; cargo run -p prism_core --example record_ytm`
//! Optional: `PRISM_YTM_QUERY` (the search text; default: the first followed artist's name).
//!
//! It saves raw response bodies only: no request, no headers. It refuses a body that holds any cookie value (8
//! characters or more), neither saves nor uses it, and ends non-zero listing what was refused or missing, by name. It
//! needs SAPISID in the cookie. It prints a fixed label per failure, never error text, the cookie or a request.
//! ytmapi-rs 0.3.4 has no Home query, so Home is not recorded (a gap for M2's estimate).

use prism_core::ytm::{Ytm, parse};
use serde_json::{Value, json};
use std::fs;
use std::path::PathBuf;
use ytmapi_rs::auth::BrowserToken;
use ytmapi_rs::common::{AlbumID, ArtistChannelID, LyricsID, PlaylistID, VideoID, YoutubeID};
use ytmapi_rs::query::search::{
    AlbumsFilter, ArtistsFilter, BasicSearch, CommunityPlaylistsFilter, FeaturedPlaylistsFilter,
    PodcastsFilter, SongsFilter,
};
use ytmapi_rs::query::{
    GetAlbumQuery, GetArtistQuery, GetHistoryQuery, GetLibraryAlbumsQuery,
    GetLibraryArtistSubscriptionsQuery, GetLibraryPlaylistsQuery, GetLibraryUploadSongsQuery,
    GetLyricsIDQuery, GetLyricsQuery, GetPlaylistTracksQuery, GetSearchSuggestionsQuery,
    GetWatchPlaylistQuery, Query, SearchQuery,
};

/// Secret values to keep out of the files: every cookie value of 8 or more characters, with and without quotes.
fn secrets(cookie: &str) -> Vec<String> {
    let mut out = Vec::new();
    for pair in cookie.split(';') {
        let Some((_, v)) = pair.trim().split_once('=') else {
            continue;
        };
        let v = v.trim();
        let unquoted = v.trim_matches('"');
        for cand in [v, unquoted] {
            if cand.len() >= 8 && !out.iter().any(|o| o == cand) {
                out.push(cand.to_owned());
            }
        }
    }
    out
}

/// Every file the recorder must produce.
const NAMES: [&str; 20] = [
    "library_playlists",
    "liked_songs",
    "history",
    "library_albums",
    "library_artists",
    "library_uploads",
    "playlist",
    "album",
    "artist",
    "search_all",
    "search_songs",
    "search_albums",
    "search_artists",
    "search_featured_playlists",
    "search_community_playlists",
    "search_podcasts",
    "search_suggestions",
    "watch_playlist",
    "lyrics",
    "ids",
];

struct Out {
    dir: PathBuf,
    secrets: Vec<String>,
    /// Bodies kept in memory; written together at the end, so a failed run leaves no partial set.
    staged: Vec<(String, String)>,
    refused: Vec<String>,
}

impl Out {
    /// True if the body holds a secret. The name goes to the refused list; the body is dropped.
    fn refuse(&mut self, name: &str, body: &str) -> bool {
        if self.secrets.iter().any(|s| body.contains(s.as_str())) {
            println!("{name}: REFUSED, the body holds a cookie value; not used, not saved");
            self.refused.push(name.to_owned());
            return true;
        }
        false
    }

    /// Stages `body` as `<name>.json`, unless it holds a secret. Returns the body only when it is clean.
    fn stage(&mut self, name: &str, body: String) -> Option<String> {
        if self.refuse(name, &body) {
            return None;
        }
        println!("{name}: recorded ({} bytes)", body.len());
        self.staged.push((name.to_owned(), body.clone()));
        Some(body)
    }
}

/// The raw body of one query.
async fn raw<Q: Query<BrowserToken>>(yt: &Ytm, query: &Q) -> Result<String, ytmapi_rs::Error> {
    yt.api().raw_json_query::<Q>(query).await
}

/// Requests, refuses a body with a secret, and (when `keep`) stages it. Prints a fixed label per failure kind,
/// never the error text: it can hold the response body or the account's data.
async fn fetch<Q: Query<BrowserToken>>(
    out: &mut Out,
    yt: &Ytm,
    name: &str,
    query: &Q,
    keep: bool,
) -> Option<String> {
    let body = match raw(yt, query).await {
        Ok(b) => b,
        Err(_) => {
            println!("{name}: request failed (no detail printed)");
            return None;
        }
    };
    if !keep {
        return if out.refuse(name, &body) {
            None
        } else {
            Some(body)
        };
    }
    let body = out.stage(name, body)?;
    // Parse the body again, offline, so the owner sees at once what ytmapi-rs cannot read.
    if parse(body.clone(), query).is_err() {
        println!("{name}: recorded, but ytmapi-rs does not parse it (no detail printed)");
    }
    Some(body)
}

/// Parses a clean body for the ids that follow-up requests need. A failure is named, never detailed.
fn parse_ids<Q: Query<BrowserToken>>(
    name: &str,
    body: Option<String>,
    query: &Q,
) -> Option<Q::Output> {
    let body = body?;
    match parse(body, query) {
        Ok(v) => Some(v),
        Err(_) => {
            println!("{name}: cannot read ids from it; the recordings that need them are skipped");
            None
        }
    }
}

/// An id that is not a user playlist: "LM", "SE", "RDxx" mixes, and anything else without a user prefix.
fn is_user_playlist(id: &str) -> bool {
    let id = id.strip_prefix("VL").unwrap_or(id);
    id.starts_with("PL") || id.starts_with("OLAK")
}

#[tokio::main(flavor = "current_thread")]
async fn main() {
    let cookie = std::env::var("PRISM_YTM_COOKIE").unwrap_or_else(|_| {
        eprintln!("Set PRISM_YTM_COOKIE to the cookie value without echoing it, in PowerShell:");
        eprintln!("  $env:PRISM_YTM_COOKIE = Read-Host -MaskInput");
        std::process::exit(2)
    });
    let secrets = secrets(&cookie);
    let has_sapisid = cookie
        .split(';')
        .filter_map(|p| p.trim().split_once('='))
        .any(|(k, v)| matches!(k.trim(), "SAPISID" | "__Secure-3PAPISID") && !v.trim().is_empty());
    if !has_sapisid || secrets.is_empty() {
        eprintln!(
            "No SAPISID in the cookie: refusing to start, the secret guard would check nothing."
        );
        std::process::exit(2)
    }
    let yt = match Ytm::from_cookie(&cookie).await {
        Ok(y) => y,
        Err(_) => {
            eprintln!("Sign-in failed (no detail printed).");
            std::process::exit(1)
        }
    };
    let dir = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/ytm");
    let mut out = Out {
        dir,
        secrets,
        staged: Vec::new(),
        refused: Vec::new(),
    };

    // Library.
    let body = fetch(
        &mut out,
        &yt,
        "library_playlists",
        &GetLibraryPlaylistsQuery,
        true,
    )
    .await;
    let playlist_id = parse_ids("library_playlists", body, &GetLibraryPlaylistsQuery)
        .and_then(|l| {
            l.iter()
                .map(|p| p.playlist_id.get_raw().to_owned())
                .find(|id| is_user_playlist(id))
        })
        .unwrap_or_default();

    let liked_query = GetPlaylistTracksQuery::new(PlaylistID::from_raw("LM"));
    let liked = fetch(&mut out, &yt, "liked_songs", &liked_query, true).await;
    let video_id = liked
        .and_then(|b| first_video_id(&serde_json::from_str::<Value>(&b).ok()?))
        .unwrap_or_default();

    fetch(&mut out, &yt, "history", &GetHistoryQuery, true).await;

    let albums_query = GetLibraryAlbumsQuery::default();
    let body = fetch(&mut out, &yt, "library_albums", &albums_query, true).await;
    let album_id = parse_ids("library_albums", body, &albums_query)
        .and_then(|a| a.first().map(|x| x.album_id.get_raw().to_owned()))
        .unwrap_or_default();

    let artists_query = GetLibraryArtistSubscriptionsQuery::default();
    let body = fetch(&mut out, &yt, "library_artists", &artists_query, true).await;
    let (artist_id, artist_name) = parse_ids("library_artists", body, &artists_query)
        .and_then(|a| {
            a.first()
                .map(|x| (x.channel_id.get_raw().to_owned(), x.name.clone()))
        })
        .unwrap_or_default();

    fetch(
        &mut out,
        &yt,
        "library_uploads",
        &GetLibraryUploadSongsQuery::default(),
        true,
    )
    .await;

    // Pages.
    if !playlist_id.is_empty() {
        let q = GetPlaylistTracksQuery::new(PlaylistID::from_raw(playlist_id.clone()));
        fetch(&mut out, &yt, "playlist", &q, true).await;
    }
    if !album_id.is_empty() {
        let q = GetAlbumQuery::new(AlbumID::from_raw(album_id.clone()));
        fetch(&mut out, &yt, "album", &q, true).await;
    }
    if !artist_id.is_empty() {
        let q = GetArtistQuery::new(ArtistChannelID::from_raw(artist_id.clone()));
        fetch(&mut out, &yt, "artist", &q, true).await;
    }

    // Search, one call per chip in design/search.md: All, Songs, Albums, Artists, Playlists, Podcasts.
    let search_query = std::env::var("PRISM_YTM_QUERY").unwrap_or_else(|_| artist_name.clone());
    if !search_query.is_empty() {
        let sq = || search_query.clone();
        fetch(
            &mut out,
            &yt,
            "search_all",
            &SearchQuery::<BasicSearch>::from(sq()),
            true,
        )
        .await;
        fetch(
            &mut out,
            &yt,
            "search_songs",
            &SearchQuery::new_filtered(sq(), SongsFilter),
            true,
        )
        .await;
        fetch(
            &mut out,
            &yt,
            "search_albums",
            &SearchQuery::new_filtered(sq(), AlbumsFilter),
            true,
        )
        .await;
        fetch(
            &mut out,
            &yt,
            "search_artists",
            &SearchQuery::new_filtered(sq(), ArtistsFilter),
            true,
        )
        .await;
        fetch(
            &mut out,
            &yt,
            "search_featured_playlists",
            &SearchQuery::new_filtered(sq(), FeaturedPlaylistsFilter),
            true,
        )
        .await;
        fetch(
            &mut out,
            &yt,
            "search_community_playlists",
            &SearchQuery::new_filtered(sq(), CommunityPlaylistsFilter),
            true,
        )
        .await;
        fetch(
            &mut out,
            &yt,
            "search_podcasts",
            &SearchQuery::new_filtered(sq(), PodcastsFilter),
            true,
        )
        .await;
        fetch(
            &mut out,
            &yt,
            "search_suggestions",
            &GetSearchSuggestionsQuery::new(sq()),
            true,
        )
        .await;
    }

    // Radio and lyrics.
    let mut lyrics_id = String::new();
    if !video_id.is_empty() {
        let q = GetWatchPlaylistQuery::new_from_video_id(VideoID::from_raw(video_id.clone()));
        fetch(&mut out, &yt, "watch_playlist", &q, true).await;
        let id_query = GetLyricsIDQuery::new(VideoID::from_raw(video_id.clone()));
        let body = fetch(&mut out, &yt, "lyrics_id", &id_query, false).await;
        if let Some(id) = parse_ids("lyrics_id", body, &id_query) {
            lyrics_id = id.get_raw().to_owned();
        }
        if !lyrics_id.is_empty() {
            let q = GetLyricsQuery::new(LyricsID::from_raw(lyrics_id.clone()));
            fetch(&mut out, &yt, "lyrics", &q, true).await;
        }
    }

    let ids = json!({
        "playlist_id": playlist_id,
        "album_id": album_id,
        "artist_channel_id": artist_id,
        "video_id": video_id,
        "lyrics_id": lyrics_id,
        "search_query": search_query,
    });
    let ids_body = serde_json::to_string_pretty(&ids).unwrap_or_default();
    out.stage("ids", ids_body);

    // Write the set only now, and name every file that is not in it.
    let mut write_failed = Vec::new();
    if fs::create_dir_all(&out.dir).is_err() {
        eprintln!("Cannot create the fixtures directory.");
        std::process::exit(1)
    }
    let mut written = Vec::new();
    for (name, body) in &out.staged {
        match fs::write(out.dir.join(format!("{name}.json")), body) {
            Ok(()) => written.push(name.clone()),
            Err(_) => write_failed.push(name.clone()),
        }
    }
    println!("{} files saved in {}", written.len(), out.dir.display());
    let missing: Vec<&str> = NAMES
        .iter()
        .copied()
        .filter(|n| !written.iter().any(|w| w == n))
        .collect();
    println!("Home: not recorded, ytmapi-rs 0.3.4 has no Home query.");
    if !out.refused.is_empty() || !write_failed.is_empty() || !missing.is_empty() {
        eprintln!("Refused (cookie value in body): {:?}", out.refused);
        eprintln!("Write failed: {write_failed:?}");
        eprintln!("Missing of the 20: {missing:?}");
        std::process::exit(1)
    }
}

/// The first `videoId` anywhere in a raw body.
fn first_video_id(v: &Value) -> Option<String> {
    match v {
        Value::Object(o) => o
            .get("videoId")
            .and_then(Value::as_str)
            .map(str::to_owned)
            .or_else(|| o.values().find_map(first_video_id)),
        Value::Array(a) => a.iter().find_map(first_video_id),
        _ => None,
    }
}
