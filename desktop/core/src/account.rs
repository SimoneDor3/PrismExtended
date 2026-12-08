//! The YouTube Music account the phone signs the PC in to (`Handoff.signIn`, `Handoff.kt:472-486`): the session
//! sealed as D-016 says, the account's name, email and picture, the `InnerTube` client built from it, and sign-out
//! (`SettingsScreen.signOut`), which leaves nothing of the account on disk (F-003 AC-006, D-035).

use crate::db::{Db, DbError};
use crate::link::peer::{Clock, system_clock};
use crate::secrets::{self, KeyStore, SecretError};
use crate::ytm::client::{InnerTube, Locale, ORIGIN, Session};
use rusqlite::{OptionalExtension, params};
use std::collections::BTreeMap;
use std::fmt;
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};

/// What a sign-in carries (`Handoff.kt:793`); any other key is dropped.
pub const SIGN_IN_KEYS: &[&str] = &[
    "cookie",
    "visitor_data",
    "data_sync_id",
    "auth_user",
    "account_name",
    "account_email",
    "account_avatar",
];

/// The `prefs` store of the account. Device-only (D-027): it never syncs.
pub const PREFS_STORE: &str = "account";

/// Run in order, in one transaction, at sign-out and before a new sign-in is written.
pub const ACCOUNT_SCOPED: &[&str] = &["DELETE FROM prefs WHERE store = 'account'"];

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AccountInfo {
    pub name: String,
    pub email: String,
    /// The picture's URL, as sent.
    pub avatar: String,
    /// The phone's name.
    pub from: String,
}

#[derive(Debug)]
pub enum SignInError {
    NoCookie,
    Secret(SecretError),
}

impl fmt::Display for SignInError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            SignInError::NoCookie => write!(f, "the sign-in has no cookie"),
            SignInError::Secret(e) => write!(f, "the sign-in could not be saved: {e}"),
        }
    }
}

impl std::error::Error for SignInError {}

struct State {
    session: Option<Session>,
    /// Moves on at every sign-in and sign-out, so a client built before writes nothing after.
    epoch: u64,
}

/// The account of this PC. Lock order: its own lock, then the db's.
pub struct Accounts {
    db: Arc<Mutex<Db>>,
    keys: Arc<dyn KeyStore>,
    clock: Clock,
    locale: Locale,
    state: Mutex<State>,
}

/// Android's typed text (`BackupValue.kt:21-46`): a string only with the `s` tag.
fn text(v: Option<&&String>) -> Option<String> {
    v?.strip_prefix("s:").map(str::to_owned)
}

/// `ACCOUNT_SCOPED`, in one transaction.
fn clear(db: &mut Db) -> Result<(), SecretError> {
    let tx = db.conn_mut().transaction()?;
    for q in ACCOUNT_SCOPED {
        tx.execute_batch(q)?;
    }
    tx.commit()?;
    Ok(())
}

/// Truncates the WAL, so no frame keeps a deleted row. `WalBusy` when a reader held it.
fn checkpoint(db: &Db) -> Result<(), SecretError> {
    let busy = db
        .conn()
        .query_row("PRAGMA wal_checkpoint(TRUNCATE)", [], |r| {
            r.get::<_, i64>(0)
        })?;
    if busy != 0 {
        Err(SecretError::WalBusy)
    } else {
        Ok(())
    }
}

impl Accounts {
    pub fn open(db: Arc<Mutex<Db>>, keys: Arc<dyn KeyStore>) -> Accounts {
        Accounts::with(db, keys, system_clock(), Locale::system())
    }

    /// Loads the session. Without one it clears a half state (a crash mid sign-in or sign-out, or a key file
    /// deleted or unreadable): the key and the account's rows. On a read error it starts signed out for this run
    /// only and touches nothing: the next start tries again.
    pub fn with(
        db: Arc<Mutex<Db>>,
        keys: Arc<dyn KeyStore>,
        clock: Clock,
        locale: Locale,
    ) -> Accounts {
        let session = {
            let mut g = db.lock().unwrap_or_else(PoisonError::into_inner);
            match secrets::read_session(&*keys, &g) {
                Ok(Some(s)) => Some(s),
                Ok(None) => {
                    let _ = keys.delete();
                    let _ = clear(&mut g);
                    None
                }
                Err(_) => None,
            }
        };
        Accounts {
            db,
            keys,
            clock,
            locale,
            state: Mutex::new(State { session, epoch: 0 }),
        }
    }

