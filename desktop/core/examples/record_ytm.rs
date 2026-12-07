//! Records the owner's YouTube Music responses for the S0.4 tests (D-030), through Prism's own InnerTube port
//! (`ytm::client`), the same requests Android makes. The recordings stay on this PC: `core/tests/fixtures/ytm/` is
//! gitignored.
//!
//! In PowerShell, without the cookie landing in shell history:
//! `$env:PRISM_YTM_COOKIE = Read-Host -MaskInput; cargo run -p prism_core --example record_ytm`
//! Optional: `PRISM_YTM_QUERY` (the search text; default: the first followed artist's name), `PRISM_YTM_HL` and
//! `PRISM_YTM_GL` (the language and country; default `en` and `US`).
//!
//! Brand account: without these two the main Google account is read, and a brand account's library comes back empty.
//! `PRISM_YTM_DATASYNC_ID` is the value of `ytcfg.get('DATASYNC_ID')` on music.youtube.com ("brand||user" for a
//! brand account, "user||" for the main one). `PRISM_YTM_AUTHUSER` is the `X-Goog-AuthUser` request header (a number;
//! default 0). Set them the same way as the cookie, so they stay out of shell history:
//! `$env:PRISM_YTM_DATASYNC_ID = Read-Host -MaskInput` and `$env:PRISM_YTM_AUTHUSER = Read-Host -MaskInput`.
//! They are never printed, and the data sync id and each of its `||` parts (8 characters or more) join the secret
//! guard, so no saved body holds them.
//!
//! It saves raw response bodies only, exactly as returned: no request, no headers. It refuses a body that holds any
//! cookie value (8 characters or more, quoted or not, written literally or as JSON escapes it) and a body that is not
//! JSON; it neither saves nor uses a refused body. The others are still written, so a run with a refusal leaves a
//! partial set, and it ends non-zero listing what was refused, not written or missing, by name. A recording that needs
//! an id which could not be read is skipped, and the line says which `ids.json` key was missing. It needs SAPISID in the cookie. It prints only a name, a byte count and an item count,
//! or a fixed label per failure: never error text, the cookie or a request. Searches and suggestions go out without
//! the account, as on Android. Every file is staged in memory and written at the end.

use prism_core::ytm::client::{InnerTube, Locale, Session};
use prism_core::ytm::model::BrowseItem;
use prism_core::ytm::{read, req};
use serde_json::json;
use std::fs;
use std::path::PathBuf;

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

/// Adds the data sync id and each of its `||` parts, when 8 characters or more, to `out`.
fn add_sync_secrets(out: &mut Vec<String>, data_sync_id: &str) {
    let id = data_sync_id.trim();
    for cand in std::iter::once(id).chain(id.split("||").map(str::trim)) {
        if cand.len() >= 8 && !out.iter().any(|o| o == cand) {
            out.push(cand.to_owned());
        }
    }
}

/// True if `body` holds a secret as written, or in a string or key that JSON escaping hides (`\/`, `=` and every
/// other `\uXXXX` form): the parsed strings are compared too, so every way of escaping is covered.
fn holds_secret(secrets: &[String], body: &str) -> bool {
    if secrets.iter().any(|s| body.contains(s.as_str())) {
        return true;
    }
    fn walk(v: &serde_json::Value, secrets: &[String]) -> bool {
        let hit = |t: &str| secrets.iter().any(|s| t.contains(s.as_str()));
        match v {
            serde_json::Value::String(t) => hit(t),
            serde_json::Value::Array(a) => a.iter().any(|x| walk(x, secrets)),
            serde_json::Value::Object(m) => m.iter().any(|(k, x)| hit(k) || walk(x, secrets)),
            _ => false,
        }
    }
    serde_json::from_str::<serde_json::Value>(body).is_ok_and(|v| walk(&v, secrets))
}

/// Every file the recorder must produce: the 21 recordings and `ids.json`.
const NAMES: [&str; 22] = [
    "library_playlists",
    "liked_songs",
    "history",
    "library_albums",
    "library_artists",
    "library_track_artists",
    "library_uploads",
    "playlist",
    "album",
    "artist",
    "home",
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
    /// Bodies kept in memory and written together at the end. A refused body is not in it; the others are.
    staged: Vec<(String, String)>,
    /// Names refused because the body holds a cookie value.
    refused: Vec<String>,
    /// Names refused because the body is not JSON.
    not_json: Vec<String>,
}

