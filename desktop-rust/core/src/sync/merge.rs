//! A bundle merged into the PC's database, a port of the phone's `BringOver.merge` and `PrismLibrary.mergeFrom`: it only
//! adds. Likes and plays join the PC's by song and time (the same play twice is one play), preferences the PC has stay
//! as they are, playlists join by id (one on both keeps the copy changed last), and nothing the PC has is wiped.
//! Bringing again changes nothing that came the first time. The phone's own files (`local:` songs) never come.

use crate::db::{Db, DbError};
use crate::link::peer::cut;
use crate::sync::bundle::{ArtistRef, BringContent, BringSong, LibSong, LibraryFile};
use crate::ytm::model::Song;
use regex::Regex;
use rusqlite::{OptionalExtension, Transaction, TransactionBehavior, params};
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use std::sync::LazyLock;

/// The saved preferences that come along.
pub const PREFS_STORES: &[&str] = &[
    "artist_prefs",
    "song_versions",
    "lyric_offsets",
    "best_part_mine",
    "exclusions",
    "dislikes",
];
pub const MAX_KEYS: usize = 50_000;
pub const MAX_KEY: usize = 300;
pub const MAX_VALUE: usize = 200_000;
/// The most playlists, albums, saved playlists or folders one bundle brings.
pub const MAX_BROUGHT: usize = 5_000;
/// The most songs of one playlist.
pub const MAX_SONGS: usize = 20_000;
/// The most history songs and plays one bundle brings: the rest is ignored, so one merge stays short.
const MAX_HISTORY_SONGS: usize = 50_000;
const MAX_PLAYS: usize = 200_000;
/// The longest id kept, in UTF-16 units; playlist ids may be longer.
const MAX_ID: usize = 80;
const MAX_PLAYLIST_ID: usize = 120;

pub(crate) const UNKNOWN_ARTIST: &str = "Unknown artist";
const LOCAL_PREFIX: &str = "local:";
pub(crate) const PRISM_PREFIX: &str = "prism:";
const IMAGE_HOSTS: &[&str] = &[".googleusercontent.com", ".ggpht.com", ".ytimg.com"];

static VIDEO_ID: LazyLock<Regex> =
    LazyLock::new(|| Regex::new("^[A-Za-z0-9_-]{11}$").expect("a valid pattern"));

/// Preferences that hold a list: the two sides' lists are joined rather than one kept.
fn list_keys(store: &str) -> &'static [&'static str] {
    match store {
        "artist_prefs" => &["favorites"],
        "exclusions" => &["artists", "playlists", "songs"],
        "dislikes" => &["ids"],
        _ => &[],
    }
}

/// What a merge added, as the phone counts it.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct BringMerged {
    pub songs: usize,
    pub likes: usize,
    pub plays: usize,
    pub prefs: usize,
    pub playlists: usize,
    pub albums: usize,
}

/// A `songs` row.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct SongRow {
    pub id: String,
    pub title: String,
    pub artist_name: String,
    pub artist_id: Option<String>,
    pub album_title: Option<String>,
    pub album_id: Option<String>,
    pub duration_sec: i32,
    pub thumbnail: Option<String>,
    pub is_video: bool,
    pub primary_artist: String,
    pub artists_json: Option<String>,
}

/// A brought song as it may come in, with its like.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct CleanSong {
    #[serde(flatten)]
    pub row: SongRow,
    pub liked: bool,
    pub liked_at: i64,
}

/// A saved preference's value, typed.
#[derive(Debug, Clone, PartialEq)]
pub enum Typed {
    Bool(bool),
    Int(i32),
    Long(i64),
    Float(f32),
    Str(String),
    Set(Vec<String>),
}

/// Java's `Float.parseFloat` for what Prism writes: decimal, `NaN` and `Infinity` with a sign, one trailing `f`, `F`,
/// `d` or `D`. Hex floats are refused.
fn java_float(t: &str) -> Option<f32> {
    let unsigned = t.strip_prefix(['+', '-']).unwrap_or(t);
    if unsigned == "NaN" || unsigned == "Infinity" {
        return t.parse().ok();
    }
    let t = t.strip_suffix(['f', 'F', 'd', 'D']).unwrap_or(t);
    let unsigned = t.strip_prefix(['+', '-']).unwrap_or(t);
    if !unsigned
        .bytes()
        .all(|b| b.is_ascii_digit() || matches!(b, b'.' | b'e' | b'E' | b'+' | b'-'))
    {
        return None;
    }
    t.parse().ok()
}

