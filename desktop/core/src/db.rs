//! The local database: one SQLite file, versioned by `PRAGMA user_version`. Opening creates and migrates it.
//! Typed reads and writes come with the slices that need them.

use rusqlite::Connection;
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
        }
    }
}

impl std::error::Error for DbError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            DbError::Sqlite(e) => Some(e),
            DbError::TooNew { .. } => None,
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
        let conn = Connection::open(path)?;
        conn.pragma_update(None, "journal_mode", "WAL")?;
        Db::init(conn)
    }

    pub fn open_in_memory() -> Result<Db, DbError> {
        Db::init(Connection::open_in_memory()?)
    }

    fn init(mut conn: Connection) -> Result<Db, DbError> {
        conn.pragma_update(None, "foreign_keys", "ON")?;
        conn.pragma_update(None, "secure_delete", "ON")?;
        conn.pragma_update(None, "busy_timeout", 5000)?;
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

pub fn migrate(conn: &mut Connection) -> Result<(), DbError> {
    migrate_steps(conn, MIGRATIONS)
}

/// Runs the steps after the file's version, each in its own transaction that also sets `user_version`.
pub fn migrate_steps(conn: &mut Connection, steps: &[&str]) -> Result<(), DbError> {
    let found: i32 = conn.query_row("PRAGMA user_version", [], |r| r.get(0))?;
    let supported = steps.len() as i32;
    if found > supported {
        return Err(DbError::TooNew { found, supported });
    }
    for (i, step) in steps.iter().enumerate().skip(found as usize) {
        let tx = conn.transaction()?;
        tx.execute_batch(step)?;
        tx.pragma_update(None, "user_version", i as i32 + 1)?;
        tx.commit()?;
    }
    Ok(())
}
