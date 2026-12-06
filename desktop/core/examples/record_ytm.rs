//! Records the owner's YouTube Music responses for the S0.4 tests (D-030). The recordings stay on this PC:
//! `core/tests/fixtures/ytm/` is gitignored.
//!
//! `PRISM_YTM_COOKIE='<the cookie value>' cargo run -p prism_core --example record_ytm`
//! Optional: `PRISM_YTM_QUERY` (the search text; default: the first followed artist's name).
//!
//! It saves raw response bodies only: no request, no headers. It refuses to write a body that holds the cookie's
//! `SAPISID` or `__Secure-3PAPISID` value, and it prints names and error kinds, never the cookie or a request.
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

/// Secret values to keep out of the files: the cookie's `name=value` pairs that sign requests.
fn secrets(cookie: &str) -> Vec<String> {
    cookie
        .split(';')
        .filter_map(|p| p.trim().split_once('='))
        .filter(|(k, v)| matches!(*k, "SAPISID" | "__Secure-3PAPISID") && !v.is_empty())
        .map(|(_, v)| v.to_owned())
        .collect()
}

struct Out {
    dir: PathBuf,
    secrets: Vec<String>,
    saved: usize,
}

impl Out {
    /// Writes `body` as `<name>.json`, unless it holds a secret.
    fn save(&mut self, name: &str, body: &str) -> bool {
        if self.secrets.iter().any(|s| body.contains(s.as_str())) {
            println!("{name}: REFUSED, the body holds a cookie value; not saved");
            return false;
        }
        fs::write(self.dir.join(format!("{name}.json")), body).expect("write the fixture");
        self.saved += 1;
        println!("{name}: saved ({} bytes)", body.len());
        true
    }
}

/// The raw body of one query.
async fn raw<Q: Query<BrowserToken>>(yt: &Ytm, query: &Q) -> Result<String, ytmapi_rs::Error> {
    yt.api().raw_json_query::<Q>(query).await
}

macro_rules! record {
    ($out:expr, $yt:expr, $name:literal, $query:expr) => {{
        let query = $query;
        match raw(&$yt, &query).await {
            Ok(body) => {
                $out.save($name, &body);
                // Parse the body again, offline, so the owner sees at once what ytmapi-rs cannot read.
                if let Err(e) = parse(body.clone(), &query) {
                    println!("{}: recorded, but ytmapi-rs does not parse it: {}", $name, e);
                }
                Some(body)
            }
            Err(e) => {
                println!("{}: request failed: {}", $name, e);
                None
            }
        }
    }};
}