/// A typed value read back (`BringOver.decode`); `None` for one that is not kept.
pub fn decode(v: &str) -> Option<Typed> {
    if let Some(t) = v.strip_prefix("b:") {
        return match t {
            "true" => Some(Typed::Bool(true)),
            "false" => Some(Typed::Bool(false)),
            _ => None,
        };
    }
    if let Some(t) = v.strip_prefix("i:") {
        return t.parse().ok().map(Typed::Int);
    }
    if let Some(t) = v.strip_prefix("l:") {
        return t.parse().ok().map(Typed::Long);
    }
    if let Some(t) = v.strip_prefix("f:") {
        return java_float(t).map(Typed::Float);
    }
    if let Some(t) = v.strip_prefix("ss:") {
        let all: Vec<String> = serde_json::from_str(t).ok()?;
        let mut seen = HashSet::new();
        return Some(Typed::Set(
            all.into_iter().filter(|s| seen.insert(s.clone())).collect(),
        ));
    }
    v.strip_prefix("s:").map(|t| Typed::Str(t.into()))
}

fn units(text: &str) -> usize {
    text.encode_utf16().count()
}

fn is_blank(text: &str) -> bool {
    text.chars().all(char::is_whitespace)
}

/// A song's artists: its `artists_json`, else its display text split up again.
pub fn artists_of(row: &BringSong) -> Vec<ArtistRef> {
    if let Some(list) = row
        .artists_json
        .as_deref()
        .and_then(|j| serde_json::from_str::<Vec<ArtistRef>>(j).ok())
    {
        return list;
    }
    if row.artist_name == UNKNOWN_ARTIST && row.artist_id.is_none() {
        return Vec::new();
    }
    row.artist_name
        .split(", ")
        .filter(|n| !is_blank(n))
        .enumerate()
        .map(|(i, n)| ArtistRef {
            name: n.into(),
            id: if i == 0 { row.artist_id.clone() } else { None },
        })
        .collect()
}

/// [t] when it is a picture on one of YouTube's own image hosts, over HTTPS. The host is read as a browser reads it;
/// a backslash, which a browser reads as `/`, is refused.
pub fn from_peer_thumbnail(t: &str) -> Option<String> {
    if !t.starts_with("https://") || t.contains('\\') {
        return None;
    }
    let url = url::Url::parse(t).ok()?;
    let host = url.host_str()?.to_lowercase();
    IMAGE_HOSTS
        .iter()
        .any(|s| host.ends_with(s))
        .then(|| t.to_string())
}

/// A song from another device made safe (`fromPeer`), as a `songs` row (`toEntity`).
fn peer_row(
    id: &str,
    title: &str,
    artists: &[ArtistRef],
    album: Option<(&str, Option<&str>)>,
    duration_sec: i32,
    thumbnail: Option<&str>,
    is_video: bool,
) -> Option<SongRow> {
    if !VIDEO_ID.is_match(id) {
        return None;
    }
    let artists: Vec<ArtistRef> = artists
        .iter()
        .take(10)
        .map(|a| ArtistRef {
            name: cut(&a.name, 200).into(),
            id: a.id.as_deref().map(|i| cut(i, MAX_ID).into()),
        })
        .collect();
    let names = artists
        .iter()
        .map(|a| a.name.as_str())
        .collect::<Vec<_>>()
        .join(", ");
    Some(SongRow {
        id: id.into(),
        title: cut(title, 300).into(),
        artist_name: if is_blank(&names) {
            UNKNOWN_ARTIST.into()
        } else {
            names
        },
        artist_id: artists.first().and_then(|a| a.id.clone()),
        album_title: album.map(|(t, _)| cut(t, 300).into()),
        album_id: album.and_then(|(_, id)| id.map(|i| cut(i, MAX_ID).into())),
        duration_sec: duration_sec.max(0),
        thumbnail: thumbnail.and_then(from_peer_thumbnail),
        is_video,
        primary_artist: artists.first().map(|a| a.name.clone()).unwrap_or_default(),
        artists_json: Some(serde_json::to_string(&artists).expect("artists are JSON")),
    })
}

