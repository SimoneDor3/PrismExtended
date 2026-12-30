//! The listener's own library on this PC, as the album, artist and playlist pages read and change it: Android's
//! `PrismLibrary.kt` (saved albums and playlists, Prism's own playlists), `ArtistPrefs.setFavorite`, and the pins of
//! `HomeOwnSections.kt`. Every change is stamped, and what is removed keeps its row, so that a sync can carry both.

use crate::db::{Db, DbError};
use crate::stream::is_video_id;
use crate::sync::bundle::BringSong;
use crate::sync::merge::{
    Favorite, artists_of, decode, favorites, pref, put_pref, put_song, row_of, same_playlist,
};
use crate::sync::merge::{PRISM_PREFIX, Typed};
use crate::ytm::model::{
    AlbumRef, ArtistPage, ArtistRef, BrowseItem, CollectionKind, CollectionPage, Song,
};
use rusqlite::{Connection, OptionalExtension, Row, params};
use serde_json::json;
use std::collections::HashSet;
use std::sync::Arc;

/// Artists' pages as last seen, for when there is no network. On this PC only.
const KEPT: &str = "kept_artists";
pub const KEEP_ARTISTS: usize = 50;
/// The longest name of a playlist, in characters.
pub const LONGEST_NAME: usize = 200;

/// Whether `id` is one of Prism's own playlists (`PrismLibrary.isPrismList`).
pub fn is_own(id: &str) -> bool {
    id.starts_with(PRISM_PREFIX)
}

/// `HomeSections.pinKey`.
pub fn pin_key(kind: &str, id: &str) -> String {
    format!("pin:{kind}:{id}")
}

/// One of Prism's own playlists that songs can be added to.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct OwnList {
    pub id: String,
    pub title: String,
    pub songs: usize,
}

/// What the pages show of the library.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct Library {
    /// The one changed last first.
    pub lists: Vec<OwnList>,
    pub albums: HashSet<String>,
    /// Without the "VL" some ids start with.
    pub playlists: HashSet<String>,
    pub starred: HashSet<String>,
    /// [pin_key]s.
    pub pins: HashSet<String>,
    /// The songs that aren't for the listener: what starts by itself passes over them.
    pub disliked: Arc<HashSet<String>>,
}

fn ids(db: &Db, sql: &str) -> Result<HashSet<String>, DbError> {
    let mut q = db.conn().prepare_cached(sql)?;
    let ids = q.query_map([], |r| r.get(0))?;
    Ok(ids.collect::<Result<_, _>>()?)
}

/// A playlist's id without the "VL" its page is asked for with.
pub fn plain(id: &str) -> &str {
    id.strip_prefix("VL").unwrap_or(id)
}

/// Whether `id` is a mix, made anew each time it is asked for (`PrismLibrary.isMix`).
pub fn is_mix(id: &str) -> bool {
    let id = plain(id);
    id.starts_with("RD") && !id.starts_with("RDCLAK")
}

pub fn read(db: &Db) -> Result<Library, DbError> {
    // A smart playlist's songs are what its rules find.
    let mut q = db.conn().prepare_cached(
        "SELECT p.id, p.title, (SELECT COUNT(*) FROM playlist_songs s WHERE s.playlist_id = p.id) FROM playlists p \
         WHERE p.deleted = 0 AND p.smart_json IS NULL ORDER BY p.updated_at DESC, p.id",
    )?;
    let lists = q.query_map([], |r| {
        Ok(OwnList {
            id: r.get(0)?,
            title: r.get(1)?,
            songs: r.get::<_, i64>(2)? as usize,
        })
    })?;
    let playlists = ids(db, "SELECT id FROM saved_playlists WHERE deleted = 0")?;
    Ok(Library {
        lists: lists.collect::<Result<_, _>>()?,
        albums: ids(db, "SELECT id FROM saved_albums WHERE deleted = 0")?,
        playlists: playlists.iter().map(|id| plain(id).to_owned()).collect(),
        starred: favorites(db)?.into_iter().map(|f| f.id).collect(),
        pins: ids(
            db,
            "SELECT id FROM home_layout WHERE deleted = 0 AND id LIKE 'pin:%'",
        )?,
        disliked: Arc::new(
            disliked(db)?
                .unwrap_or_default()
                .into_iter()
                .collect::<HashSet<_>>(),
        ),
    })
}

