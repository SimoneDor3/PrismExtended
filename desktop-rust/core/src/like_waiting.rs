//! Likes that no reading of the account has shown yet (`LikeWaiting.kt`): they stay as the listener set them, and are
//! sent again.

use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, HashSet};

/// Sends before Prism stops sending one again, and says so once.
pub const MAX_TRIES: u32 = 3;
/// How long an unlike that was given up on keeps the song unliked here. Then the account's word goes again.
pub const GIVEN_UP_UNLIKE_MS: i64 = 7 * 24 * 3_600_000;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct WaitingLike {
    pub liked: bool,
    pub at: i64,
    pub tries: u32,
    /// The listener was told that it was given up on.
    pub told: bool,
}

pub type Waiting = BTreeMap<String, WaitingLike>;

#[derive(Debug, Default, PartialEq, Eq)]
pub struct Settle {
    /// What waits on.
    pub still: Waiting,
    /// To send again now, each a video id and whether it is liked.
    pub resend: Vec<(String, bool)>,
    /// Given up on with this reading: told once.
    pub given_up: Vec<String>,
}

/// What a reading of the account's liked songs (`remote`) makes of the likes that wait. `complete`: it was read to its
/// end; else one that isn't in it may be further down, and waits as it was.
pub fn settle(waiting: &Waiting, remote: &HashSet<String>, now_ms: i64, complete: bool) -> Settle {
    let mut out = Settle::default();
    for (id, w) in waiting {
        let in_remote = remote.contains(id);
        let mut w = w.clone();
        if complete || in_remote {
            if w.liked == in_remote {
                // It has landed.
                continue;
            }
            if w.told {
                if !w.liked && now_ms - w.at >= GIVEN_UP_UNLIKE_MS {
                    continue;
                }
            } else if w.tries >= MAX_TRIES {
                out.given_up.push(id.clone());
                w.told = true;
            } else {
                out.resend.push((id.clone(), w.liked));
                w.tries += 1;
            }
        }
        out.still.insert(id.clone(), w);
    }
    out
}
