//! D-016: the YouTube Music session is sealed with AES-256-GCM in the db; its random key lives in Windows Credential
//! Manager. With the key gone, any sealed copy left on disk cannot be read. No error here holds a key or a session
//! value.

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
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Mutex, PoisonError};

/// The one Credential Manager entry.
pub const TARGET: &str = "Prism Desktop/YouTube Music session key";
pub const AAD: &[u8] = b"prism.session.v1";
/// The `prefs` key of the sealed session, in [PREFS_STORE].
const SESSION_KEY: &str = "session";
const NONCE_LEN: usize = 12;
const TAG_LEN: usize = 16;

#[derive(Debug)]
pub enum SecretError {
    /// Credential Manager failed with this Win32 error.
    Store {
        code: u32,
    },
    Db(DbError),
    /// The WAL could not be truncated: a reader held it.
    WalBusy,
}

impl fmt::Display for SecretError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            SecretError::Store { code } => write!(f, "the key store failed (error {code})"),
            SecretError::Db(_) => write!(f, "the database failed"),
            SecretError::WalBusy => write!(f, "the database log could not be cleared"),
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

/// A generic credential, kept on this machine across logons and never roamed.
#[cfg(windows)]
pub struct CredentialManager {
    target: Vec<u16>,
}

#[cfg(windows)]
impl CredentialManager {
    pub fn new() -> CredentialManager {
        CredentialManager::with_target(TARGET)
    }

    pub fn with_target(target: &str) -> CredentialManager {
        CredentialManager {
            target: wide(target),
        }
    }
}

#[cfg(windows)]
impl Default for CredentialManager {
    fn default() -> Self {
        CredentialManager::new()
    }
}

#[cfg(windows)]
fn wide(s: &str) -> Vec<u16> {
    s.encode_utf16().chain(std::iter::once(0)).collect()
}

#[cfg(windows)]
fn last_error() -> u32 {
    // SAFETY: no arguments; reads the calling thread's last error.
    unsafe { windows_sys::Win32::Foundation::GetLastError() }
}

#[cfg(windows)]
impl KeyStore for CredentialManager {
    fn get(&self) -> Result<Option<[u8; 32]>, SecretError> {
        use windows_sys::Win32::Foundation::ERROR_NOT_FOUND;
        use windows_sys::Win32::Security::Credentials::{
            CRED_TYPE_GENERIC, CREDENTIALW, CredFree, CredReadW,
        };
        let mut cred: *mut CREDENTIALW = std::ptr::null_mut();
        // SAFETY: a nul-terminated target and an out pointer; on success the buffer is freed with CredFree below.
        if unsafe { CredReadW(self.target.as_ptr(), CRED_TYPE_GENERIC, 0, &mut cred) } == 0 {
            return match last_error() {
                ERROR_NOT_FOUND => Ok(None),
                code => Err(SecretError::Store { code }),
            };
        }
        // SAFETY: CredReadW succeeded, so `cred` points to a credential whose blob has `CredentialBlobSize` bytes.
        let key = unsafe {
            let c = &*cred;
            let key = (c.CredentialBlobSize == 32 && !c.CredentialBlob.is_null()).then(|| {
                let mut k = [0u8; 32];
                k.copy_from_slice(std::slice::from_raw_parts(c.CredentialBlob, 32));
                k
            });
            CredFree(cred.cast());
            key
        };
        Ok(key)
    }

    fn set(&self, key: &[u8; 32]) -> Result<(), SecretError> {
        use windows_sys::Win32::Security::Credentials::{
            CRED_PERSIST_LOCAL_MACHINE, CRED_TYPE_GENERIC, CREDENTIALW, CredWriteW,
        };
        let mut target = self.target.clone();
        let mut user = wide("Prism Desktop");
        let mut blob = *key;
        let cred = CREDENTIALW {
            Type: CRED_TYPE_GENERIC,
            TargetName: target.as_mut_ptr(),
            CredentialBlobSize: 32,
            CredentialBlob: blob.as_mut_ptr(),
            Persist: CRED_PERSIST_LOCAL_MACHINE,
            UserName: user.as_mut_ptr(),
            ..Default::default()
        };
        // SAFETY: every pointer in `cred` points to a live buffer that outlives the call.
        if unsafe { CredWriteW(&cred, 0) } == 0 {
            return Err(SecretError::Store { code: last_error() });
        }
        Ok(())
    }

    fn delete(&self) -> Result<(), SecretError> {
        use windows_sys::Win32::Foundation::ERROR_NOT_FOUND;
        use windows_sys::Win32::Security::Credentials::{CRED_TYPE_GENERIC, CredDeleteW};
        // SAFETY: a nul-terminated target.
        if unsafe { CredDeleteW(self.target.as_ptr(), CRED_TYPE_GENERIC, 0) } == 0 {
            return match last_error() {
                ERROR_NOT_FOUND => Ok(()),
                code => Err(SecretError::Store { code }),
            };
        }
        Ok(())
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
pub(crate) fn new_key() -> [u8; 32] {
    let mut k = [0u8; 32];
    getrandom::getrandom(&mut k).expect("the system's random source works");
    k
}

/// The nonce, then the ciphertext and tag.
pub fn seal_session(key: &[u8; 32], s: &Session) -> Vec<u8> {
    let plain = serde_json::to_vec(&Sealed {
        cookie: s.cookie.clone(),
        visitor_data: s.visitor_data.clone(),
        data_sync_id: s.data_sync_id.clone(),
        auth_user: s.auth_user,
    })
    .expect("the session serializes");
    let mut nonce = [0u8; NONCE_LEN];
    getrandom::getrandom(&mut nonce).expect("the system's random source works");
    let sealed = Aes256Gcm::new(key.into())
        .encrypt(
            Nonce::from_slice(&nonce),
            Payload {
                msg: &plain,
                aad: AAD,
            },
        )
        .expect("AES-GCM seals");
    let mut out = nonce.to_vec();
    out.extend(sealed);
    out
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
pub(crate) fn session_text(key: &[u8; 32], s: &Session) -> String {
    format!("s:{}", STANDARD.encode(seal_session(key, s)))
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
            let k = new_key();
            keys.set(&k)?;
            k
        }
    };
    put_row(db.conn(), SESSION_KEY, &session_text(&key, s), now_ms)?;
    Ok(())
}

/// `None` when there is no key, no row or a row it cannot open, and on any store or db error.
pub fn load_session(keys: &dyn KeyStore, db: &Db) -> Option<Session> {
    let key = keys.get().ok()??;
    let value: String = db
        .conn()
        .query_row(
            "SELECT value FROM prefs WHERE store = ?1 AND key = ?2",
            params![PREFS_STORE, SESSION_KEY],
            |r| r.get(0),
        )
        .optional()
        .ok()??;
    let sealed = STANDARD.decode(value.strip_prefix("s:")?).ok()?;
    open_session(&key, &sealed)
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