/// A brought song as it may come in (`clean`): a YouTube song only, its text cut to size, its picture from YouTube's
/// hosts.
pub fn clean_song(s: &BringSong) -> Option<CleanSong> {
    let row = peer_row(
        &s.id,
        &s.title,
        &artists_of(s),
        s.album_title.as_deref().map(|t| (t, s.album_id.as_deref())),
        s.duration_sec,
        s.thumbnail.as_deref(),
        s.is_video,
    )?;
    Some(CleanSong {
        row,
        liked: s.liked,
        liked_at: if s.liked { s.liked_at.max(0) } else { 0 },
    })
}

/// A playlist's song as it may come in.
pub fn clean_lib_song(s: &LibSong) -> Option<SongRow> {
    peer_row(
        &s.id,
        &s.title,
        &s.artists,
        s.album
            .as_ref()
            .map(|a| (a.title.as_str(), a.id.as_deref())),
        s.duration_sec,
        s.thumbnail.as_deref(),
        s.is_video,
    )
}

/// A song of YouTube Music as the `songs` table holds it, checked and cut as a brought one is.
pub(crate) fn row_of(s: &Song) -> Option<SongRow> {
    let artists = s.artists.iter().map(|a| ArtistRef {
        name: a.name.clone(),
        id: a.id.clone(),
    });
    peer_row(
        &s.id,
        &s.title,
        &artists.collect::<Vec<_>>(),
        s.album
            .as_ref()
            .map(|a| (a.title.as_str(), a.id.as_deref())),
        s.duration_sec.try_into().unwrap_or(i32::MAX),
        s.thumbnail.as_deref(),
        s.is_video,
    )
}

#[derive(Deserialize, Serialize)]
pub(crate) struct Favorite {
    pub id: String,
    pub name: String,
    #[serde(default)]
    pub thumbnail: Option<String>,
    #[serde(default)]
    pub at: i64,
}

#[derive(Deserialize, Serialize)]
pub(crate) struct Excluded {
    pub id: String,
    pub name: String,
    #[serde(default)]
    thumbnail: Option<String>,
}

/// The JSON list in an `s:` value.
pub(crate) fn str_list<T: for<'de> Deserialize<'de>>(v: Option<&str>) -> Option<Vec<T>> {
    match decode(v?)? {
        Typed::Str(t) => serde_json::from_str(&t).ok(),
        _ => None,
    }
}

/// The starred artists, the one starred last first (`ArtistPrefs.favorites`).
pub(crate) fn favorites(db: &Db) -> Result<Vec<Favorite>, DbError> {
    let kept = pref(db, "artist_prefs", "favorites")?;
    Ok(str_list(kept.as_deref()).unwrap_or_default())
}

/// A live preference's stored value.
pub(crate) fn pref(db: &Db, store: &str, key: &str) -> Result<Option<String>, DbError> {
    Ok(db
        .conn()
        .prepare_cached("SELECT value FROM prefs WHERE store = ?1 AND key = ?2 AND deleted = 0")?
        .query_row([store, key], |r| r.get(0))
        .optional()?)
}

/// Kotlin's `equals(ignoreCase = true)`.
pub(crate) fn same_ignoring_case(a: &str, b: &str) -> bool {
    fn one(c: char, mut it: impl ExactSizeIterator<Item = char>) -> char {
        if it.len() == 1 {
            it.next().unwrap_or(c)
        } else {
            c
        }
    }
    let upper = |c: char| one(c, c.to_uppercase());
    let lower = |c: char| one(c, c.to_lowercase());
    units(a) == units(b)
        && a.chars().count() == b.chars().count()
        && a.chars()
            .zip(b.chars())
            .all(|(x, y)| x == y || upper(x) == upper(y) || lower(upper(x)) == lower(upper(y)))
}

/// The PC's entries, then the brought ones while the value stays within [MAX_VALUE], each whole: an entry that does not
/// fit is skipped, so the value is always a valid list. `None` when nothing new fits, or the PC's own already pass it.
fn fit<T: Serialize>(tag: &str, own: Vec<T>, add: Vec<T>) -> Option<Vec<T>> {
    let mut size = units(tag) + units(&serde_json::to_string(&own).ok()?);
    if size > MAX_VALUE {
        return None;
    }
    let mut all = own;
    let had = all.len();
    for e in add {
        let more = units(&serde_json::to_string(&e).ok()?) + usize::from(!all.is_empty());
        if size + more <= MAX_VALUE {
            size += more;
            all.push(e);
        }
    }
    (all.len() > had).then_some(all)
}

