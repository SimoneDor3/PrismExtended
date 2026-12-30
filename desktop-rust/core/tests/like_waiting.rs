//! `LikeWaitingTest.kt`, and what Android's own code says of every case (`LibraryParityTest.kt`): likes that the account
//! doesn't show yet (F-003 AC-005).

use prism_core::like_waiting::{Waiting, WaitingLike, settle};
use serde_json::Value;
use std::collections::HashSet;

const NOW: i64 = 1_000_000;
const DAY: i64 = 24 * 3_600_000;

fn waiting(all: &[(&str, bool, u32, bool)]) -> Waiting {
    let one = |&(id, liked, tries, told): &(&str, bool, u32, bool)| {
        let w = WaitingLike {
            liked,
            at: NOW,
            tries,
            told,
        };
        (id.to_owned(), w)
    };
    all.iter().map(one).collect()
}

fn remote(ids: &[&str]) -> HashSet<String> {
    ids.iter().map(|id| id.to_string()).collect()
}

#[test]
fn f003_ac005_a_like_the_account_shows_has_landed_and_so_has_an_unlike_it_does_not() {
    let w = waiting(&[("a", true, 1, false), ("b", false, 1, false)]);
    let s = settle(&w, &remote(&["a"]), NOW, true);
    assert_eq!(s, Default::default());
    let told = waiting(&[("a", true, 3, true)]);
    assert!(settle(&told, &remote(&["a"]), NOW, true).still.is_empty());
}

#[test]
fn f003_ac005_one_not_landed_is_sent_again_three_times_and_then_told_once() {
    let w = waiting(&[("a", true, 1, false), ("b", false, 1, false)]);
    let s = settle(&w, &remote(&["b"]), NOW, true);
    assert_eq!(s.resend, [("a".into(), true), ("b".into(), false)]);
    assert!(s.still.values().all(|w| w.tries == 2) && s.given_up.is_empty());

    let third = settle(&waiting(&[("a", true, 3, false)]), &remote(&[]), NOW, true);
    assert_eq!(third.given_up, ["a"]);
    assert!(third.resend.is_empty() && third.still["a"].told);
    let after = settle(&third.still, &remote(&[]), NOW, true);
    assert!(after.given_up.is_empty() && after.resend.is_empty());
    assert!(after.still["a"].liked);
}

#[test]
fn f003_ac005_an_unlike_given_up_on_lasts_a_week_and_a_like_for_good() {
    let u = waiting(&[("u", false, 3, true)]);
    let after = |w: &Waiting, ids: &[&str], days| settle(w, &remote(ids), NOW + days * DAY, true);
    assert_eq!(after(&u, &["u"], 6).still.len(), 1);
    assert!(after(&u, &["u"], 8).still.is_empty());
    let l = waiting(&[("l", true, 3, true)]);
    assert_eq!(after(&l, &[], 30).still.len(), 1);
}

#[test]
fn f003_ac005_a_part_of_the_likes_says_nothing_of_those_it_does_not_have() {
    let w = waiting(&[
        ("a", true, 3, false),
        ("u", false, 1, false),
        ("v", false, 2, false),
        ("l", true, 1, false),
    ]);
    let s = settle(&w, &remote(&["u", "l"]), NOW, false);
    assert_eq!(s.still["a"], w["a"]);
    assert_eq!(s.still["v"], w["v"]);
    assert!(s.given_up.is_empty() && !s.still.contains_key("l"));
    assert_eq!(s.resend, [("u".into(), false)]);
}

#[test]
fn f003_ac005_parity_every_kind_of_waiting_like() {
    let all: Value =
        serde_json::from_str(include_str!("fixtures/parity/library_changes.json")).unwrap();
    let all = all["likes"].as_array().unwrap();
    assert_eq!(all.len(), 144);
    for c in all {
        let is = |what: &str| c[what].as_bool().unwrap();
        let mut w = waiting(&[(
            "a",
            is("liked"),
            c["tries"].as_u64().unwrap() as u32,
            is("told"),
        )]);
        w.get_mut("a").unwrap().at = NOW - c["ms"].as_i64().unwrap();
        let listed: &[&str] = if is("listed") { &["a"] } else { &[] };
        let s = settle(&w, &remote(listed), NOW, is("complete"));
        let still = s.still.get("a");
        let still = still.map(|w| serde_json::json!({"tries": w.tries, "told": w.told}));
        assert_eq!(still.unwrap_or_default(), c["still"], "{c}");
        assert_eq!(!s.resend.is_empty(), is("resend"), "{c}");
        assert_eq!(!s.given_up.is_empty(), is("given_up"), "{c}");
    }
}