    fn state(&self) -> MutexGuard<'_, State> {
        self.state.lock().unwrap_or_else(PoisonError::into_inner)
    }

    fn db(&self) -> MutexGuard<'_, Db> {
        self.db.lock().unwrap_or_else(PoisonError::into_inner)
    }

    pub fn session(&self) -> Option<Session> {
        self.state().session.clone()
    }

    pub fn locale(&self) -> Locale {
        self.locale.clone()
    }

    /// A session whose cookie holds `SAPISID` (`Settings.kt:2042`).
    pub fn signed_in(&self) -> bool {
        self.state()
            .session
            .as_ref()
            .is_some_and(|s| s.cookie.contains("SAPISID"))
    }

    /// `None` when there is no session; a missing row reads as `""`.
    pub fn account(&self) -> Result<Option<AccountInfo>, DbError> {
        let st = self.state();
        if st.session.is_none() {
            return Ok(None);
        }
        let db = self.db();
        let read = |key: &str| -> Result<String, DbError> {
            let v: Option<String> = db
                .conn()
                .query_row(
                    "SELECT value FROM prefs WHERE store = ?1 AND key = ?2",
                    params![PREFS_STORE, key],
                    |r| r.get(0),
                )
                .optional()?;
            Ok(v.as_deref()
                .and_then(|v| v.strip_prefix("s:"))
                .unwrap_or("")
                .to_owned())
        };
        Ok(Some(AccountInfo {
            name: read("account_name")?,
            email: read("account_email")?,
            avatar: read("account_avatar")?,
            from: read("signed_in_from")?,
        }))
    }

    /// [from]'s sign-in. A new key each time; the account's rows are replaced in one transaction. A sign-in that
    /// cannot be saved leaves the PC signed out (D-034).
    pub fn sign_in(
        &self,
        values: &BTreeMap<String, String>,
        from: &str,
    ) -> Result<AccountInfo, SignInError> {
        let mut st = self.state();
        let kept: BTreeMap<&str, &String> = values
            .iter()
            .filter(|(k, _)| SIGN_IN_KEYS.contains(&k.as_str()))
            .map(|(k, v)| (k.as_str(), v))
            .collect();
        let s = |k: &str| text(kept.get(k)).unwrap_or_default();
        let cookie = text(kept.get("cookie")).ok_or(SignInError::NoCookie)?;
        if cookie.trim().is_empty() {
            return Err(SignInError::NoCookie);
        }
        let session = Session {
            cookie,
            visitor_data: s("visitor_data"),
            data_sync_id: s("data_sync_id"),
            auth_user: kept
                .get("auth_user")
                .and_then(|v| v.strip_prefix("i:"))
                .and_then(|v| v.parse().ok())
                .unwrap_or(0),
        };
        let info = AccountInfo {
            name: s("account_name"),
            email: s("account_email"),
            avatar: s("account_avatar"),
            from: from.to_owned(),
        };
        let now = (self.clock)() as i64;
        let saved = (|| -> Result<(), SecretError> {
            let key = secrets::new_key()?;
            self.keys.set(&key)?;
            let mut db = self.db();
            let tx = db.conn_mut().transaction()?;
            for q in ACCOUNT_SCOPED {
                tx.execute_batch(q)?;
            }
            secrets::put_row(&tx, "session", &secrets::session_text(&key, &session)?, now)?;
            for (k, v) in [
                ("account_name", &info.name),
                ("account_email", &info.email),
                ("account_avatar", &info.avatar),
                ("signed_in_from", &info.from),
            ] {
                secrets::put_row(&tx, k, &format!("s:{v}"), now)?;
            }
            tx.commit()?;
            Ok(())
        })();
        if let Err(e) = saved {
            st.session = None;
            let _ = self.keys.delete();
            let mut db = self.db();
            let _ = clear(&mut db);
            let _ = checkpoint(&db);
            return Err(SignInError::Secret(e));
        }
        // The last account's rows were replaced: no WAL frame keeps them. A busy WAL is not the caller's error.
        let _ = checkpoint(&self.db());
        st.session = Some(session);
        st.epoch += 1;
        Ok(info)
    }

    /// Drops the session, deletes the key and the account's rows, then truncates the WAL. Every step runs; the
    /// first error is returned. The phone is not told: it stays signed in.
    pub fn sign_out(&self) -> Result<(), SecretError> {
        let mut st = self.state();
        st.session = None;
        st.epoch += 1;
        let key = self.keys.delete();
        let mut db = self.db();
        let rows = clear(&mut db);
        let wal = checkpoint(&db);
        key?;
        rows?;
        wal
    }

    pub fn client(self: &Arc<Self>) -> InnerTube {
        self.client_at(ORIGIN)
    }

    /// The account's client (anonymous unless [Accounts::signed_in]); a visitor id it fetches goes back into the
    /// stored session, if the account is still the one it was built for.
    pub fn client_at(self: &Arc<Self>, base_url: &str) -> InnerTube {
        let (session, epoch) = {
            let st = self.state();
            let session = st.session.clone().filter(|s| s.cookie.contains("SAPISID"));
            (session, st.epoch)
        };
        let me = Arc::downgrade(self);
        InnerTube::with_base_url(session, self.locale(), base_url).with_visitor_saver(Arc::new(
            move |visitor: &str| {
                if let Some(a) = me.upgrade() {
                    a.save_visitor(epoch, visitor);
                }
            },
        ))
    }

    fn save_visitor(&self, epoch: u64, visitor: &str) {
        let mut st = self.state();
        if st.epoch != epoch {
            return;
        }
        let Some(s) = st
            .session
            .as_mut()
            .filter(|s| s.visitor_data.trim().is_empty())
        else {
            return;
        };
        s.visitor_data = visitor.to_owned();
        let _ = secrets::save_session(&*self.keys, &self.db(), s, (self.clock)() as i64);
    }
}
