//! The queue's rules (plan S2.2, F-005 AC-004), as Android's `HistoryShuffleOrderTest`, `Queue189Test`,
//! `QueueAddOrderTest` and `ShuffleTapPlayedTest` have them. Songs are named by one letter.

use prism_core::player::queue::{By, Item, Kind, Queue, Repeat, Source};
use prism_core::ytm::model::Song;

fn song(id: &str) -> Song {
    Song::new(id.to_owned(), id.to_uppercase())
}

fn songs(ids: &str) -> Vec<Song> {
    ids.chars().map(|c| song(&c.to_string())).collect()
}

fn list(kind: Kind, origin: &str) -> Source {
    Source {
        kind,
        title: "A list".into(),
        origin: Some(origin.to_owned()),
    }
}

/// `ids` playing from `from`, in order.
fn queue(ids: &str, from: usize) -> Queue {
    let mut q = Queue::default();
    q.start(songs(ids), from, list(Kind::Playlist, "PL1"), false);
    q
}

fn shuffled(ids: &str, from: usize) -> Queue {
    let mut q = queue(ids, from);
    q.toggle_shuffle();
    q
}

fn ids(items: &[&Item]) -> String {
    items.iter().map(|i| i.song.id.as_str()).collect()
}

/// "heard [playing] to come".
fn look(q: &Queue) -> String {
    let now = q.current().map_or("", |i| &i.song.id);
    format!("{}[{now}]{}", ids(&q.played()), ids(&q.upcoming()))
}

fn key(q: &Queue, id: &str) -> u64 {
    let all = [q.played(), q.current().into_iter().collect(), q.upcoming()].concat();
    all.iter().find(|i| i.song.id == id).unwrap().key
}

fn sorted(s: &str) -> String {
    let mut c: Vec<char> = s.chars().collect();
    c.sort_unstable();
    c.into_iter().collect()
}

/// Plays to the end, as if every song ended by itself.
fn rest(q: &mut Queue) -> String {
    let mut out = String::new();
    while q.ended() {
        out += &q.current().unwrap().song.id;
        assert!(out.len() < 100, "it never ends");
    }
    out
}

#[test]
fn f005_ac004_next_previous_and_the_end() {
    let mut q = queue("abc", 1);
    assert_eq!(look(&q), "a[b]c");
    q.next();
    assert_eq!(look(&q), "ab[c]");
    q.next();
    assert_eq!(look(&q), "ab[c]", "nothing after the last");
    assert!(!q.ended());
    assert!(q.previous() && q.previous());
    assert!(!q.previous(), "nothing before the first");
    assert_eq!(rest(&mut q), "bc");
    q.from_the_top();
    assert_eq!(look(&q), "[a]bc");
}

#[test]
fn f005_ac004_repeat_goes_off_all_one() {
    let mut q = queue("abc", 2);
    q.cycle_repeat();
    assert_eq!(q.repeat(), Repeat::All);
    assert_eq!(q.coming().unwrap().song.id, "a");
    assert!(q.ended());
    assert_eq!(look(&q), "[a]bc");
    assert!(q.previous());
    assert_eq!(look(&q), "ab[c]", "round to the last");

    q.cycle_repeat();
    assert_eq!(q.repeat(), Repeat::One);
    assert!(q.ended());
    assert_eq!(look(&q), "ab[c]", "the same song again");
    q.next();
    assert_eq!(look(&q), "ab[c]", "Next goes on as if repeat were off");
    assert!(q.previous());
    assert_eq!(look(&q), "a[b]c");

    q.cycle_repeat();
    assert_eq!(q.repeat(), Repeat::Off);
}

#[test]
fn f005_ac004_play_next_goes_after_the_playing_song() {
    let mut q = queue("abc", 0);
    q.play_next(songs("xy"));
    assert_eq!(look(&q), "[a]xybc");
    q.play_next(songs("z"));
    assert_eq!(look(&q), "[a]zxybc");
    // One already coming up moves up, and only its first copy.
    q.play_next(songs("c"));
    assert_eq!(look(&q), "[a]czxyb");
    q.add_to_queue(songs("c"));
    q.play_next(songs("bc"));
    assert_eq!(look(&q), "[a]bczxyc");
    // Next already: nothing moves, the rows stay the same ones.
    let before = key(&q, "b");
    q.play_next(songs("bc"));
    assert_eq!(look(&q), "[a]bczxyc");
    assert_eq!(key(&q, "b"), before);
    // Once it plays it is no longer one of the listener's to come.
    assert_eq!(q.upcoming()[0].by, By::Listener);
    q.next();
    assert_eq!(q.current().unwrap().by, By::List);
}