/// Saves an album or a playlist to this PC's library, or takes it out (`toggleSavedHere`, `CollectionScreen.kt`).
pub fn save(db: &Db, page: &CollectionPage, on: bool, now_ms: i64) -> Result<(), DbError> {
    match page.kind {
        CollectionKind::Album => save_album(db, page, on, now_ms),
        CollectionKind::Playlist => save_playlist(db, page, on, now_ms),
    }
}

fn save_album(db: &Db, page: &CollectionPage, on: bool, now_ms: i64) -> Result<(), DbError> {
    if !on {
        return unsave(db, &page.id, now_ms).map(|_| ());
    }
    db.conn().execute(
        "INSERT INTO saved_albums (id, title, subtitle, thumbnail, playlist_id, saved_at, changed_at, deleted) \
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?6, 0) ON CONFLICT (id) DO UPDATE SET title = excluded.title, \
         subtitle = excluded.subtitle, thumbnail = excluded.thumbnail, playlist_id = excluded.playlist_id, \
         saved_at = excluded.saved_at, changed_at = excluded.changed_at, deleted = 0",
        params![
            page.id,
            page.title,
            line_of(page),
            page.thumbnail,
            page.playlist_id,
            now_ms
        ],
    )?;
    Ok(())
}

/// The line under its title in Library.
fn line_of(page: &CollectionPage) -> String {
    if page.kind == CollectionKind::Playlist {
        return match page.subtitle.trim() {
            "" => "Playlist".into(),
            line => line.into(),
        };
    }
    let names: Vec<&str> = page.artists.iter().map(|a| a.name.as_str()).collect();
    let by = match names.join(", ") {
        by if by.trim().is_empty() => page.subtitle.clone(),
        by => by,
    };
    let kind = page.release_kind().unwrap_or("Album").to_owned();
    let mut line = vec![kind, by];
    line.extend(page.year().map(|y| y.to_string()));
    line.retain(|part| !part.trim().is_empty());
    line.join(" • ")
}

/// What Library shows of a page.
pub fn item(page: &CollectionPage) -> BrowseItem {
    let (id, title) = (plain(&page.id).to_owned(), page.title.clone());
    let (subtitle, thumbnail) = (line_of(page), page.thumbnail.clone());
    match page.kind {
        CollectionKind::Album => BrowseItem::Album {
            id,
            title,
            subtitle,
            thumbnail,
            playlist_id: page.playlist_id.clone(),
        },
        CollectionKind::Playlist => BrowseItem::Playlist {
            id,
            title,
            subtitle,
            thumbnail,
            is_mix: false,
            seed_video_id: None,
            params: None,
            owned: page.owned,
        },
    }
}

/// Takes a saved album or playlist out, whichever way its id is written.
pub fn unsave(db: &Db, id: &str, now_ms: i64) -> Result<bool, DbError> {
    keep_saved(db, id, false, now_ms)
}

/// Puts back what [unsave] took out.
pub fn resave(db: &Db, id: &str, now_ms: i64) -> Result<bool, DbError> {
    keep_saved(db, id, true, now_ms)
}

/// `false`: there was nothing to change.
fn keep_saved(db: &Db, id: &str, on: bool, now_ms: i64) -> Result<bool, DbError> {
    let mut changed = 0;
    for table in ["saved_albums", "saved_playlists"] {
        changed += db.conn().execute(
            &format!(
                "UPDATE {table} SET deleted = ?3, changed_at = ?2 WHERE id IN (?1, 'VL' || ?1) AND deleted <> ?3"
            ),
            params![plain(id), now_ms, !on],
        )?;
    }
    Ok(changed > 0)
}

