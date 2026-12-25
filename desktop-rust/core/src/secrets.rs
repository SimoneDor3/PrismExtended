//! D-016, D-036: the YouTube Music session is sealed with AES-256-GCM in the db; its random key lives in a
//! DPAPI-protected file in Prism's data folder. With the key gone, any sealed copy left on disk cannot be read. No
//! error here holds a key or a session value.

use crate::account::PREFS_STORE;
use crate::db::{Db, DbError};
use crate::ytm::client::Session;
use aes_gcm::aead::{Aead, Payload};
use aes_gcm::{Aes256Gcm, KeyInit, Nonce};
use base64::Engine;
use base64::engine::general_purpose::STANDARD;
use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize};
use std::fmt;
#[cfg(windows)]
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Mutex, PoisonError};

/// The key file's name, next to the db in Prism's data folder.
pub const KEY_FILE: &str = "session.key";
pub const AAD: &[u8] = b"prism.session.v1";
/// The `prefs` key of the sealed session, in [PREFS_STORE].
const SESSION_KEY: &str = "session";
const NONCE_LEN: usize = 12;
const TAG_LEN: usize = 16;

#[derive(Debug)]
pub enum SecretError {
    /// The key file failed with this Win32 error (`0` when a file call gave none).
    Store {
        code: u32,
    },
    Db(DbError),
    /// The WAL could not be truncated: a reader held it.
    WalBusy,
    /// The random source or the cipher failed.
    Seal,
}

impl fmt::Display for SecretError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            SecretError::Store { code } => write!(f, "the key store failed (error {code})"),
            SecretError::Db(_) => write!(f, "the database failed"),
            SecretError::WalBusy => write!(f, "the database log could not be cleared"),
            SecretError::Seal => write!(f, "the session could not be sealed"),
        }
    }
}

impl std::error::Error for SecretError {}

impl From<DbError> for SecretError {
    fn from(e: DbError) -> Self {
        SecretError::Db(e)
    }
}

impl From<rusqlite::Error> for SecretError {
    fn from(e: rusqlite::Error) -> Self {
        SecretError::Db(e.into())
    }
}

/// Where the session key is kept.
pub trait KeyStore: Send + Sync {
    /// `None` when there is no entry or its blob is not 32 bytes.
    fn get(&self) -> Result<Option<[u8; 32]>, SecretError>;
    /// Creates or replaces.
    fn set(&self, key: &[u8; 32]) -> Result<(), SecretError>;
    /// `Ok` when there is no entry.
    fn delete(&self) -> Result<(), SecretError>;
}

/// The key file, protected with DPAPI for the current Windows user (D-036).
#[cfg(windows)]
pub struct DpapiFile {
    path: PathBuf,
}

#[cfg(windows)]
impl DpapiFile {
    /// Touches no file.
    pub fn new(path: impl Into<PathBuf>) -> DpapiFile {
        DpapiFile { path: path.into() }
    }

    fn tmp(&self) -> PathBuf {
        let mut p = self.path.as_os_str().to_owned();
        p.push(".tmp");
        PathBuf::from(p)
    }
}

#[cfg(windows)]
fn last_error() -> u32 {
    // SAFETY: no arguments; reads the calling thread's last error.
    unsafe { windows_sys::Win32::Foundation::GetLastError() }
}

#[cfg(windows)]
fn io_error(e: &std::io::Error) -> SecretError {
    SecretError::Store {
        code: e.raw_os_error().map_or(0, |c| c as u32),
    }
}

/// Runs a DPAPI call over [data] and copies its output out, freeing it with `LocalFree`. `None` when the call fails.
#[cfg(windows)]
fn dpapi(
    data: &[u8],
    call: impl FnOnce(
        *const windows_sys::Win32::Security::Cryptography::CRYPT_INTEGER_BLOB,
        *mut windows_sys::Win32::Security::Cryptography::CRYPT_INTEGER_BLOB,
    ) -> windows_sys::core::BOOL,
) -> Option<Vec<u8>> {
    use windows_sys::Win32::Foundation::LocalFree;
    use windows_sys::Win32::Security::Cryptography::CRYPT_INTEGER_BLOB;
    let input = CRYPT_INTEGER_BLOB {
        cbData: data.len() as u32,
        pbData: data.as_ptr() as *mut u8,
    };
    let mut out = CRYPT_INTEGER_BLOB {
        cbData: 0,
        pbData: std::ptr::null_mut(),
    };
    if call(&input, &mut out) == 0 {
        return None;
    }
    // SAFETY: the call succeeded, so `out` holds `cbData` bytes allocated with LocalAlloc, freed once here.
    unsafe {
        let bytes = if out.pbData.is_null() {
            Vec::new()
        } else {
            std::slice::from_raw_parts(out.pbData, out.cbData as usize).to_vec()
        };
        LocalFree(out.pbData.cast());
        Some(bytes)
    }
}