impl Out {
    /// True if the body holds a secret. The name goes to the refused list; the body is dropped.
    fn refuse(&mut self, name: &str, body: &str) -> bool {
        if holds_secret(&self.secrets, body) {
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
        if read::read_json(&body).is_err() {
            println!("{name}: REFUSED, the body is not JSON; not used, not saved");
            self.not_json.push(name.to_owned());
            return None;
        }
        match items_in(name, &body) {
            Some(n) => println!("{name}: recorded ({} bytes, {n} items)", body.len()),
            None => println!("{name}: recorded ({} bytes)", body.len()),
        }
        self.staged.push((name.to_owned(), body.clone()));
        Some(body)
    }
}

/// How many items the reader for `name` finds in `body`; `None` where no reader of this slice reads it.
fn items_in(name: &str, body: &str) -> Option<usize> {
    let v = read::read_json(body).ok()?;
    Some(match name {
        "library_playlists" => read::library_page(&v).items.len(),
        "liked_songs" | "playlist" => read::playlist_songs(&v).items.len(),
        "history" => read::songs(&v).len(),
        "library_albums" => read::library_albums(&v).len(),
        "library_artists" | "library_track_artists" => read::library_artists(&v).len(),
        "library_uploads" => read::uploads(&v).items.len(),
        "search_all" => {
            let t = read::search_top(&v);
            t.songs.len() + usize::from(t.card.is_some())
        }
        "search_songs"
        | "search_albums"
        | "search_artists"
        | "search_featured_playlists"
        | "search_community_playlists"
        | "search_podcasts" => read::search(&v).items.len(),
        "search_suggestions" => read::suggestions(&v).texts.len(),
        _ => return None,
    })
}

/// One request: asks, refuses a body with a secret, stages it. Prints a fixed label on failure, never the error text.
async fn fetch(
    out: &mut Out,
    yt: &InnerTube,
    name: &str,
    request: &req::Request,
    anonymous: bool,
) -> Option<String> {
    let got = if anonymous {
        yt.post_anonymous_raw(request).await
    } else {
        yt.post_raw(request).await
    };
    let Ok(body) = got else {
        println!("{name}: request failed (no detail printed)");
        return None;
    };
    out.stage(name, body)
}

/// A recording that needs an id which could not be read: names the `ids.json` key, never its value.
fn skipped(name: &str, key: &str) {
    println!("{name}: skipped, no `{key}` could be read");
}

fn is_user_playlist(id: &str) -> bool {
    id.starts_with("PL") || id.starts_with("OLAK")
}

#[tokio::main(flavor = "current_thread")]
async fn main() {
    let cookie = std::env::var("PRISM_YTM_COOKIE").unwrap_or_else(|_| {
        eprintln!("Set PRISM_YTM_COOKIE to the cookie value without echoing it, in PowerShell:");
        eprintln!("  $env:PRISM_YTM_COOKIE = Read-Host -MaskInput");
        std::process::exit(2)
    });
    let data_sync_id = std::env::var("PRISM_YTM_DATASYNC_ID")
        .unwrap_or_default()
        .trim()
        .to_owned();
    let auth_user = match std::env::var("PRISM_YTM_AUTHUSER") {
        Ok(v) if !v.trim().is_empty() => v.trim().parse::<u32>().unwrap_or_else(|_| {
            eprintln!("PRISM_YTM_AUTHUSER must be a number (no value printed).");
            std::process::exit(2)
        }),
        _ => 0,
    };
    let mut secrets = secrets(&cookie);
    add_sync_secrets(&mut secrets, &data_sync_id);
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
    let hl = std::env::var("PRISM_YTM_HL").unwrap_or_else(|_| "en".into());
    let gl = std::env::var("PRISM_YTM_GL").unwrap_or_else(|_| "US".into());
    let yt = InnerTube::new(
        Some(Session {
            cookie,
            visitor_data: String::new(),
            data_sync_id,
            auth_user,
        }),
        Locale::new(&hl, &gl),
    );
    let dir = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/ytm");
    let mut out = Out {
        dir,
        secrets,
        staged: Vec::new(),
        refused: Vec::new(),
        not_json: Vec::new(),
    };
    let parsed = |body: Option<String>| body.and_then(|b| read::read_json(&b).ok());

    // Library.
    let body = fetch(
        &mut out,
        &yt,
        "library_playlists",
        &req::browse("FEmusic_liked_playlists", None),
        false,
    )
    .await;
    let playlist_id = parsed(body)
        .map(|v| {
            read::library_page(&v)
                .items
                .iter()
                .filter(|i| matches!(i, BrowseItem::Playlist { .. }))
                .map(|i| i.id().to_owned())
                .find(|id| is_user_playlist(id))
                .unwrap_or_default()
        })
        .unwrap_or_default();

    let body = fetch(
        &mut out,
        &yt,
        "liked_songs",
        &req::browse("VLLM", None),
        false,
    )
    .await;
    let video_id = parsed(body)
        .and_then(|v| read::playlist_songs(&v).items.first().map(|s| s.id.clone()))
        .unwrap_or_default();

    fetch(
        &mut out,
        &yt,
        "history",
        &req::browse("FEmusic_history", None),
        false,
    )
    .await;

    let body = fetch(
        &mut out,
        &yt,
        "library_albums",
        &req::browse("FEmusic_liked_albums", None),
        false,
    )
    .await;
    let album_id = parsed(body)
        .and_then(|v| {
            read::library_albums(&v)
                .iter()
                .find(|i| matches!(i, BrowseItem::Album { .. }))
                .map(|i| i.id().to_owned())
        })
        .unwrap_or_default();

    let body = fetch(
        &mut out,
        &yt,
        "library_artists",
        &req::browse("FEmusic_library_corpus_artists", None),
        false,
    )
    .await;
    let (artist_id, artist_name) = parsed(body)
        .and_then(|v| {
            read::library_artists(&v)
                .iter()
                .find(|i| matches!(i, BrowseItem::Artist { .. }))
                .map(|i| (i.id().to_owned(), i.title().to_owned()))
        })
        .unwrap_or_default();

    fetch(
        &mut out,
        &yt,
        "library_track_artists",
        &req::browse("FEmusic_library_corpus_track_artists", None),
        false,
    )
    .await;
    fetch(
        &mut out,
        &yt,
        "library_uploads",
        &req::browse("FEmusic_library_privately_owned_tracks", None),
        false,
    )
    .await;

    // Pages and Home.
    if playlist_id.is_empty() {
        skipped("playlist", "playlist_id");
    } else {
        let id = format!("VL{playlist_id}");
        fetch(&mut out, &yt, "playlist", &req::browse(&id, None), false).await;
    }
    if album_id.is_empty() {
        skipped("album", "album_id");
    } else {
        fetch(&mut out, &yt, "album", &req::browse(&album_id, None), false).await;
    }
    if artist_id.is_empty() {
        skipped("artist", "artist_channel_id");
    } else {
        fetch(
            &mut out,
            &yt,
            "artist",
            &req::browse(&artist_id, None),
            false,
        )
        .await;
    }
    fetch(
        &mut out,
        &yt,
        "home",
        &req::browse("FEmusic_home", None),
        false,
    )
    .await;

    // Search, one call per chip in design/search.md: All, Songs, Albums, Artists, Playlists, Podcasts. Without the account.
    let search_query = std::env::var("PRISM_YTM_QUERY").unwrap_or_else(|_| artist_name.clone());
    if search_query.is_empty() {
        for name in [
            "search_all",
            "search_songs",
            "search_albums",
            "search_artists",
            "search_featured_playlists",
            "search_community_playlists",
            "search_podcasts",
            "search_suggestions",
        ] {
            skipped(name, "search_query");
        }
    } else {
        use req::SearchFilter::*;
        for (name, filter) in [
            ("search_all", Top),
            ("search_songs", Songs),
            ("search_albums", Albums),
            ("search_artists", Artists),
            ("search_featured_playlists", FeaturedPlaylists),
            ("search_community_playlists", Playlists),
            ("search_podcasts", Podcasts),
        ] {
            fetch(
                &mut out,
                &yt,
                name,
                &req::search(&search_query, filter),
                true,
            )
            .await;
        }
        fetch(
            &mut out,
            &yt,
            "search_suggestions",
            &req::suggestions(&search_query),
            true,
        )
        .await;
    }

    // Radio and lyrics.
    let mut lyrics_id = String::new();
    if video_id.is_empty() {
        skipped("watch_playlist", "video_id");
        skipped("lyrics", "video_id");
    } else {
        let radio = format!("RDAMVM{video_id}");
        let body = fetch(
            &mut out,
            &yt,
            "watch_playlist",
            &req::next(Some(&video_id), Some(&radio), None, None),
            false,
        )
        .await;
        if let Some(id) = parsed(body).and_then(|v| read::lyrics_browse_id(&v)) {
            lyrics_id = id;
        } else {
            skipped("lyrics", "lyrics_id");
        }
        if !lyrics_id.is_empty() {
            fetch(
                &mut out,
                &yt,
                "lyrics",
                &req::browse(&lyrics_id, None),
                false,
            )
            .await;
        }
    }

    let ids = json!({
        "playlist_id": playlist_id,
        "album_id": album_id,
        "artist_channel_id": artist_id,
        "artist_name": artist_name,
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
    // `library_uploads` may hold nothing: the owner's account has no uploads. The file is still written.
    if !out.refused.is_empty()
        || !out.not_json.is_empty()
        || !write_failed.is_empty()
        || !missing.is_empty()
    {
        eprintln!("Refused (cookie value in body): {:?}", out.refused);
        eprintln!("Refused (body is not JSON): {:?}", out.not_json);
        eprintln!("Write failed: {write_failed:?}");
        eprintln!("Missing of the 22: {missing:?}");
        std::process::exit(1)
    }
}
