//! Prism Desktop without its UI: the link, sync, library, player and data. Tests run without a GPU; the player's
//! tests need libmpv from `scripts/fetch-deps.ps1`.

pub mod player {
    pub mod mpv;
}
pub mod stream;