fn save_playlist(db: &Db, page: &CollectionPage, on: bool, now_ms: i64) -> Result<(), DbError> {
    if !on {
        return unsave(db, &page.id, now_ms).map(|_| ());
    }
    // It may be here under its other spelling, with or without "VL".
    let mut q = db
        .conn()
        .prepare_cached("SELECT id FROM saved_playlists WHERE id IN (?1, 'VL' || ?1)")?;
    let here = q.query_map([plain(&page.id)], |r| r.get(0))?;
    let here: Vec<String> = here.collect::<Result<_, _>>()?;
    db.conn().execute(
        "INSERT INTO saved_playlists (id, title, subtitle, thumbnail, saved_at, changed_at, deleted) \
         VALUES (?1, ?2, ?3, ?4, ?5, ?5, 0) ON CONFLICT (id) DO UPDATE SET title = excluded.title, \
         subtitle = excluded.subtitle, thumbnail = excluded.thumbnail, saved_at = excluded.saved_at, \
         changed_at = excluded.changed_at, deleted = 0",
        params![
            here.first().map_or(page.id.as_str(), String::as_str),
            page.title,
            line_of(page),
            page.thumbnail,
            now_ms
        ],
    )?;
    Ok(())
}

/// Stars an artist, or takes the star off. In the preferences, as Android keeps it (D-038). `false`: what is kept there
/// can't be read, and stays as it is.
pub fn star(db: &Db, artist: &ArtistPage, on: bool, now_ms: i64) -> Result<bool, DbError> {
    let mut all = favorites(db)?;
    let kept = pref(db, "artist_prefs", "favorites")?;
    if all.is_empty() && kept.is_some_and(|v| !matches!(v.as_str(), "s:" | "s:[]")) {
        return Ok(false);
    }
    all.retain(|f| f.id != artist.id);
    if on {
        let star = Favorite {
            id: artist.id.clone(),
            name: artist.name.clone(),
            thumbnail: artist.thumbnail.clone(),
            at: now_ms,
        };
        all.insert(0, star);
    }
    let all = format!("s:{}", json!(all));
    put_pref(db.conn(), "artist_prefs", "favorites", &all, now_ms)?;
    Ok(true)
}

/// Pins a section to the top of Home, or takes it off (`OwnSections.pinOf`, `Settings.setHomeLayout`). Its row holds
/// Android's `HomeSectionConfig`.
pub fn pin(
    db: &Db,
    key: &str,
    title: &str,
    art: Option<&str>,
    on: bool,
    now_ms: i64,
) -> Result<(), DbError> {
    if !on {
        db.conn().execute(
            "UPDATE home_layout SET deleted = 1, changed_at = ?2 WHERE id = ?1",
            params![key, now_ms],
        )?;
        return Ok(());
    }
    let config = json!({
        "key": key, "title": title, "visible": true, "style": "LIST", "name": null, "art": art, "tile": false,
    });
    db.conn().execute(
        "INSERT INTO home_layout (id, position, data, changed_at, deleted) \
         VALUES (?1, (SELECT COALESCE(MIN(position) - 1, 0) FROM home_layout WHERE deleted = 0), ?2, ?3, 0) \
         ON CONFLICT (id) DO UPDATE SET position = excluded.position, data = excluded.data, \
         changed_at = excluded.changed_at, deleted = 0",
        params![key, config.to_string(), now_ms],
    )?;
    Ok(())
}