#[tokio::main(flavor = "current_thread")]
async fn main() {
    let cookie = std::env::var("PRISM_YTM_COOKIE").unwrap_or_else(|_| {
        eprintln!("Set PRISM_YTM_COOKIE to the cookie value.");
        std::process::exit(2)
    });
    let yt = match Ytm::from_cookie(&cookie).await {
        Ok(y) => y,
        Err(e) => {
            eprintln!("Sign-in failed: {e}");
            std::process::exit(1)
        }
    };
    let dir = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/ytm");
    fs::create_dir_all(&dir).expect("create the fixtures directory");
    let mut out = Out {
        dir,
        secrets: secrets(&cookie),
        saved: 0,
    };
    if out.secrets.is_empty() {
        eprintln!("No SAPISID in the cookie: nothing to guard against, so nothing is checked.");
    }

    // Library.
    let playlists = ytmapi_rs::process_json::<_, ytmapi_rs::auth::BrowserToken>(
        record!(out, yt, "library_playlists", GetLibraryPlaylistsQuery).unwrap_or_default(),
        GetLibraryPlaylistsQuery,
    )
    .unwrap_or_default();
    let playlist_id = playlists
        .iter()
        .map(|p| p.playlist_id.get_raw().to_owned())
        .find(|id| id != "LM" && id != "SE")
        .unwrap_or_default();

    let liked = record!(
        out,
        yt,
        "liked_songs",
        GetPlaylistTracksQuery::new(PlaylistID::from_raw("LM"))
    );
    let video_id = liked
        .and_then(|b| {
            let v: Value = serde_json::from_str(&b).ok()?;
            first_video_id(&v)
        })
        .unwrap_or_default();

    record!(out, yt, "history", GetHistoryQuery);

    let albums_body = record!(out, yt, "library_albums", GetLibraryAlbumsQuery::default());
    let album_id = albums_body
        .and_then(|b| {
            ytmapi_rs::process_json::<_, ytmapi_rs::auth::BrowserToken>(
                b,
                GetLibraryAlbumsQuery::default(),
            )
            .ok()
        })
        .and_then(|a| a.first().map(|x| x.album_id.get_raw().to_owned()))
        .unwrap_or_default();

    let artists_body = record!(
        out,
        yt,
        "library_artists",
        GetLibraryArtistSubscriptionsQuery::default()
    );
    let (artist_id, artist_name) = artists_body
        .and_then(|b| {
            ytmapi_rs::process_json::<_, ytmapi_rs::auth::BrowserToken>(
                b,
                GetLibraryArtistSubscriptionsQuery::default(),
            )
            .ok()
        })
        .and_then(|a| {
            a.first()
                .map(|x| (x.channel_id.get_raw().to_owned(), x.name.clone()))
        })
        .unwrap_or_default();

    record!(
        out,
        yt,
        "library_uploads",
        GetLibraryUploadSongsQuery::default()
    );

    // Pages.
    if !playlist_id.is_empty() {
        record!(
            out,
            yt,
            "playlist",
            GetPlaylistTracksQuery::new(PlaylistID::from_raw(playlist_id.clone()))
        );
    }
    if !album_id.is_empty() {
        record!(
            out,
            yt,
            "album",
            GetAlbumQuery::new(AlbumID::from_raw(album_id.clone()))
        );
    }
    if !artist_id.is_empty() {
        record!(
            out,
            yt,
            "artist",
            GetArtistQuery::new(ArtistChannelID::from_raw(artist_id.clone()))
        );
    }

    // Search, one call per chip in design/search.md: All, Songs, Albums, Artists, Playlists, Podcasts.
    let search_query = std::env::var("PRISM_YTM_QUERY").unwrap_or_else(|_| artist_name.clone());
    if !search_query.is_empty() {
        record!(
            out,
            yt,
            "search_all",
            SearchQuery::<BasicSearch>::from(search_query.clone())
        );
        record!(
            out,
            yt,
            "search_songs",
            SearchQuery::new_filtered(search_query.clone(), SongsFilter)
        );
        record!(
            out,
            yt,
            "search_albums",
            SearchQuery::new_filtered(search_query.clone(), AlbumsFilter)
        );
        record!(
            out,
            yt,
            "search_artists",
            SearchQuery::new_filtered(search_query.clone(), ArtistsFilter)
        );
        record!(
            out,
            yt,
            "search_featured_playlists",
            SearchQuery::new_filtered(search_query.clone(), FeaturedPlaylistsFilter)
        );
        record!(
            out,
            yt,
            "search_community_playlists",
            SearchQuery::new_filtered(search_query.clone(), CommunityPlaylistsFilter)
        );
        record!(
            out,
            yt,
            "search_podcasts",
            SearchQuery::new_filtered(search_query.clone(), PodcastsFilter)
        );
        record!(
            out,
            yt,
            "search_suggestions",
            GetSearchSuggestionsQuery::new(search_query.clone())
        );
    }

    // Radio and lyrics.
    let mut lyrics_id = String::new();
    if !video_id.is_empty() {
        record!(
            out,
            yt,
            "watch_playlist",
            GetWatchPlaylistQuery::new_from_video_id(VideoID::from_raw(video_id.clone()))
        );
        let id_body = yt
            .api()
            .raw_json_query::<GetLyricsIDQuery>(GetLyricsIDQuery::new(VideoID::from_raw(
                video_id.clone(),
            )))
            .await;
        if let Ok(b) = id_body {
            if let Ok(id) = parse(
                b,
                &GetLyricsIDQuery::new(VideoID::from_raw(video_id.clone())),
            ) {
                lyrics_id = id.get_raw().to_owned();
            }
        }
        if !lyrics_id.is_empty() {
            record!(
                out,
                yt,
                "lyrics",
                GetLyricsQuery::new(LyricsID::from_raw(lyrics_id.clone()))
            );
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
    out.save(
        "ids",
        &serde_json::to_string_pretty(&ids).expect("ids serialise"),
    );
    println!("{} files saved in {}", out.saved, out.dir.display());
    println!("Home: not recorded, ytmapi-rs 0.3.4 has no Home query.");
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