#[test]
fn f005_ac004_shuffled_play_next_is_next_and_adds_go_last() {
    for _ in 0..50 {
        let mut q = shuffled("abcdefgh", 3);
        q.next();
        q.next();
        let heard = ids(&q.played());
        let coming = ids(&q.upcoming());
        q.play_next(songs("xy"));
        assert_eq!(ids(&q.upcoming()), format!("xy{coming}"));
        q.add_to_queue(songs("z"));
        assert_eq!(ids(&q.upcoming()), format!("xy{coming}z"));
        assert_eq!(ids(&q.played()), heard, "what was heard stays heard");
    }
}

#[test]
fn f005_ac004_add_to_queue_goes_last_or_plays() {
    let mut q = queue("abc", 1);
    q.add_to_queue(songs("x"));
    q.add_to_queue(songs("yz"));
    assert_eq!(look(&q), "a[b]cxyz");

    let mut q = Queue::default();
    q.add_to_queue(songs("x"));
    assert_eq!((look(&q).as_str(), q.source().kind), ("[x]", Kind::Single));
    let mut q = Queue::default();
    q.play_next(songs("xy"));
    assert_eq!((look(&q).as_str(), q.source().kind), ("[x]y", Kind::Other));
    q.play_next(Vec::new());
    q.add_to_queue(Vec::new());
    q.start(Vec::new(), 0, Source::default(), false);
    assert_eq!(look(&q), "[x]y", "no songs change nothing");
}

#[test]
fn f005_ac004_remove_and_clear() {
    let mut q = queue("abcde", 2);
    q.remove(key(&q, "a"));
    q.remove(key(&q, "d"));
    assert_eq!(look(&q), "b[c]e");
    q.remove(key(&q, "c"));
    assert_eq!(look(&q), "b[c]e", "the playing song stays");
    q.remove(999);
    q.skip_to(999);
    q.clear_after(999);
    q.move_beside(999, key(&q, "b"), true);
    assert_eq!(look(&q), "b[c]e", "a row that is gone changes nothing");
    q.clear_after(key(&q, "c"));
    assert_eq!(look(&q), "b[c]");

    let mut q = queue("abcde", 2);
    q.clear_after(key(&q, "a"));
    assert_eq!(look(&q), "a[c]");

    for _ in 0..50 {
        let mut q = shuffled("abcdef", 2);
        q.next();
        let coming = ids(&q.upcoming());
        q.remove(q.upcoming()[1].key);
        assert_eq!(ids(&q.upcoming()), coming[..1].to_owned() + &coming[2..]);
        q.remove(q.played()[0].key);
        assert_eq!(ids(&q.upcoming()), coming[..1].to_owned() + &coming[2..]);
        assert!(q.played().is_empty());
        q.clear_after(q.current().unwrap().key);
        assert!(q.upcoming().is_empty());
    }
    q.clear();
    assert!(q.is_empty() && q.current().is_none() && q.coming().is_none());
    q.next();
    q.again();
    q.from_the_top();
    assert!(!q.previous() && !q.ended());
}

/// `IssueFixes1811Test`'s `undoSpot` cases, through the queue.
#[test]
fn f005_ac004_undo_puts_a_removed_song_back_where_it_was() {
    let mut q = queue("abcd", 1);
    q.remove(key(&q, "c"));
    assert_eq!(q.removed().unwrap().song.id, "c");
    q.undo_remove();
    assert_eq!(look(&q), "a[b]cd");
    assert!(q.removed().is_none());
    q.undo_remove();
    assert_eq!(look(&q), "a[b]cd", "once");

    q.remove(key(&q, "a"));
    q.undo_remove();
    assert_eq!(look(&q), "a[b]cd", "one already heard stays behind");

    // The song before it has played meanwhile: it is still to come.
    q.remove(key(&q, "c"));
    q.next();
    q.undo_remove();
    assert_eq!(look(&q), "ab[d]c");

    // Both its neighbours are gone.
    let mut q = queue("abcde", 0);
    q.remove(key(&q, "c"));
    q.move_beside(key(&q, "b"), key(&q, "a"), false);
    q.clear_after(key(&q, "a"));
    q.undo_remove();
    assert_eq!(look(&q), "b[a]c");

    q.remove(key(&q, "c"));
    q.start(songs("xy"), 0, Source::default(), false);
    q.undo_remove();
    assert_eq!(look(&q), "[x]y", "not into another queue");
    q.remove(key(&q, "y"));
    q.clear();
    q.undo_remove();
    assert!(q.is_empty());

    for _ in 0..50 {
        let mut q = shuffled("abcdef", 2);
        q.next();
        let was = look(&q);
        for row in [q.upcoming()[1].key, q.played()[0].key] {
            q.remove(row);
            assert_ne!(look(&q), was);
            q.undo_remove();
            assert_eq!(look(&q), was);
        }
        q.toggle_shuffle();
        assert_eq!(sorted(&look(&q)), sorted(&was));
        let list = [q.played(), q.current().into_iter().collect(), q.upcoming()].concat();
        assert_eq!(ids(&list), "abcdef", "and in the list behind the order");
    }
}