/// Adds the songs that one of Prism's playlists doesn't have yet to its end (`PrismLibrary.add`), and says how many;
/// `None` when it isn't there, or its songs come from its rules.
pub fn add_songs(
    db: &mut Db,
    list: &str,
    songs: &[Song],
    now_ms: i64,
) -> Result<Option<usize>, DbError> {
    let tx = db.conn_mut().transaction()?;
    let takes: Option<i64> = tx
        .query_row(
            "SELECT COALESCE(MAX(s.position) + 1, 0) FROM playlists p LEFT JOIN playlist_songs s \
             ON s.playlist_id = p.id WHERE p.id = ?1 AND p.deleted = 0 AND p.smart_json IS NULL GROUP BY p.id",
            [list],
            |r| r.get(0),
        )
        .optional()?;
    let Some(mut at) = takes else {
        return Ok(None);
    };
    let mut have: HashSet<String> = tx
        .prepare("SELECT song_id FROM playlist_songs WHERE playlist_id = ?1")?
        .query_map([list], |r| r.get(0))?
        .collect::<Result<_, _>>()?;
    let mut added = 0;
    for row in songs.iter().filter_map(row_of) {
        if !have.insert(row.id.clone()) {
            continue;
        }
        put_song(&tx, &row)?;
        tx.execute(
            "INSERT INTO playlist_songs (playlist_id, position, song_id) VALUES (?1, ?2, ?3)",
            params![list, at, row.id],
        )?;
        at += 1;
        added += 1;
    }
    if added > 0 {
        tx.execute(
            "UPDATE playlists SET updated_at = ?2, changed_at = ?2 WHERE id = ?1",
            params![list, now_ms],
        )?;
    }
    tx.commit()?;
    Ok(Some(added))
}

/// Stamps one of Prism's own playlists whose songs are to change; `false` when it isn't there, or its songs come from
/// its rules.
fn touch(tx: &Connection, list: &str, now_ms: i64) -> Result<bool, DbError> {
    let sql = "UPDATE playlists SET updated_at = ?2, changed_at = ?2 \
               WHERE id = ?1 AND deleted = 0 AND smart_json IS NULL";
    Ok(tx.execute(sql, params![list, now_ms])? > 0)
}

/// Takes a song out of one of Prism's playlists (`PrismLibrary.remove`).
pub fn remove_song(db: &mut Db, list: &str, song: &str, now_ms: i64) -> Result<bool, DbError> {
    let tx = db.conn_mut().transaction()?;
    if !touch(&tx, list, now_ms)? {
        return Ok(false);
    }
    let sql = "DELETE FROM playlist_songs WHERE playlist_id = ?1 AND song_id = ?2";
    tx.execute(sql, [list, song])?;
    tx.commit()?;
    Ok(true)
}

/// Puts `item` just before the one with the id `before`, or at the end.
pub fn move_before<T>(all: &mut Vec<T>, id: impl Fn(&T) -> &str, item: &str, before: Option<&str>) {
    if before == Some(item) {
        return;
    }
    let Some(from) = all.iter().position(|i| id(i) == item) else {
        return;
    };
    let moved = all.remove(from);
    let to = before.and_then(|b| all.iter().position(|i| id(i) == b));
    all.insert(to.unwrap_or(all.len()), moved);
}

/// Moves a song of one of Prism's playlists just before another, or to the end (`PrismLibrary.reorder`).
pub fn move_song(
    db: &mut Db,
    list: &str,
    song: &str,
    before: Option<&str>,
    now_ms: i64,
) -> Result<bool, DbError> {
    let tx = db.conn_mut().transaction()?;
    if !touch(&tx, list, now_ms)? {
        return Ok(false);
    }
    let mut songs: Vec<String> = tx
        .prepare("SELECT song_id FROM playlist_songs WHERE playlist_id = ?1 ORDER BY position")?
        .query_map([list], |r| r.get(0))?
        .collect::<Result<_, _>>()?;
    let mut seen = HashSet::new();
    songs.retain(|id| seen.insert(id.clone()));
    move_before(&mut songs, String::as_str, song, before);
    tx.execute("DELETE FROM playlist_songs WHERE playlist_id = ?1", [list])?;
    let mut put = tx.prepare(
        "INSERT INTO playlist_songs (playlist_id, position, song_id) VALUES (?1, ?2, ?3)",
    )?;
    for (at, id) in songs.iter().enumerate() {
        put.execute(params![list, at as i64, id])?;
    }
    drop(put);
    tx.commit()?;
    Ok(true)
}

