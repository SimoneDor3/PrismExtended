//! Port of Android's `PlaylistEdits.kt`: what YouTube Music's answer to a playlist edit says happened.

use crate::ytm::json::{self, find_all, find_first};
use serde_json::Value;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Outcome {
    /// So many of the songs sent went in; the rest were there already.
    Done(usize),
    /// YouTube said no: its message, else the status it gave.
    Refused(String),
    /// The answer doesn't say; the playlist itself has to be looked at.
    Unclear,
}

pub fn read(res: &Value, asked: usize) -> Outcome {
    let status = json::str_at(Some(res), &["status"]);
    if let Some(status) = status.as_ref().filter(|s| *s != "STATUS_SUCCEEDED") {
        return Outcome::Refused(message(res).unwrap_or_else(|| status.clone()));
    }
    match find_all(res, "playlistEditVideoAddedResultData").len() {
        // A list that names none: they were all in it already.
        0 if status.is_some() && res.get("playlistEditResults").is_some() => Outcome::Done(0),
        0 => Outcome::Unclear,
        added => Outcome::Done(added.min(asked)),
    }
}

/// The note YouTube shows with its answer ("This playlist can't be changed").
fn message(res: &Value) -> Option<String> {
    let of = |at, key| json::text(find_first(find_first(res, at)?, key));
    of("addToToastAction", "text").or_else(|| of("notificationActionRenderer", "responseText"))
}