#[test]
fn f005_ac004_a_dragged_song_moves_in_the_play_order() {
    let mut q = queue("abcde", 1);
    q.move_beside(key(&q, "e"), key(&q, "c"), false);
    assert_eq!(look(&q), "a[b]ecd");
    q.move_beside(key(&q, "e"), key(&q, "d"), true);
    assert_eq!(look(&q), "a[b]cde");
    q.move_beside(key(&q, "a"), key(&q, "d"), true);
    assert_eq!(look(&q), "[b]cdae");
    q.move_beside(key(&q, "b"), key(&q, "d"), true);
    assert_eq!(look(&q), "cd[b]ae", "the playing song keeps playing");
    q.move_beside(key(&q, "b"), key(&q, "b"), true);
    assert_eq!(look(&q), "cd[b]ae");

    for _ in 0..50 {
        let mut q = shuffled("abcdef", 0);
        let up = ids(&q.upcoming());
        let (first, last) = (q.upcoming()[0].key, q.upcoming()[4].key);
        q.move_beside(last, first, false);
        assert_eq!(ids(&q.upcoming()), up[4..].to_owned() + &up[..4]);
        // Unshuffled, the list is as it was.
        q.toggle_shuffle();
        assert_eq!(look(&q), "[a]bcdef");
    }
}

#[test]
fn f005_ac004_shuffle_plays_every_song_once_from_the_playing_one() {
    let mut orders = std::collections::HashSet::new();
    for _ in 0..50 {
        let mut q = queue("abcdefgh", 4);
        q.toggle_shuffle();
        assert!(q.shuffled());
        assert_eq!(q.current().unwrap().song.id, "e");
        assert!(q.played().is_empty());
        let order = rest(&mut q);
        assert_eq!(sorted(&order), "abcdfgh");
        orders.insert(order);
        // Previous goes back through what was heard.
        let last = ids(&q.played());
        assert!(q.previous());
        assert!(last.ends_with(&q.current().unwrap().song.id));
        // Off again: the list's own order, from this song.
        q.toggle_shuffle();
        assert_eq!(
            sorted(&look(&q).replace(['[', ']'], "")),
            look(&q).replace(['[', ']'], "")
        );
    }
    assert!(orders.len() > 25, "only {} orders of 50", orders.len());
}

#[test]
fn f005_ac004_a_list_started_shuffled() {
    let mut firsts = std::collections::HashSet::new();
    for _ in 0..100 {
        let mut q = Queue::default();
        q.start(songs("abcd"), 0, list(Kind::Album, "AL1"), true);
        firsts.insert(q.current().unwrap().song.id.clone());
        assert_eq!(q.upcoming().len(), 3);

        // A song tapped in the list playing shuffled keeps it shuffled, from that song.
        q.start(songs("abcd"), 2, list(Kind::Album, "AL1"), false);
        assert!(q.shuffled());
        assert_eq!(q.current().unwrap().song.id, "c");
        assert_eq!(sorted(&ids(&q.upcoming())), "abd");
        // Another list doesn't.
        q.start(songs("abcd"), 2, list(Kind::Album, "AL2"), false);
        assert!(!q.shuffled());
        assert_eq!(look(&q), "ab[c]d");
    }
    assert_eq!(firsts.len(), 4, "it starts on any of them");
}

#[test]
fn f005_ac004_picking_a_row() {
    let mut q = queue("abcde", 0);
    q.skip_to(key(&q, "d"));
    assert_eq!(look(&q), "abc[d]e");
    q.skip_to(key(&q, "b"));
    assert_eq!(look(&q), "a[b]cde");

    for _ in 0..50 {
        let mut q = shuffled("abcdef", 0);
        q.next();
        let (heard, now) = (ids(&q.played()), q.current().unwrap().song.id.clone());
        let coming = ids(&q.upcoming());
        // Ahead: what was passed over still plays, and Previous comes back.
        q.skip_to(q.upcoming()[2].key);
        assert_eq!(ids(&q.played()), format!("{heard}{now}"));
        assert_eq!(ids(&q.upcoming()), coming[..2].to_owned() + &coming[3..]);
        // Already heard: every other song follows it.
        q.skip_to(key(&q, "a"));
        assert!(q.played().is_empty());
        assert_eq!(sorted(&ids(&q.upcoming())), "bcdef");
    }
}

