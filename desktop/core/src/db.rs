//! The local database: one SQLite file, versioned by `PRAGMA user_version`. Opening creates and migrates it.
//! Typed reads and writes come with the slices that need them.

use rusqlite::{Connection, TransactionBehavior};
use std::fmt;
use std::path::Path;

const SCHEMA: &str = include_str!("schema.sql");

pub const SCHEMA_VERSION: i32 = 1;

/// Entry `i` takes `user_version` `i` to `i + 1`. A shipped step is never edited; a later slice appends one.
pub const MIGRATIONS: &[&str] = &[SCHEMA];

pub const TABLES: &[&str] = &[
    "songs",
    "likes",
    "plays",
    "playlists",
    "playlist_songs",
    "folders",
    "folder_playlists",
    "saved_albums",
    "saved_playlists",
    "starred_artists",
    "prefs",
    "home_layout",
    "lyrics",
    "podcast_shows",
    "episode_progress",
    "downloads",
];

/// The tables with `changed_at` and `deleted`.
pub const SYNCED_TABLES: &[&str] = &[
    "likes",
    "plays",
    "playlists",
    "folders",
    "saved_albums",
    "saved_playlists",
    "starred_artists",
    "prefs",
    "home_layout",
    "podcast_shows",
    "episode_progress",
    "downloads",
];

#[derive(Debug)]
pub enum DbError {
    Sqlite(rusqlite::Error),
    /// The file was written by a newer Prism.
    TooNew {
        found: i32,
        supported: i32,
    },
    /// The file's `user_version` is negative.
    BadVersion(i32),
}

impl fmt::Display for DbError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            DbError::Sqlite(e) => write!(f, "database error: {e}"),
            DbError::TooNew { found, supported } => {
                write!(
                    f,
                    "database version {found} is newer than this Prism supports ({supported})"
                )
            }
            DbError::BadVersion(found) => write!(f, "database version {found} is not valid"),
        }
    }
}

impl std::error::Error for DbError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            DbError::Sqlite(e) => Some(e),
            DbError::TooNew { .. } | DbError::BadVersion(_) => None,
        }
    }
}

impl From<rusqlite::Error> for DbError {
    fn from(e: rusqlite::Error) -> Self {
        DbError::Sqlite(e)
    }
}

pub struct Db {
    conn: Connection,
}

impl Db {
    /// Creates the file if missing, not its parent folders.
    pub fn open(path: &Path) -> Result<Db, DbError> {
        let mut conn = Connection::open(path)?;
        conn.pragma_update(None, "busy_timeout", 5000)?;
        check_version(&conn, MIGRATIONS.len())?;
        retry_busy(|| conn.pragma_update(None, "journal_mode", "WAL"))?;
        // Truncate the WAL when it is reset, so deleted rows do not linger in it.
        conn.pragma_update(None, "journal_size_limit", 0)?;
        conn.pragma_update(None, "foreign_keys", "ON")?;
        conn.pragma_update(None, "secure_delete", "ON")?;
        migrate(&mut conn)?;
        Ok(Db { conn })
    }

    pub fn open_in_memory() -> Result<Db, DbError> {
        let mut conn = Connection::open_in_memory()?;
        conn.pragma_update(None, "foreign_keys", "ON")?;
        conn.pragma_update(None, "secure_delete", "ON")?;
        migrate(&mut conn)?;
        Ok(Db { conn })
    }

    pub fn conn(&self) -> &Connection {
        &self.conn
    }

    pub fn conn_mut(&mut self) -> &mut Connection {
        &mut self.conn
    }

    pub fn user_version(&self) -> Result<i32, DbError> {
        Ok(self
            .conn
            .query_row("PRAGMA user_version", [], |r| r.get(0))?)
    }
}

/// SQLite returns BUSY without calling the busy handler for some statements (switching to WAL while
/// another opener holds a lock). Retry those for up to the 5 s busy budget.
fn retry_busy<T>(mut f: impl FnMut() -> rusqlite::Result<T>) -> rusqlite::Result<T> {
    let start = std::time::Instant::now();
    loop {
        match f() {
            Err(rusqlite::Error::SqliteFailure(e, _))
                if e.code == rusqlite::ErrorCode::DatabaseBusy
                    && start.elapsed() < std::time::Duration::from_secs(5) =>
            {
                std::thread::sleep(std::time::Duration::from_millis(5));
            }
            r => return r,
        }
    }
}

pub fn migrate(conn: &mut Connection) -> Result<(), DbError> {
    migrate_steps(conn, MIGRATIONS)
}

/// Reads `user_version`; refuses a negative one or one past the last step.
fn check_version(conn: &Connection, steps: usize) -> Result<i32, DbError> {
    let found: i32 = conn.query_row("PRAGMA user_version", [], |r| r.get(0))?;
    let supported = i32::try_from(steps).unwrap_or(i32::MAX);
    if found < 0 {
        return Err(DbError::BadVersion(found));
    }
    if found > supported {
        return Err(DbError::TooNew { found, supported });
    }
    Ok(found)
}

/// Runs the steps after the file's version, each in its own write-locked transaction that also sets `user_version`.
/// The version is read inside the transaction, so a step another opener already applied is skipped.
pub fn migrate_steps(conn: &mut Connection, steps: &[&str]) -> Result<(), DbError> {
    check_version(conn, steps.len())?;
    for (i, step) in steps.iter().enumerate() {
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        if check_version(&tx, steps.len())? as usize > i {
            continue;
        }
        tx.execute_batch(step)?;
        tx.pragma_update(None, "user_version", i as i32 + 1)?;
        tx.commit()?;
    }
    Ok(())
}