/// A list preference joined: the PC's entries, then the phone's it doesn't have. `None` when nothing is new.
fn join_lists(name: &str, key: &str, mine: Option<&str>, theirs: &str) -> Option<String> {
    match name {
        "artist_prefs" => {
            let a: Vec<Favorite> = str_list(mine).unwrap_or_default();
            let b: Vec<Favorite> = str_list(Some(theirs))?;
            let mut have: HashSet<String> = a.iter().map(|f| f.id.clone()).collect();
            let add: Vec<Favorite> = b
                .into_iter()
                .filter(|f| {
                    !is_blank(&f.id) && units(&f.id) <= MAX_KEY && have.insert(f.id.clone())
                })
                .map(|f| Favorite {
                    name: cut(&f.name, 200).into(),
                    thumbnail: f.thumbnail.as_deref().and_then(from_peer_thumbnail),
                    ..f
                })
                .collect();
            let mut all = fit("s:", a, add)?;
            all.sort_by_key(|f| std::cmp::Reverse(f.at));
            Some(format!("s:{}", serde_json::to_string(&all).ok()?))
        }
        "exclusions" => {
            let a: Vec<Excluded> = str_list(mine).unwrap_or_default();
            let b: Vec<Excluded> = str_list(Some(theirs))?;
            let mut ids = HashSet::new();
            let add: Vec<Excluded> = b
                .into_iter()
                .filter(|e| {
                    units(&e.id) <= MAX_KEY
                        && !a.iter().any(|m| {
                            m.id == e.id
                                || (key == "artists" && same_ignoring_case(&m.name, &e.name))
                        })
                })
                .filter(|e| ids.insert(e.id.clone()))
                .map(|e| Excluded {
                    name: cut(&e.name, 200).into(),
                    ..e
                })
                .collect();
            let all = fit("s:", a, add)?;
            Some(format!("s:{}", serde_json::to_string(&all).ok()?))
        }
        "dislikes" => {
            let a = match mine.and_then(decode) {
                Some(Typed::Set(a)) => a,
                _ => Vec::new(),
            };
            let Some(Typed::Set(b)) = decode(theirs) else {
                return None;
            };
            let have: HashSet<&String> = a.iter().collect();
            let new: Vec<String> = b
                .into_iter()
                .filter(|id| VIDEO_ID.is_match(id) && !have.contains(id))
                .collect();
            let all = fit("ss:", a, new)?;
            Some(format!("ss:{}", serde_json::to_string(&all).ok()?))
        }
        _ => None,
    }
}

/// The values to write into the PC's [name] preferences ([mine], its live rows) from the phone's [theirs]: keys the PC
/// doesn't have, and lists joined. Anything malformed, too long or of a file on the phone is left out.
pub fn merge_prefs(
    name: &str,
    mine: &[(String, String)],
    theirs: &[(String, String)],
) -> Vec<(String, String)> {
    if !PREFS_STORES.contains(&name) {
        return Vec::new();
    }
    let mine: HashMap<&str, &str> = mine.iter().map(|(k, v)| (k.as_str(), v.as_str())).collect();
    let lists = list_keys(name);
    let mut out = Vec::new();
    for (k, v) in theirs.iter().take(MAX_KEYS) {
        if is_blank(k) || units(k) > MAX_KEY || units(v) > MAX_VALUE || k.starts_with(LOCAL_PREFIX)
        {
            continue;
        }
        if decode(v).is_none() {
            continue;
        }
        if lists.contains(&k.as_str()) {
            if let Some(joined) = join_lists(name, k, mine.get(k.as_str()).copied(), v) {
                out.push((k.clone(), joined));
            }
        } else if !mine.contains_key(k.as_str()) {
            out.push((k.clone(), v.clone()));
        }
    }
    out
}

/// A playlist's browse id (`VLPL…`) and its plain id (`PL…`) are the same playlist.
pub fn same_playlist(a: &str, b: &str) -> bool {
    a.strip_prefix("VL").unwrap_or(a) == b.strip_prefix("VL").unwrap_or(b)
}