#[cfg(windows)]
impl KeyStore for DpapiFile {
    fn get(&self) -> Result<Option<[u8; 32]>, SecretError> {
        use windows_sys::Win32::Security::Cryptography::{
            CRYPTPROTECT_UI_FORBIDDEN, CryptUnprotectData,
        };
        let blob = match std::fs::read(&self.path) {
            Ok(b) => b,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(None),
            Err(e) => return Err(io_error(&e)),
        };
        // SAFETY: valid input and output blobs; no description, entropy or prompt.
        let plain = dpapi(&blob, |i, o| unsafe {
            CryptUnprotectData(
                i,
                std::ptr::null_mut(),
                std::ptr::null(),
                std::ptr::null(),
                std::ptr::null(),
                CRYPTPROTECT_UI_FORBIDDEN,
                o,
            )
        });
        Ok(plain.and_then(|p| <[u8; 32]>::try_from(p.as_slice()).ok()))
    }

    fn set(&self, key: &[u8; 32]) -> Result<(), SecretError> {
        use windows_sys::Win32::Security::Cryptography::{
            CRYPTPROTECT_UI_FORBIDDEN, CryptProtectData,
        };
        // SAFETY: valid input and output blobs; no description, entropy or prompt.
        let blob = dpapi(key, |i, o| unsafe {
            CryptProtectData(
                i,
                std::ptr::null(),
                std::ptr::null(),
                std::ptr::null(),
                std::ptr::null(),
                CRYPTPROTECT_UI_FORBIDDEN,
                o,
            )
        })
        .ok_or_else(|| SecretError::Store { code: last_error() })?;
        let tmp = self.tmp();
        let written = (|| {
            use std::io::Write;
            let mut f = std::fs::File::create(&tmp)?;
            f.write_all(&blob)?;
            f.sync_all()?;
            drop(f);
            std::fs::rename(&tmp, &self.path)
        })();
        written.map_err(|e| {
            let _ = std::fs::remove_file(&tmp);
            io_error(&e)
        })
    }

    fn delete(&self) -> Result<(), SecretError> {
        let remove = |p: &std::path::Path| match std::fs::remove_file(p) {
            Err(e) if e.kind() != std::io::ErrorKind::NotFound => Err(io_error(&e)),
            _ => Ok(()),
        };
        let key = remove(&self.path);
        let tmp = remove(&self.tmp());
        key.and(tmp)
    }
}

/// A key store in memory, for tests.
#[derive(Default)]
pub struct MemoryKeys {
    key: Mutex<Option<[u8; 32]>>,
    fail: AtomicBool,
}

impl MemoryKeys {
    /// What is held.
    pub fn key(&self) -> Option<[u8; 32]> {
        *self.key.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// While on, `set` and `delete` fail with `Store { code: 5 }` and change nothing.
    pub fn fail_writes(&self, on: bool) {
        self.fail.store(on, Ordering::SeqCst);
    }

    fn write(&self, key: Option<[u8; 32]>) -> Result<(), SecretError> {
        if self.fail.load(Ordering::SeqCst) {
            return Err(SecretError::Store { code: 5 });
        }
        *self.key.lock().unwrap_or_else(PoisonError::into_inner) = key;
        Ok(())
    }
}

impl KeyStore for MemoryKeys {
    fn get(&self) -> Result<Option<[u8; 32]>, SecretError> {
        Ok(self.key())
    }

    fn set(&self, key: &[u8; 32]) -> Result<(), SecretError> {
        self.write(Some(*key))
    }