#[test]
fn f005_ac004_greyed_out_songs_stay_out() {
    let grey = |ids: &str, out: &str| -> Vec<Song> {
        let mut s = songs(ids);
        s.iter_mut()
            .for_each(|s| s.unavailable = out.contains(&s.id));
        s
    };
    let start = |out: &str, from: usize| {
        let mut q = Queue::default();
        q.start(grey("abcde", out), from, Source::default(), false);
        look(&q)
    };
    assert_eq!(start("ac", 3), "b[d]e");
    assert_eq!(start("ac", 2), "b[c]de", "the one picked is tried");
    assert_eq!(start("abcde", 1), "a[b]cde", "all of them: as they are");
    for _ in 0..50 {
        let mut q = Queue::default();
        q.start(grey("abcde", "abde"), 4, Source::default(), true);
        assert_eq!(look(&q), "[c]");
    }
    let mut q = queue("ab", 0);
    q.add_to_queue(grey("xy", "x"));
    q.play_next(grey("z", "z"));
    assert_eq!(look(&q), "[a]zby");
}

#[test]
fn f005_ac004_a_songs_radio_keeps_what_was_heard() {
    // The song playing goes on, and what was to come makes way.
    let mut q = queue("abcd", 2);
    q.play_radio(song("c"));
    assert_eq!((look(&q).as_str(), q.source().kind), ("ab[c]", Kind::Radio));
    // Another song's: the one playing was heard too.
    let mut q = shuffled("abcd", 0);
    q.next();
    let second = q.current().unwrap().song.id.clone();
    q.play_radio(song("x"));
    assert_eq!(look(&q), format!("a{second}[x]"));
    assert!(!q.shuffled());
    let mut q = Queue::default();
    q.play_radio(song("x"));
    assert_eq!((look(&q).as_str(), q.source().kind), ("[x]", Kind::Radio));
}

#[test]
fn f005_ac004_the_queue_names_the_song_whose_radio_follows() {
    let named = |q: &Queue| q.then_radio().map(|s| s.id.clone());
    assert_eq!(named(&Queue::default()), None);
    // From the last song of a list, or the one song played by itself.
    let mut q = queue("abc", 0);
    assert_eq!(named(&q).as_deref(), Some("c"));
    let mut one = Queue::default();
    one.start(songs("a"), 0, list(Kind::Single, "a"), false);
    assert_eq!(named(&one).as_deref(), Some("a"));
    // A list that repeats never reaches its radio.
    while q.repeat() != Repeat::All {
        q.cycle_repeat();
    }
    assert_eq!(named(&q), None);
}

#[test]
fn f004_ac003_the_rest_of_a_long_list_joins_it() {
    let mut q = queue("abc", 0);
    q.start(songs("abc"), 0, list(Kind::Playlist, "long"), false);
    q.add_to_queue(songs("x"));
    q.add_rest("other", songs("z"));
    q.add_rest("long", songs("de"));
    // Behind the list's own songs, before what the listener added after them.
    assert_eq!(look(&q), "[a]bcdex");
    // Playing on: still where the list ends.
    q.next();
    q.next();
    q.add_rest("long", songs("f"));
    assert_eq!(look(&q), "ab[c]defx");
}

#[test]
fn f004_ac003_the_rest_of_a_shuffled_list_plays_once_and_after_the_playing_song() {
    let mut q = queue("abc", 0);
    q.start(songs("abc"), 0, list(Kind::Playlist, "long"), true);
    let first = q.current().unwrap().song.id.clone();
    q.add_rest("long", songs("defgh"));
    assert_eq!(q.current().unwrap().song.id, first);
    assert_eq!(
        sorted(&format!("{first}{}", ids(&q.upcoming()))),
        "abcdefgh"
    );
    assert!(q.played().is_empty());
}

#[test]
fn f003_ac003_a_song_that_is_not_for_the_listener_is_passed_over_only_when_it_starts_by_itself() {
    let not = |ids: &str| {
        let ids = ids.chars().map(|c| c.to_string());
        std::sync::Arc::new(ids.collect::<std::collections::HashSet<_>>())
    };
    let mut q = queue("abcde", 0);
    q.set_disliked(not("bcx"));
    assert!(q.ended());
    assert_eq!(look(&q), "abc[d]e");
    // The Next button and a tap play it.
    let mut q = queue("abc", 0);
    q.set_disliked(not("b"));
    q.next();
    assert_eq!(look(&q), "a[b]c");
    q.skip_to(key(&q, "b"));
    assert_eq!(look(&q), "a[b]c");
    // Nothing comes after it: it plays.
    let mut q = queue("ab", 0);
    q.set_disliked(not("ab"));
    assert!(q.ended());
    assert_eq!(look(&q), "a[b]");
    // Round and round, with nothing else in the list, it still ends somewhere.
    q.cycle_repeat();
    assert!(q.ended());
    // The one playing again and again was chosen.
    let mut q = queue("ab", 0);
    q.set_disliked(not("a"));
    q.cycle_repeat();
    q.cycle_repeat();
    assert!(q.ended());
    assert_eq!(look(&q), "[a]b");
}
