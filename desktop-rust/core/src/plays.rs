//! What was heard on this PC, kept for Home's tiles, Library's History and the listener's taste: `HistoryRules.kt`,
//! `PlaybackService.flushPlayTime` and `Exclusions.outOfTaste`.
//!
//! [ToAccount] tells YouTube Music's history of them, as `PlaybackService.loadExtras` does.
//!
//! Left out of what Android does with a play: Last.fm, what a skipped suggestion teaches, and the milestones.

use crate::db::{Db, DbError};
use crate::library::plain;
use crate::my_library::SETTINGS_STORE;
use crate::player::engine::{Telling, Tells};
use crate::player::queue::{Kind, Source};
use crate::search::{self, Clock};
use crate::stream::is_video_id;
use crate::sync::merge::{
    Excluded, Typed, decode, pref, put_song, row_of, same_ignoring_case, str_list,
};
use crate::ytm::model::Song;
use crate::ytm::player_js::PlayerJs;
use rusqlite::params;
use std::sync::{Arc, Mutex, PoisonError};
use std::time::Duration;
use tokio::sync::watch;

/// `PlayCount.DEFAULT_SEC`, and the most the setting can be.
const COUNTS_FROM: i32 = 10;
const COUNTS_MOST: i32 = 600;

/// `HistoryPause.paused`: nothing played, searched or opened is kept meanwhile.
pub(crate) fn paused(db: &Db, now_ms: i64) -> Result<bool, DbError> {
    let until = pref(db, SETTINGS_STORE, "history_paused_until")?;
    Ok(matches!(until.as_deref().and_then(decode), Some(Typed::Long(until)) if until > now_ms))
}

/// How many ms of a song make a play.
fn counts_from(db: &Db) -> Result<i64, DbError> {
    let from = pref(db, SETTINGS_STORE, "play_count_seconds")?;
    let from = match from.as_deref().and_then(decode) {
        Some(Typed::Int(from)) => from.clamp(0, COUNTS_MOST),
        _ => COUNTS_FROM,
    };
    Ok(i64::from(from) * 1000)
}

/// `PlayCount.counts`.
fn counts(db: &Db, heard_ms: i64) -> Result<bool, DbError> {
    Ok(heard_ms > 0 && heard_ms >= counts_from(db)?)
}

/// `PlayCount.accountAfterMs`: how long a song sounds before the account hears of it. At once, unless the listener has
/// "Same for your YouTube Music history" on.
pub fn account_after_ms(db: &Db) -> Result<i64, DbError> {
    let same = pref(db, SETTINGS_STORE, "play_count_account")?;
    match same.as_deref().and_then(decode) {
        Some(Typed::Bool(true)) => counts_from(db),
        _ => Ok(0),
    }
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

/// Tells the history of the account that is signed in what plays here, once a play and not while history is paused.
pub struct ToAccount {
    pub db: Arc<Mutex<Db>>,
    pub music: search::Source,
    pub clock: Clock,
    pub player_js: PlayerJs,
}

impl ToAccount {
    fn read<T>(&self, of: impl FnOnce(&Db) -> Result<T, DbError>) -> Option<T> {
        let read = of(&self.db.lock().unwrap_or_else(PoisonError::into_inner));
        read.inspect_err(|e| eprintln!("Prism: the history settings could not be read: {e}"))
            .ok()
    }

    /// `None`: nothing was sent.
    async fn tell(&self, song: Song, mut heard: watch::Receiver<Duration>) -> Option<()> {
        // A file's or a feed episode's id is not YouTube's.
        if !is_video_id(&song.id) || !(self.music)().signed_in() {
            return None;
        }
        let after = Duration::from_millis(self.read(account_after_ms)?.unsigned_abs());
        heard.wait_for(|heard| *heard >= after).await.ok()?;
        // Asked after the wait: the listener may have paused history, or signed out, meanwhile. Unknown is paused.
        let now = (self.clock)() as i64;
        let music = (self.music)();
        if self.read(|db| paused(db, now))? || !music.signed_in() {
            return None;
        }
        let timestamp = self.player_js.signature_timestamp().await;
        if let Err(e) = music.register_play(&song.id, timestamp).await {
            eprintln!("Prism: YouTube Music's history wasn't told of a play: {e}");
        }
        Some(())
    }
}

impl Tells for ToAccount {
    fn playing(self: Arc<Self>, song: Song, heard: watch::Receiver<Duration>) -> Telling {
        Box::pin(async move {
            self.tell(song, heard).await;
        })
    }
}
