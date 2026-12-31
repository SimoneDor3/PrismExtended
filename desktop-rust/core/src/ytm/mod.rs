//! Prism's port of Android's YouTube Music client, `data/innertube/` (D-031, plan S0.4): the JSON helpers, the models,
//! the readers and the requests, and the client that sends them as the signed-in account.

pub mod client;
pub mod json;
pub mod model;
pub mod music;
pub mod parser;
pub mod player_js;
pub mod playlist_edits;
pub mod read;
pub mod req;
pub mod search_rank;

pub use client::YtError;
