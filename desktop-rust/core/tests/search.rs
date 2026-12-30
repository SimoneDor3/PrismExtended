//! Plan S2.7, F-004 AC-001: Search's worker, against a YouTube Music on this PC, and what it keeps in the database.

use prism_core::db::Db;
use prism_core::search::{Ask, Found, KEEP_OPENED, KEEP_SEARCHES, Paging, Search, State, Trouble};
use prism_core::taste::{known, your_artists};
use prism_core::ytm::model::{BrowseItem, Song};
use prism_core::ytm::req::SearchFilter::{self, *};
use prism_core::ytm::search_rank::{KnownArtist, norm};
use serde_json::Value;
use std::collections::BTreeMap;
use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering::SeqCst};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use ytm_server::{Asked, Seen, music};

mod ytm_server;

const DAY: i64 = 86_400_000;
const NOW: i64 = 1_800_000_000_000;

type Kept = Arc<Mutex<Db>>;

fn db() -> Kept {
    Arc::new(Mutex::new(Db::open_in_memory().unwrap()))
}

fn sql(db: &Kept, text: &str) {
    db.lock().unwrap().conn().execute_batch(text).unwrap();
}

fn setting(db: &Kept, store: &str, key: &str, value: &str) {
    let db = db.lock().unwrap();
    db.conn()
        .execute(
            "INSERT OR REPLACE INTO prefs (store, key, value, changed_at) VALUES (?1, ?2, ?3, 1)",
            [store, key, value],
        )
        .unwrap();
}

/// Search on `db`, asking a YouTube Music that gives what `answer` says.
fn search(
    db: &Kept,
    answer: impl Fn(&Asked) -> (u16, String) + Send + Sync + 'static,
) -> (Search, Seen) {
    let (music, seen) = music(false, answer);
    let music = Arc::new(music);
    let source = Arc::new(move || music.clone());
    let clock = Arc::new(|| NOW as u64);
    let s = Search::start(db.clone(), source, clock, || {}).unwrap();
    (s, seen)
}

/// The state once `is` holds of it.
fn when(s: &Search, what: &str, is: impl Fn(&State) -> bool) -> Arc<State> {
    let begun = Instant::now();
    loop {
        let state = s.state();
        if is(&state) {
            return state;
        }
        assert!(
            begun.elapsed() < Duration::from_secs(10),
            "{what}: {state:?}"
        );
        std::thread::sleep(Duration::from_millis(5));
    }
}

fn find(s: &Search, number: u64, query: &str, filter: SearchFilter) -> Arc<State> {
    s.ask(Ask::Find {
        number,
        query: query.into(),
        filter,
    });
    when(s, query, |st| {
        st.results.as_ref().is_some_and(|r| r.number == number)
    })
}

fn row(title: &str, id: &str, explicit: bool) -> String {
    let badge = match explicit {
        true => {
            r#","badges":[{"musicInlineBadgeRenderer":{"icon":{"iconType":"MUSIC_EXPLICIT_BADGE"}}}]"#
        }
        false => "",
    };
    format!(
        r#"{{"musicResponsiveListItemRenderer":{{"flexColumns":[
        {{"musicResponsiveListItemFlexColumnRenderer":{{"text":{{"runs":[{{"text":"{title}"}}]}}}}}},
        {{"musicResponsiveListItemFlexColumnRenderer":{{"text":{{"runs":[{{"text":"Somebody"}}]}}}}}}],
        "playlistItemData":{{"videoId":"{id}"}}{badge}}}}}"#
    )
}