/// [row] into `songs`: inserted when missing (true), else only its empty details filled.
pub(crate) fn put_song(tx: &Transaction, row: &SongRow) -> Result<bool, DbError> {
    let mine: Option<(Option<String>, String, Option<String>)> = tx
        .prepare_cached("SELECT thumbnail, primary_artist, artists_json FROM songs WHERE id = ?1")?
        .query_row([&row.id], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))
        .optional()?;
    let Some((thumbnail, primary, artists)) = mine else {
        tx.prepare_cached(
            "INSERT INTO songs (id, title, artist_name, artist_id, album_title, album_id, duration_sec, thumbnail, \
             is_video, primary_artist, artists_json) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11)",
        )?
        .execute(params![
                row.id,
                row.title,
                row.artist_name,
                row.artist_id,
                row.album_title,
                row.album_id,
                row.duration_sec,
                row.thumbnail,
                row.is_video,
                row.primary_artist,
            row.artists_json
        ])?;
        return Ok(true);
    };
    let new_thumbnail = thumbnail.clone().or_else(|| row.thumbnail.clone());
    let new_primary = if is_blank(&primary) {
        row.primary_artist.clone()
    } else {
        primary.clone()
    };
    let new_artists = artists.clone().or_else(|| row.artists_json.clone());
    if (&new_thumbnail, &new_primary, &new_artists) != (&thumbnail, &primary, &artists) {
        tx.prepare_cached(
            "UPDATE songs SET thumbnail = ?2, primary_artist = ?3, artists_json = ?4 WHERE id = ?1",
        )?
        .execute(params![row.id, new_thumbnail, new_primary, new_artists])?;
    }
    Ok(false)
}

/// Merges [content] into [db], all of it or none, every row written stamped [now_ms]. What was added.
pub fn merge(db: &mut Db, content: &BringContent, now_ms: i64) -> Result<BringMerged, DbError> {
    let tx = db
        .conn_mut()
        .transaction_with_behavior(TransactionBehavior::Immediate)?;
    let mut m = BringMerged::default();

    // Songs and likes.
    let mut kept = HashSet::new();
    for s in content
        .history
        .songs
        .iter()
        .take(MAX_HISTORY_SONGS)
        .filter_map(clean_song)
    {
        if !kept.insert(s.row.id.clone()) {
            continue;
        }
        if put_song(&tx, &s.row)? {
            m.songs += 1;
        }
        if !s.liked {
            continue;
        }
        let have: Option<(i64, bool)> = tx
            .prepare_cached("SELECT liked_at, deleted FROM likes WHERE song_id = ?1")?
            .query_row([&s.row.id], |r| Ok((r.get(0)?, r.get(1)?)))
            .optional()?;
        match have {
            // A like removed here stays removed (D-040).
            Some((_, true)) => {}
            None => {
                tx.prepare_cached(
                    "INSERT INTO likes (song_id, liked_at, changed_at, deleted) VALUES (?1, ?2, ?3, 0)",
                )?
                .execute(params![s.row.id, s.liked_at, now_ms])?;
                m.likes += 1;
            }
            Some((at, false)) => {
                let earliest = [at, s.liked_at]
                    .into_iter()
                    .filter(|t| *t > 0)
                    .min()
                    .unwrap_or(0);
                if earliest != at {
                    tx.prepare_cached(
                        "UPDATE likes SET liked_at = ?2, changed_at = ?3 WHERE song_id = ?1",
                    )?
                    .execute(params![s.row.id, earliest, now_ms])?;
                }
            }
        }
    }

    // Plays: the same play twice is one play.
    for p in content.history.plays.iter().take(MAX_PLAYS) {
        if !kept.contains(&p.song_id) || p.timestamp <= 0 {
            continue;
        }
        m.plays += tx
            .prepare_cached(
                "INSERT OR IGNORE INTO plays (song_id, played_at, played_ms, source, excluded, changed_at, deleted) \
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, 0)",
            )?
            .execute(params![
                p.song_id,
                p.timestamp,
                p.played_ms.clamp(0, 86_400_000),
                p.source.as_deref().map(|t| cut(t, 80)),
                p.excluded,
                now_ms
            ])?;
    }

    // Genres are decoded, not stored (D-037).

    // Preferences.
    for store in content
        .prefs
        .iter()
        .filter(|p| PREFS_STORES.contains(&p.name.as_str()))
    {
        let mine: Vec<(String, String)> = tx
            .prepare("SELECT key, value FROM prefs WHERE store = ?1 AND deleted = 0")?
            .query_map([&store.name], |r| Ok((r.get(0)?, r.get(1)?)))?
            .collect::<Result<_, _>>()?;
        // A key removed here stays removed (D-040).
        let removed: HashSet<String> = tx
            .prepare("SELECT key FROM prefs WHERE store = ?1 AND deleted != 0")?
            .query_map([&store.name], |r| r.get(0))?
            .collect::<Result<_, _>>()?;
        for (k, v) in merge_prefs(&store.name, &mine, &store.values) {
            if removed.contains(&k) {
                continue;
            }
            put_pref(&tx, &store.name, &k, &v, now_ms)?;
            m.prefs += 1;
        }
    }

    // The library, when it reads.
    if let Some(lib) = content
        .library
        .as_deref()
        .and_then(|t| serde_json::from_str::<LibraryFile>(t).ok())
    {
        let (lists, albums) = merge_library(&tx, &lib, now_ms)?;
        m.playlists = lists;
        m.albums = albums;
    }

    // The Look, applied later by the Looks (D-039).
    if let Some(code) = &content.look {
        tx.execute(
            "INSERT INTO prefs (store, key, value, changed_at, deleted) VALUES ('looks', 'brought', ?1, ?2, 0) \
             ON CONFLICT (store, key) DO UPDATE SET value = excluded.value, changed_at = excluded.changed_at, \
             deleted = 0 WHERE value != excluded.value OR deleted != 0",
            params![format!("s:{code}"), now_ms],
        )?;
    }

    tx.commit()?;
    Ok(m)
}

