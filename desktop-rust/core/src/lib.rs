//! Prism Desktop without its UI: the link, sync, library, player and data. Tests run without a GPU; the player's
//! tests need libmpv from `scripts/fetch-deps.ps1`.

pub mod about;
pub mod account;
pub mod db;
pub mod home;
pub mod library;
pub mod link {
    pub mod bring;
    pub mod crypto;
    pub mod mdns;
    pub mod peer;
    pub mod wire;
}
pub mod player {
    pub mod engine;
    pub mod mpv;
    pub mod queue;
    mod retry;
}
pub mod like_waiting;
pub mod liked_merge;
pub mod my_library;
pub mod net;
pub mod pages;
pub mod palette;
pub mod plays;
pub mod search;
pub mod secrets;
pub mod stream;
pub mod sync {
    pub mod bundle;
    pub mod merge;
}
pub mod taste;
pub mod updater;
pub mod ytm;