    fn delete(&self) -> Result<(), SecretError> {
        self.write(None)
    }
}

/// The sealed JSON.
#[derive(Serialize, Deserialize)]
struct Sealed {
    cookie: String,
    visitor_data: String,
    data_sync_id: String,
    auth_user: u32,
}

/// 32 random bytes, a new session key.
pub(crate) fn new_key() -> Result<[u8; 32], SecretError> {
    let mut k = [0u8; 32];
    getrandom::getrandom(&mut k).map_err(|_| SecretError::Seal)?;
    Ok(k)
}

/// The nonce, then the ciphertext and tag.
fn seal(key: &[u8; 32], s: &Session) -> Result<Vec<u8>, SecretError> {
    let plain = serde_json::to_vec(&Sealed {
        cookie: s.cookie.clone(),
        visitor_data: s.visitor_data.clone(),
        data_sync_id: s.data_sync_id.clone(),
        auth_user: s.auth_user,
    })
    .map_err(|_| SecretError::Seal)?;
    let mut nonce = [0u8; NONCE_LEN];
    getrandom::getrandom(&mut nonce).map_err(|_| SecretError::Seal)?;
    let sealed = Aes256Gcm::new(key.into())
        .encrypt(
            Nonce::from_slice(&nonce),
            Payload {
                msg: &plain,
                aad: AAD,
            },
        )
        .map_err(|_| SecretError::Seal)?;
    let mut out = nonce.to_vec();
    out.extend(sealed);
    Ok(out)
}

/// The nonce, then the ciphertext and tag. For tests and tools: Prism's own paths use the fallible form.
pub fn seal_session(key: &[u8; 32], s: &Session) -> Vec<u8> {
    seal(key, s).expect("the random source and AES-GCM work")
}

/// `None` when too short, on a failed tag, on JSON that is not the session's shape, or on a blank cookie.
pub fn open_session(key: &[u8; 32], sealed: &[u8]) -> Option<Session> {
    if sealed.len() < NONCE_LEN + TAG_LEN {
        return None;
    }
    let plain = Aes256Gcm::new(key.into())
        .decrypt(
            Nonce::from_slice(&sealed[..NONCE_LEN]),
            Payload {
                msg: &sealed[NONCE_LEN..],
                aad: AAD,
            },
        )
        .ok()?;
    let s: Sealed = serde_json::from_slice(&plain).ok()?;
    if s.cookie.trim().is_empty() {
        return None;
    }
    Some(Session {
        cookie: s.cookie,
        visitor_data: s.visitor_data,
        data_sync_id: s.data_sync_id,
        auth_user: s.auth_user,
    })
}

/// Creates or replaces a live row of the account store.
pub(crate) fn put_row(
    conn: &rusqlite::Connection,
    key: &str,
    value: &str,
    now_ms: i64,
) -> Result<(), DbError> {
    conn.execute(
        "INSERT INTO prefs (store, key, value, changed_at, deleted) VALUES (?1, ?2, ?3, ?4, 0)
         ON CONFLICT (store, key) DO UPDATE SET value = excluded.value, changed_at = excluded.changed_at, deleted = 0",
        params![PREFS_STORE, key, value, now_ms],
    )?;
    Ok(())
}

/// The `session` row's value: `s:` and the Base64 of the sealed session.
pub(crate) fn session_text(key: &[u8; 32], s: &Session) -> Result<String, SecretError> {
    Ok(format!("s:{}", STANDARD.encode(seal(key, s)?)))
}

/// Seals [s] with the stored key (made and stored first if there is none) into the `session` row.
pub fn save_session(
    keys: &dyn KeyStore,
    db: &Db,
    s: &Session,
    now_ms: i64,
) -> Result<(), SecretError> {
    let key = match keys.get()? {
        Some(k) => k,
        None => {
            let k = new_key()?;
            keys.set(&k)?;
            k
        }
    };
    put_row(db.conn(), SESSION_KEY, &session_text(&key, s)?, now_ms)?;
    Ok(())
}

/// `None` when there is no key, no row or a row it cannot open, and on any store or db error.
pub fn load_session(keys: &dyn KeyStore, db: &Db) -> Option<Session> {
    read_session(keys, db).ok().flatten()
}

/// `Ok(None)` when the sign-in is gone or unusable: no key (missing, refused by DPAPI, wrong length), no row, or a
/// row it cannot open. `Err` on a store or db read error, which may pass.
pub(crate) fn read_session(keys: &dyn KeyStore, db: &Db) -> Result<Option<Session>, SecretError> {
    let Some(key) = keys.get()? else {
        return Ok(None);
    };
    let value: Option<String> = db
        .conn()
        .query_row(
            "SELECT value FROM prefs WHERE store = ?1 AND key = ?2",
            params![PREFS_STORE, SESSION_KEY],
            |r| r.get(0),
        )
        .optional()?;
    Ok(value
        .as_deref()
        .and_then(|v| v.strip_prefix("s:"))
        .and_then(|v| STANDARD.decode(v).ok())
        .and_then(|sealed| open_session(&key, &sealed)))
}

/// Deletes the key and the `session` row (no tombstone: the store never syncs). Tries both; the first error.
pub fn delete_session(keys: &dyn KeyStore, db: &Db) -> Result<(), SecretError> {
    let key = keys.delete();
    let row = db.conn().execute(
        "DELETE FROM prefs WHERE store = ?1 AND key = ?2",
        params![PREFS_STORE, SESSION_KEY],
    );
    key?;
    row?;
    Ok(())
}