/// Names and describes one of Prism's playlists (`PrismLibrary.rename`); a blank name, or `None`, leaves what it has.
pub fn edit_list(
    db: &Db,
    list: &str,
    title: Option<&str>,
    description: Option<&str>,
    now_ms: i64,
) -> Result<bool, DbError> {
    let title: String = title
        .unwrap_or_default()
        .trim()
        .chars()
        .take(LONGEST_NAME)
        .collect();
    let sql = "UPDATE playlists SET title = CASE ?2 WHEN '' THEN title ELSE ?2 END, description = COALESCE(?3, description), \
               updated_at = ?4, changed_at = ?4 WHERE id = ?1 AND deleted = 0";
    let edited = params![list, title, description.map(str::trim), now_ms];
    Ok(db.conn().execute(sql, edited)? > 0)
}

/// Deletes one of Prism's playlists. Its songs stay in what else they are in.
pub fn delete_list(db: &Db, list: &str, now_ms: i64) -> Result<bool, DbError> {
    let sql = "UPDATE playlists SET deleted = 1, changed_at = ?2 WHERE id = ?1 AND deleted = 0";
    Ok(db.conn().execute(sql, params![list, now_ms])? > 0)
}

/// Likes a song on this PC, or takes the like off (`likeNow`, signed out). `false`: it can't be liked.
pub fn like(db: &mut Db, song: &Song, on: bool, now_ms: i64) -> Result<bool, DbError> {
    let tx = db.conn_mut().transaction()?;
    if on {
        let Some(row) = row_of(song) else {
            return Ok(false);
        };
        put_song(&tx, &row)?;
        tx.execute(
            "INSERT INTO likes (song_id, liked_at, changed_at, deleted) VALUES (?1, ?2, ?2, 0) \
             ON CONFLICT (song_id) DO UPDATE SET liked_at = excluded.liked_at, changed_at = excluded.changed_at, \
             deleted = 0",
            params![row.id, now_ms],
        )?;
    } else {
        let sql = "UPDATE likes SET deleted = 1, changed_at = ?2 WHERE song_id = ?1";
        tx.execute(sql, params![song.id, now_ms])?;
    }
    tx.commit()?;
    Ok(true)
}

/// `None`: what is kept there can't be read.
fn disliked(db: &Db) -> Result<Option<Vec<String>>, DbError> {
    let kept = pref(db, "dislikes", "ids")?;
    Ok(match kept.as_deref().map(decode) {
        None => Some(Vec::new()),
        Some(Some(Typed::Set(ids))) => Some(ids),
        Some(_) => None,
    })
}

/// "Not for me", or no longer (`LibraryRepository.setDisliked`), where Android keeps it. `false`: it can't be kept.
pub fn dislike(db: &Db, id: &str, on: bool, now_ms: i64) -> Result<bool, DbError> {
    let Some(mut all) = disliked(db)?.filter(|_| is_video_id(id)) else {
        return Ok(false);
    };
    all.retain(|i| i != id);
    if on {
        all.push(id.into());
    }
    let all = format!("ss:{}", json!(all));
    put_pref(db.conn(), "dislikes", "ids", &all, now_ms)?;
    Ok(true)
}

/// A new playlist's name as it is kept.
pub fn list_name(title: &str) -> String {
    match title.trim() {
        "" => "My playlist".into(),
        title => title.chars().take(LONGEST_NAME).collect(),
    }
}

/// A new playlist of Prism's own, empty; its id (`PrismLibrary.create`).
pub fn new_list(db: &Db, title: &str, now_ms: i64) -> Result<String, DbError> {
    let title = list_name(title);
    // From SQLite, so that two are never the same.
    let id: String = db.conn().query_row(
        "INSERT INTO playlists (id, title, created_at, updated_at, changed_at) \
         VALUES (?1 || lower(hex(randomblob(6))), ?2, ?3, ?3, ?3) RETURNING id",
        params![PRISM_PREFIX, title, now_ms],
        |r| r.get(0),
    )?;
    Ok(id)
}

