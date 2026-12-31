//! What was heard on this PC, kept for Home's tiles, Library's History and the listener's taste: `HistoryRules.kt`,
//! `PlaybackService.flushPlayTime` and `Exclusions.outOfTaste`.
//!
//! Left out of what Android does with a play: Last.fm, what a skipped suggestion teaches, the milestones, and telling
//! YouTube Music's history.

use crate::db::{Db, DbError};
use crate::library::plain;
use crate::my_library::SETTINGS_STORE;
use crate::player::queue::{Kind, Source};
use crate::sync::merge::{
    Excluded, Typed, decode, pref, put_song, row_of, same_ignoring_case, str_list,
};
use crate::ytm::model::Song;
use rusqlite::params;

/// `PlayCount.DEFAULT_SEC`, and the most the setting can be.
const COUNTS_FROM: i32 = 10;
const COUNTS_MOST: i32 = 600;

/// `HistoryPause.paused`: nothing played, searched or opened is kept meanwhile.
pub(crate) fn paused(db: &Db, now_ms: i64) -> Result<bool, DbError> {
    let until = pref(db, SETTINGS_STORE, "history_paused_until")?;
    Ok(matches!(until.as_deref().and_then(decode), Some(Typed::Long(until)) if until > now_ms))
}

/// `PlayCount.counts`.
fn counts(db: &Db, heard_ms: i64) -> Result<bool, DbError> {
    let from = pref(db, SETTINGS_STORE, "play_count_seconds")?;
    let from = match from.as_deref().and_then(decode) {
        Some(Typed::Int(from)) => from.clamp(0, COUNTS_MOST),
        _ => COUNTS_FROM,
    };
    Ok(heard_ms > 0 && heard_ms >= i64::from(from) * 1000)
}

/// Whether this play says nothing of the listener's taste (`Exclusions.outOfTaste`).
fn out_of_taste(db: &Db, song: &Song, from: &Source) -> Result<bool, DbError> {
    let left_out = |key| -> Result<Vec<Excluded>, DbError> {
        Ok(str_list(pref(db, "exclusions", key)?.as_deref()).unwrap_or_default())
    };
    let artists = left_out("artists")?;
    let playlists = left_out("playlists")?;
    let by = |a: &Excluded| {
        song.artists
            .iter()
            .any(|b| b.id.as_ref() == Some(&a.id) || same_ignoring_case(&a.name, b.name.trim()))
    };
    let list = |p: &Excluded| from.origin.as_deref().map(plain) == Some(plain(&p.id));
    Ok(artists.iter().any(by)
        || playlists.iter().any(list)
        || left_out("songs")?.iter().any(|s| s.id == song.id))
}

/// Keeps a play that ended just now, if it is one: long enough, music, and not while history is paused.
pub fn keep(
    db: &mut Db,
    song: &Song,
    from: &Source,
    heard_ms: i64,
    now_ms: i64,
) -> Result<bool, DbError> {
    let Some(row) = row_of(song).filter(|_| !song.is_episode) else {
        return Ok(false);
    };
    if paused(db, now_ms)? || !counts(db, heard_ms)? {
        return Ok(false);
    }
    let excluded = out_of_taste(db, song, from)?;
    let source = match from.kind {
        Kind::Single => "single",
        Kind::Album => "album",
        Kind::Playlist => "playlist",
        Kind::Radio => "radio",
        Kind::Library => "library",
        Kind::Other => "other",
    };
    let tx = db.conn_mut().transaction()?;
    put_song(&tx, &row)?;
    tx.execute(
        "INSERT OR REPLACE INTO plays (song_id, played_at, played_ms, source, excluded, changed_at, deleted) \
         VALUES (?1, ?2, ?3, ?4, ?5, ?2, 0)",
        params![row.id, now_ms, heard_ms, source, excluded],
    )?;
    tx.commit()?;
    Ok(true)
}
