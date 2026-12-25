//! When a song whose stream dropped is tried again, a port of Android's `NetworkRetry.kt` (1.8.7): in place after a short
//! wait, three times; without a network it waits for one, and that uses up no try. Where Android then skips the song,
//! Prism Desktop stops on it (F-005 AC-009).

use std::time::Duration;

/// `NetworkRetry.BACKOFF_MS`.
const BACKOFF: [Duration; 3] = [
    Duration::from_millis(500),
    Duration::from_secs(2),
    Duration::from_secs(5),
];
/// `NetworkRetry.MAX_WAITS`.
const MAX_WAITS: usize = 10;
/// Played this far (seconds) past the place it failed, a song has all its tries again. A retry starts at that place, so
/// it can't clear its own count.
const CLEAR_AFTER: f64 = 30.0;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Step {
    Retry { after: Duration, last: bool },
    Wait,
    GiveUp,
}

/// The tries of the song that is playing.
#[derive(Debug, Default)]
pub(crate) struct Retry {
    tries: usize,
    waits: usize,
    failed_at: f64,
}

impl Retry {
    /// The song stopped `at` seconds.
    pub(crate) fn failed(&mut self, at: f64, online: bool) -> Step {
        self.failed_at = at;
        if !online {
            self.waits += 1;
            return if self.waits <= MAX_WAITS {
                Step::Wait
            } else {
                Step::GiveUp
            };
        }
        let Some(after) = BACKOFF.get(self.tries) else {
            return Step::GiveUp;
        };
        self.tries += 1;
        Step::Retry {
            after: *after,
            last: self.tries == BACKOFF.len(),
        }
    }

    /// Called while it plays, `at` seconds.
    pub(crate) fn playing(&mut self, at: f64) {
        if (self.tries, self.waits) != (0, 0) && at - self.failed_at >= CLEAR_AFTER {
            *self = Retry::default();
        }
    }
}

/// Android's `NetworkRetryTest`.
#[cfg(test)]
mod tests {
    use super::*;

    fn retry(ms: u64, last: bool) -> Step {
        let after = Duration::from_millis(ms);
        Step::Retry { after, last }
    }

    #[test]
    fn f005_ac009_three_tries_each_after_a_longer_wait() {
        let mut r = Retry::default();
        let steps = [(); 4].map(|_| r.failed(40.0, true));
        assert_eq!(
            steps,
            [
                retry(500, false),
                retry(2000, false),
                retry(5000, true),
                Step::GiveUp
            ]
        );
    }

    #[test]
    fn f005_ac009_waiting_for_the_network_uses_no_try_and_has_an_end() {
        let mut r = Retry::default();
        for _ in 0..MAX_WAITS {
            assert_eq!(r.failed(40.0, false), Step::Wait);
        }
        assert_eq!(r.failed(40.0, false), Step::GiveUp);
        assert_eq!(r.failed(40.0, true), retry(500, false));
    }

    #[test]
    fn f005_ac009_only_playing_well_past_the_place_starts_the_count_again() {
        let mut r = Retry::default();
        for _ in 0..3 {
            r.failed(40.0, true);
            r.playing(41.0);
        }
        assert_eq!(r.failed(41.0, true), Step::GiveUp);
        r.playing(71.0);
        assert_eq!(r.failed(75.0, true), retry(500, false));
    }
}