/// The page of one of Prism's own playlists; `None` when it isn't there.
pub fn own_page(db: &Db, id: &str) -> Result<Option<CollectionPage>, DbError> {
    let head: Option<(String, String)> = db
        .conn()
        .query_row(
            "SELECT title, description FROM playlists WHERE id = ?1 AND deleted = 0",
            [id],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()?;
    let Some((title, description)) = head else {
        return Ok(None);
    };
    let mut q = db.conn().prepare_cached(&format!(
        "SELECT {SONG} FROM playlist_songs p JOIN songs s ON s.id = p.song_id \
         WHERE p.playlist_id = ?1 ORDER BY p.position"
    ))?;
    let songs = q.query_map([id], song)?;
    let songs: Vec<Song> = songs.collect::<Result<_, _>>()?;
    Ok(Some(CollectionPage {
        description: Some(description).filter(|d| !d.trim().is_empty()),
        ..songs_page(id, title, "Prism playlist", songs)
    }))
}

/// A playlist's page with these songs and nothing else known.
pub(crate) fn songs_page(
    id: &str,
    title: String,
    subtitle: &str,
    songs: Vec<Song>,
) -> CollectionPage {
    CollectionPage {
        id: id.into(),
        kind: CollectionKind::Playlist,
        title,
        subtitle: subtitle.into(),
        second_subtitle: String::new(),
        description: None,
        thumbnail: songs.iter().find_map(|s| s.thumbnail.clone()),
        songs,
        next: None,
        playlist_id: None,
        artists: Vec::new(),
        track_plays: Default::default(),
        artist_thumbnail: None,
        owned: true,
        privacy: None,
        saved_to_library: None,
        set_video_ids: Default::default(),
        other_versions: Vec::new(),
        library_id: None,
        explicit: false,
    }
}

/// The columns [song] reads, of `songs s`.
pub(crate) const SONG: &str = "s.id, s.artist_name, s.artist_id, s.artists_json, s.title, s.album_title, \
    s.album_id, s.duration_sec, s.thumbnail, s.is_video";

pub(crate) fn song(r: &Row) -> rusqlite::Result<Song> {
    let artists = artists_of(&BringSong {
        id: r.get(0)?,
        artist_name: r.get(1)?,
        artist_id: r.get(2)?,
        artists_json: r.get(3)?,
        ..BringSong::default()
    });
    let album_id = r.get(6)?;
    let album = |title| AlbumRef {
        title,
        id: album_id,
    };
    Ok(Song {
        artists: artists
            .into_iter()
            .map(|a| ArtistRef {
                name: a.name,
                id: a.id,
            })
            .collect(),
        album: r.get::<_, Option<String>>(5)?.map(album),
        duration_sec: r.get(7)?,
        thumbnail: r.get(8)?,
        is_video: r.get(9)?,
        ..Song::new(r.get(0)?, r.get(4)?)
    })
}

/// Keeps an artist's page as it is now; those opened longest ago give way.
pub fn keep_artist(db: &Db, page: &ArtistPage, now_ms: i64) -> Result<(), DbError> {
    put_pref(
        db.conn(),
        KEPT,
        &page.id,
        &format!("s:{}", json!(page)),
        now_ms,
    )?;
    db.conn().execute(
        "DELETE FROM prefs WHERE store = ?1 AND key NOT IN \
         (SELECT key FROM prefs WHERE store = ?1 ORDER BY changed_at DESC LIMIT ?2)",
        params![KEPT, KEEP_ARTISTS as i64],
    )?;
    Ok(())
}

pub fn kept_artist(db: &Db, id: &str) -> Result<Option<ArtistPage>, DbError> {
    let kept = pref(db, KEPT, id)?;
    Ok(match kept.as_deref().and_then(decode) {
        Some(Typed::Str(page)) => serde_json::from_str(&page).ok(),
        _ => None,
    })
}

/// Whether `id` is saved, whichever way it is written.
pub fn is_saved(lib: &Library, page: &CollectionPage) -> bool {
    match page.kind {
        CollectionKind::Album => lib.albums.contains(&page.id),
        CollectionKind::Playlist => lib.playlists.iter().any(|p| same_playlist(p, &page.id)),
    }
}