pub(crate) fn put_pref(
    tx: &rusqlite::Connection,
    store: &str,
    key: &str,
    value: &str,
    now_ms: i64,
) -> Result<(), DbError> {
    tx.execute(
        "INSERT INTO prefs (store, key, value, changed_at, deleted) VALUES (?1, ?2, ?3, ?4, 0) \
         ON CONFLICT (store, key) DO UPDATE SET value = excluded.value, changed_at = excluded.changed_at, deleted = 0",
        params![store, key, value, now_ms],
    )?;
    Ok(())
}

/// Playlists, saved albums and playlists, folders (`PrismLibrary.mergeFrom`): how many playlists and albums came.
fn merge_library(
    tx: &Transaction,
    lib: &LibraryFile,
    now_ms: i64,
) -> Result<(usize, usize), DbError> {
    let mut lists = 0;
    for l in lib.lists.iter().take(MAX_BROUGHT) {
        if !l.id.starts_with(PRISM_PREFIX) || units(&l.id) > MAX_ID {
            continue;
        }
        let have: Option<(i64, bool)> = tx
            .query_row(
                "SELECT updated_at, deleted FROM playlists WHERE id = ?1",
                [&l.id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?;
        // A playlist removed here stays removed (D-040); a live one changed as late stays as it is.
        if have.is_some_and(|(at, deleted)| deleted || at >= l.updated_at) {
            continue;
        }
        let smart = l
            .smart
            .as_ref()
            .map(|s| cut(&serde_json::to_string(s).expect("JSON"), MAX_VALUE).to_string());
        tx.execute(
            "INSERT INTO playlists (id, title, description, smart_json, created_at, updated_at, changed_at, deleted) \
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, 0) ON CONFLICT (id) DO UPDATE SET title = excluded.title, \
             description = excluded.description, smart_json = excluded.smart_json, created_at = excluded.created_at, \
             updated_at = excluded.updated_at, changed_at = excluded.changed_at",
            params![
                l.id,
                cut(&l.title, 200),
                cut(&l.description, 2_000),
                smart,
                l.created_at,
                l.updated_at,
                now_ms
            ],
        )?;
        tx.execute("DELETE FROM playlist_songs WHERE playlist_id = ?1", [&l.id])?;
        let mut seen = HashSet::new();
        let songs = l
            .songs
            .iter()
            .filter(|s| !s.id.starts_with(LOCAL_PREFIX))
            .filter_map(clean_lib_song)
            .filter(|s| seen.insert(s.id.clone()))
            .take(MAX_SONGS);
        for (i, row) in songs.enumerate() {
            put_song(tx, &row)?;
            tx.execute(
                "INSERT INTO playlist_songs (playlist_id, position, song_id) VALUES (?1, ?2, ?3)",
                params![l.id, i as i64, row.id],
            )?;
        }
        if have.is_none() {
            lists += 1;
        }
    }

    let mut albums = 0;
    for a in lib.albums.iter().take(MAX_BROUGHT) {
        if units(&a.id) > MAX_ID {
            continue;
        }
        // One here, live or removed (D-040), stays as it is.
        let have: bool = tx.query_row(
            "SELECT EXISTS (SELECT 1 FROM saved_albums WHERE id = ?1)",
            [&a.id],
            |r| r.get(0),
        )?;
        if have {
            continue;
        }
        tx.execute(
            "INSERT INTO saved_albums (id, title, subtitle, thumbnail, playlist_id, saved_at, changed_at, deleted) \
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, 0)",
            params![
                a.id,
                cut(&a.title, 300),
                cut(&a.subtitle, 300),
                a.thumbnail.as_deref().and_then(from_peer_thumbnail),
                a.playlist_id.as_deref().map(|p| cut(p, MAX_PLAYLIST_ID)),
                a.saved_at,
                now_ms
            ],
        )?;
        albums += 1;
    }

    // One here, live or removed (D-040), stays as it is.
    let mut saved: Vec<String> = tx
        .prepare("SELECT id FROM saved_playlists")?
        .query_map([], |r| r.get(0))?
        .collect::<Result<_, _>>()?;
    for p in lib.playlists.iter().take(MAX_BROUGHT) {
        if units(&p.id) > MAX_PLAYLIST_ID || saved.iter().any(|s| same_playlist(s, &p.id)) {
            continue;
        }
        tx.execute(
            "INSERT INTO saved_playlists (id, title, subtitle, thumbnail, saved_at, changed_at, deleted) \
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, 0)",
            params![
                p.id,
                cut(&p.title, 300),
                cut(&p.subtitle, 300),
                p.thumbnail.as_deref().and_then(from_peer_thumbnail),
                p.saved_at,
                now_ms
            ],
        )?;
        saved.push(p.id.clone());
    }

    // A playlist sits in one folder at most: one already in a folder here stays where it is.
    let mut placed: Vec<String> = tx
        .prepare(
            "SELECT fp.playlist_id FROM folder_playlists fp JOIN folders f ON f.id = fp.folder_id \
             WHERE f.deleted = 0",
        )?
        .query_map([], |r| r.get(0))?
        .collect::<Result<_, _>>()?;
    for f in lib.folders.iter().take(MAX_BROUGHT) {
        if units(&f.id) > MAX_ID {
            continue;
        }
        let deleted: Option<bool> = tx
            .query_row("SELECT deleted FROM folders WHERE id = ?1", [&f.id], |r| {
                r.get(0)
            })
            .optional()?;
        // A folder removed here stays removed, and empty of the bundle's playlists (D-040).
        if deleted == Some(true) {
            continue;
        }
        // A playlist listed twice is written once: `folder_playlists` has one row per list.
        let mut fresh: Vec<String> = Vec::new();
        for p in &f.playlists {
            if units(p) <= MAX_PLAYLIST_ID && !placed.iter().any(|q| same_playlist(q, p)) {
                placed.push(p.clone());
                fresh.push(p.clone());
            }
        }
        let start = if deleted == Some(false) {
            if fresh.is_empty() {
                continue;
            }
            tx.execute(
                "UPDATE folders SET changed_at = ?2 WHERE id = ?1",
                params![f.id, now_ms],
            )?;
            tx.query_row(
                "SELECT COALESCE(MAX(position) + 1, 0) FROM folder_playlists WHERE folder_id = ?1",
                [&f.id],
                |r| r.get(0),
            )?
        } else {
            tx.execute(
                "INSERT INTO folders (id, name, created_at, changed_at, deleted) VALUES (?1, ?2, ?3, ?4, 0)",
                params![f.id, cut(&f.name, 100), f.created_at, now_ms],
            )?;
            tx.execute("DELETE FROM folder_playlists WHERE folder_id = ?1", [&f.id])?;
            0i64
        };
        for (i, p) in fresh.iter().enumerate() {
            tx.execute(
                "INSERT INTO folder_playlists (folder_id, position, playlist_id) VALUES (?1, ?2, ?3)",
                params![f.id, start + i as i64, p],
            )?;
        }
    }
    Ok((lists, albums))
}