fn shelf(rows: &[String], next: Option<&str>) -> (u16, String) {
    let next = next.map_or(String::new(), |t| {
        format!(r#","continuations":[{{"nextContinuationData":{{"continuation":"{t}"}}}}]"#)
    });
    (
        200,
        format!(
            r#"{{"contents":{{"musicShelfRenderer":{{"contents":[{}]{next}}}}}}}"#,
            rows.join(",")
        ),
    )
}

fn typed(texts: &[&str], rows: &[String]) -> (u16, String) {
    let texts = texts.iter().map(|t| {
        format!(r#"{{"searchSuggestionRenderer":{{"suggestion":{{"runs":[{{"text":"{t}"}}]}}}}}}"#)
    });
    let all: Vec<String> = texts.chain(rows.iter().cloned()).collect();
    (200, format!(r#"{{"contents":[{}]}}"#, all.join(",")))
}

fn nothing() -> (u16, String) {
    (200, "{}".into())
}

fn item(id: &str) -> BrowseItem {
    BrowseItem::Song {
        song: Song::new(id.into(), id.into()),
        plays: None,
    }
}

fn titles(items: &[BrowseItem]) -> Vec<&str> {
    items.iter().map(BrowseItem::title).collect()
}

fn list(s: &State) -> Vec<&str> {
    match &s.results.as_ref().unwrap().found {
        Found::List(items) => titles(items),
        other => panic!("{other:?}"),
    }
}

// ---------------------------------------------------------------- what is kept

#[test]
fn f004_ac001_searches_are_kept_newest_first_and_each_once() {
    let db = db();
    let (s, _) = search(&db, |_| nothing());
    for (i, q) in ["one", "two\nlines", "one "].into_iter().enumerate() {
        find(&s, i as u64 + 1, q, Songs);
    }
    assert_eq!(s.state().searches, ["one", "two lines"]);
    // After a restart too.
    let (s, _) = search(&db, |_| nothing());
    when(&s, "kept", |s| s.searches == ["one", "two lines"]);
    s.ask(Ask::Forget("one".into()));
    when(&s, "forgotten", |s| s.searches == ["two lines"]);
    for i in 0..KEEP_SEARCHES as u64 + 5 {
        find(&s, i + 10, &format!("q{i}"), Songs);
    }
    assert_eq!(s.state().searches.len(), KEEP_SEARCHES);
    s.ask(Ask::ForgetAll);
    when(&s, "all forgotten", |s| s.searches.is_empty());
    let (s, _) = search(&db, |_| nothing());
    s.ask(Ask::Shown);
    find(&s, 1, " ", Songs);
    assert!(s.state().searches.is_empty());
}

#[test]
fn f004_ac001_what_was_opened_is_kept_newest_first() {
    let db = db();
    let (s, _) = search(&db, |_| nothing());
    for i in 0..KEEP_OPENED + 2 {
        s.ask(Ask::Opened(item(&format!("song{i}"))));
    }
    s.ask(Ask::Opened(item("song5")));
    let first = |s: &State| s.opened.first().map(|i| i.id().to_owned());
    when(&s, "opened", |s| first(s).as_deref() == Some("song5"));
    assert_eq!(s.state().opened.len(), KEEP_OPENED);
    s.ask(Ask::ForgetOpened("song5".into()));
    when(&s, "forgotten", |s| first(s).as_deref() == Some("song13"));
    let (s, _) = search(&db, |_| nothing());
    when(&s, "kept", |s| s.opened.len() == KEEP_OPENED - 1);
}

#[test]
fn f004_ac001_nothing_is_kept_while_history_is_paused() {
    let db = db();
    setting(
        &db,
        "settings",
        "history_paused_until",
        &format!("l:{}", NOW + 1),
    );
    let (s, _) = search(&db, |_| nothing());
    s.ask(Ask::Opened(item("song")));
    find(&s, 1, "secret", Songs);
    assert_eq!((s.state().searches.len(), s.state().opened.len()), (0, 0));
    // A pause that is over.
    setting(&db, "settings", "history_paused_until", &format!("l:{NOW}"));
    find(&s, 2, "open", Songs);
    assert_eq!(s.state().searches, ["open"]);
}

// ---------------------------------------------------------------- while typing

#[test]
fn f004_ac001_the_listeners_own_come_first_and_each_completion_once() {
    let db = db();
    setting(
        &db,
        "artist_prefs",
        "favorites",
        r#"s:[{"id":"UC1","name":"Daft Punk"}]"#,
    );
    setting(&db, "search", "q", "s:daft punk live\nhalo");
    let (s, _) = search(&db, |_| {
        typed(
            &[
                "daft p",
                "daft punk",
                "daft punk get lucky",
                "daft punk around",
            ],
            &[row("One", "aaaaaaaaaa1", false)],
        )
    });
    s.ask(Ask::Typed("daft p".into()));
    let st = when(&s, "answered", |s| !s.suggestions.items.is_empty());
    assert_eq!(
        st.suggestions.texts,
        ["daft punk live", "Daft Punk", "daft punk get lucky"]
    );
    assert_eq!(titles(&st.suggestions.items), ["One"]);
    s.ask(Ask::Typed("  ".into()));
    when(&s, "emptied", |s| s.suggestions == Default::default());
}

#[test]
fn f004_ac001_only_the_last_of_quick_typing_is_sent() {
    let db = db();
    let (s, seen) = search(&db, |a| typed(&[&format!("{} yes", a.text)], &[]));
    for q in ["d", "da", "daf", "daft"] {
        s.ask(Ask::Typed(q.into()));
    }
    when(&s, "answered", |s| s.suggestions.texts == ["daft yes"]);
    let sent: Vec<String> = seen
        .lock()
        .unwrap()
        .iter()
        .map(|a| a.text.clone())
        .collect();
    assert_eq!(sent, ["daft"]);
}

#[test]
fn f004_ac001_without_an_answer_the_listeners_own_stay() {
    let db = db();
    setting(&db, "search", "q", "s:halo beyonce");
    let (s, seen) = search(&db, |_| (403, "Sorry...".into()));
    s.ask(Ask::Typed("halo".into()));
    when(&s, "own", |s| s.suggestions.texts == ["halo beyonce"]);
    when(&s, "refused", |_| !seen.lock().unwrap().is_empty());
    std::thread::sleep(Duration::from_millis(100));
    assert_eq!(s.state().suggestions.texts, ["halo beyonce"]);
}

// ---------------------------------------------------------------- results

#[test]
fn f004_ac001_a_list_grows_by_its_pages_and_ends() {
    let db = db();
    let (s, _) = search(&db, |a| match a.text.as_str() {
        "halo" => shelf(&[row("A", "aaaaaaaaaa1", false)], Some("P2")),
        "P2" => shelf(
            &[
                row("A", "aaaaaaaaaa1", false),
                row("B", "aaaaaaaaaa2", false),
            ],
            Some("P3"),
        ),
        // Nothing new: the end, whatever it says.
        _ => shelf(&[row("B", "aaaaaaaaaa2", false)], Some("P4")),
    });
    assert_eq!(list(&find(&s, 1, "halo", Songs)), ["A"]);
    // One that is for another search asks nothing.
    s.ask(Ask::More { number: 7 });
    s.ask(Ask::More { number: 1 });
    s.ask(Ask::More { number: 1 });
    let next = |s: &State| s.results.as_ref().unwrap().next.clone();
    let st = when(&s, "page 2", |s| next(s).as_deref() == Some("P3"));
    assert_eq!(list(&st), ["A", "B"]);
    s.ask(Ask::More { number: 1 });
    let st = when(&s, "the end", |s| next(s).is_none());
    assert_eq!(list(&st), ["A", "B"]);
}

#[test]
fn f004_ac001_a_page_that_fails_can_be_asked_for_again() {
    let db = db();
    let asked = AtomicUsize::new(0);
    let (s, _) = search(&db, move |a| match a.text.as_str() {
        "halo" => shelf(&[row("A", "aaaaaaaaaa1", false)], Some("P2")),
        _ if asked.fetch_add(1, SeqCst) == 0 => (500, "{}".into()),
        _ => shelf(&[row("B", "aaaaaaaaaa2", false)], None),
    });
    find(&s, 1, "halo", Songs);
    s.ask(Ask::More { number: 1 });
    let paging = |s: &State| s.results.as_ref().unwrap().paging;
    let st = when(&s, "failed", |s| paging(s) == Paging::Failed);
    assert_eq!(list(&st), ["A"]);
    s.ask(Ask::More { number: 1 });
    let st = when(&s, "again", |s| paging(s) == Paging::Idle);
    assert_eq!(list(&st), ["A", "B"]);
}

#[test]
fn f004_ac001_a_refused_search_says_so_and_the_next_one_works() {
    let db = db();
    let refused = Arc::new(AtomicU64::new(1));
    let on = refused.clone();
    let (s, _) = search(&db, move |_| match on.load(SeqCst) {
        1 => (403, "<html>Sorry...</html>".into()),
        _ => shelf(&[row("Halo", "aaaaaaaaaa1", false)], None),
    });
    for (number, filter) in [(1, Top), (2, Albums)] {
        let st = find(&s, number, "halo", filter);
        let found = &st.results.as_ref().unwrap().found;
        // A test machine without a network says that instead.
        assert!(
            matches!(found, Found::Failed(Trouble::Refused | Trouble::Offline)),
            "{found:?}"
        );
    }
    refused.store(0, SeqCst);
    let st = find(&s, 3, "halo", Top);
    let Found::Top(top) = &st.results.as_ref().unwrap().found else {
        panic!("{st:?}");
    };
    assert_eq!(top.top.as_ref().unwrap().title(), "Halo");
}

#[test]
fn f004_ac001_a_new_search_does_not_wait_for_a_slow_one() {
    let db = db();
    let (s, _) = search(&db, |a| {
        if a.text == "slow" {
            std::thread::sleep(Duration::from_secs(2));
        }
        shelf(&[row(&a.text, "aaaaaaaaaa1", false)], None)
    });
    let begun = Instant::now();
    s.ask(Ask::Find {
        number: 1,
        query: "slow".into(),
        filter: Songs,
    });
    assert!(begun.elapsed() < Duration::from_millis(100));
    std::thread::sleep(Duration::from_millis(100));
    assert_eq!(list(&find(&s, 2, "quick", Songs)), ["quick"]);
    assert!(begun.elapsed() < Duration::from_millis(1500));
    // The slow one's answer comes too late to show.
    std::thread::sleep(Duration::from_millis(2200));
    assert_eq!(list(&s.state()), ["quick"]);
}

#[test]
fn f004_ac001_explicit_songs_are_left_out_when_the_listener_hides_them() {
    let rows = || {
        shelf(
            &[
                row("Halo", "aaaaaaaaaa1", true),
                row("Halo Clean", "aaaaaaaaaa2", false),
            ],
            None,
        )
    };
    let db = db();
    let (s, _) = search(&db, move |a| match a.is(Songs) {
        true => rows(),
        false => nothing(),
    });
    assert_eq!(list(&find(&s, 1, "halo", Songs)), ["Halo", "Halo Clean"]);
    setting(&db, "settings", "explicit_content", "s:HIDE");
    assert_eq!(list(&find(&s, 2, "halo", Songs)), ["Halo Clean"]);
    let st = find(&s, 3, "halo", Top);
    let Found::Top(top) = &st.results.as_ref().unwrap().found else {
        panic!("{st:?}");
    };
    assert_eq!(top.top.as_ref().unwrap().title(), "Halo Clean");
}

// ---------------------------------------------------------------- the listener's taste

fn song(db: &Kept, id: &str, artists: &str, artist_id: Option<&str>, primary: &str) {
    let db = db.lock().unwrap();
    db.conn()
        .execute(
            "INSERT INTO songs (id, title, artist_name, artist_id, primary_artist) VALUES (?1, ?1, ?2, ?3, ?4)",
            (id, artists, artist_id, primary),
        )
        .unwrap();
}

#[test]
fn f004_ac001_taste_is_a_year_of_plays_likes_and_stars() {
    let db = db();
    song(&db, "a", "Queen, David Bowie", Some("UCq"), "Queen");
    song(&db, "b", "ABBA", Some("UCa"), "ABBA");
    song(&db, "c", "Cher", None, "Cher");
    song(&db, "d", "Old", None, "Old");
    let day = |n: i64| NOW - n * DAY;
    sql(
        &db,
        &format!(
            "INSERT INTO plays (song_id, played_at, played_ms, excluded, changed_at, deleted) VALUES
            ('a', {}, 1000, 0, 1, 0), ('a', {}, 1000, 0, 1, 0), ('c', {}, 9000, 1, 1, 0),
            ('c', {}, 9000, 0, 1, 1), ('d', {}, 9000, 0, 1, 0);
            INSERT INTO likes (song_id, liked_at, changed_at, deleted) VALUES ('b', 5, 1, 0), ('c', 6, 1, 1);",
            day(1), day(2), day(3), day(4), day(400)
        ),
    );
    let star = r#"s:[{"id":"UCz","name":"Zaz","thumbnail":null,"at":3}]"#;
    setting(&db, "artist_prefs", "favorites", star);
    let (artists, songs) = known(&db.lock().unwrap(), NOW).unwrap();
    let level = |n: f64, most: f64| 0.5 + 0.5 * (1.0 + n).ln() / (1.0 + most).ln();
    let got: Vec<_> = artists
        .iter()
        .map(|a| (a.name.as_str(), a.id.as_deref(), a.familiarity))
        .collect();
    assert_eq!(
        got,
        [
            ("Queen", Some("UCq"), level(2.0, 60.0)),
            ("David Bowie", None, level(0.8, 60.0)),
            ("ABBA", Some("UCa"), level(2.0, 60.0)),
            ("Zaz", Some("UCz"), 1.0),
        ]
    );
    assert_eq!(songs.len(), 2);
    assert_eq!((songs["a"], songs["b"]), (level(2.0, 30.0), 0.8));
    let yours = your_artists(&db.lock().unwrap()).unwrap();
    assert_eq!(titles(&yours), ["Zaz", "Queen"]);
}

/// `TasteParityTest.kt` runs Android's own code on the same plays, likes and stars.
#[test]
fn f004_ac001_parity_taste() {
    let all: Value = serde_json::from_str(include_str!("fixtures/parity/taste.json")).unwrap();
    let each = |key: &str| all[key].as_array().unwrap().iter();
    let db = db();
    let text = |v: &Value| v.as_str().map(String::from);
    for s in each("songs") {
        let db = db.lock().unwrap();
        db.conn()
            .execute(
                "INSERT INTO songs (id, title, artist_name, artist_id, primary_artist, artists_json)
                 VALUES (?1, ?1, ?2, ?3, ?4, ?5)",
                (
                    text(&s["id"]),
                    text(&s["artist_name"]),
                    text(&s["artist_id"]),
                    text(&s["primary_artist"]),
                    text(&s["artists_json"]),
                ),
            )
            .unwrap();
        if s["liked_at"].as_i64() > Some(0) {
            db.conn()
                .execute(
                    "INSERT INTO likes (song_id, liked_at, changed_at, deleted) VALUES (?1, ?2, 1, 0)",
                    (text(&s["id"]), s["liked_at"].as_i64()),
                )
                .unwrap();
        }
    }
    for (i, p) in each("plays").enumerate() {
        // A millisecond apart, since a song is played once at a time.
        let at = NOW - p["days"].as_i64().unwrap() * DAY - 1_000 - i as i64;
        let db = db.lock().unwrap();
        db.conn()
            .execute(
                "INSERT INTO plays (song_id, played_at, played_ms, excluded, changed_at, deleted)
                 VALUES (?1, ?2, ?3, ?4, 1, 0)",
                (
                    text(&p["song"]),
                    at,
                    p["ms"].as_i64(),
                    p["excluded"].as_bool(),
                ),
            )
            .unwrap();
    }
    setting(
        &db,
        "artist_prefs",
        "favorites",
        &format!("s:{}", all["starred"]),
    );
    let (artists, songs) = known(&db.lock().unwrap(), NOW).unwrap();

    let near = |a: f64, b: &Value| (a - b.as_f64().unwrap()).abs() < 1e-9;
    let want = all["expected"]["songs"].as_object().unwrap();
    assert_eq!(songs.len(), want.len());
    for (id, n) in want {
        assert!(near(songs[id], n), "{id}: {} is not {n}", songs[id]);
    }
    // Of a name's several, the best known counts, the first of equals.
    let mut best: BTreeMap<String, KnownArtist> = BTreeMap::new();
    for a in artists {
        let kept = best.entry(norm(&a.name)).or_insert_with(|| a.clone());
        if a.familiarity > kept.familiarity {
            *kept = a;
        }
    }
    let want = all["expected"]["artists"].as_object().unwrap();
    assert!(best.keys().eq(want.keys()), "{:?}", best.keys());
    for (name, a) in want {
        let got = &best[name];
        assert_eq!(
            (Some(got.name.clone()), got.id.clone()),
            (text(&a["name"]), text(&a["id"]))
        );
        assert!(near(got.familiarity, &a["familiarity"]), "{name}: {got:?}");
    }
}

#[test]
fn f004_ac001_a_page_of_hidden_songs_does_not_end_the_list() {
    let db = db();
    setting(&db, "settings", "explicit_content", "s:HIDE");
    let (s, _) = search(&db, |a| match a.text.as_str() {
        "halo" => shelf(&[row("Rude", "aaaaaaaaaa1", true)], Some("P2")),
        "P2" => shelf(&[row("A", "aaaaaaaaaa2", false)], Some("P3")),
        "P3" => shelf(&[row("Ruder", "aaaaaaaaaa3", true)], Some("P4")),
        _ => shelf(&[row("B", "aaaaaaaaaa4", false)], None),
    });
    let st = find(&s, 1, "halo", Songs);
    assert_eq!(list(&st), ["A"]);
    s.ask(Ask::More { number: 1 });
    let st = when(&s, "more", |s| list(s).len() == 2);
    assert_eq!(list(&st), ["A", "B"]);
    assert_eq!(st.results.as_ref().unwrap().next, None);
}

#[test]
fn f004_ac001_what_was_offered_for_other_words_goes_at_once() {
    let db = db();
    let (s, _) = search(&db, |a| {
        if a.text.contains("zz") {
            std::thread::sleep(Duration::from_secs(2));
            return nothing();
        }
        typed(&["daft punk"], &[row("Get Lucky", "aaaaaaaaaa1", false)])
    });
    s.ask(Ask::Typed("daft".into()));
    when(&s, "offered", |s| s.suggestions.items.len() == 1);
    s.ask(Ask::Typed("daft p".into()));
    let st = when(&s, "a letter more", |s| s.suggestions.query == "daft p");
    assert_eq!(titles(&st.suggestions.items), ["Get Lucky"]);
    s.ask(Ask::Typed("zz".into()));
    let st = when(&s, "other words", |s| s.suggestions.query == "zz");
    assert!(st.suggestions.items.is_empty());
}

#[test]
fn f004_ac001_a_suggestion_played_keeps_the_words_and_a_mix_is_not_kept_as_opened() {
    let db = db();
    let (s, _) = search(&db, |_| nothing());
    s.ask(Ask::Opened(BrowseItem::Playlist {
        id: "RDAMVM1".into(),
        title: "Mix".into(),
        subtitle: String::new(),
        thumbnail: None,
        is_mix: true,
        seed_video_id: None,
        params: None,
        owned: false,
    }));
    s.ask(Ask::Used("halo".into()));
    let st = when(&s, "used", |s| s.searches == ["halo"]);
    assert!(st.opened.is_empty());
}
