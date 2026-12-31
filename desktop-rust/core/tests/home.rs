//! Plan S2.11, F-008 AC-003: YouTube Music's part of Home. The pages are the ones Android's in-app tests recorded signed
//! out (`app/src/androidTest/assets/recorded`), read by Android's own code in `InnerTubeParityTest.kt`.

use prism_core::db::Db;
use prism_core::home::{Home, arranged, kind, quick_picks, recent, to_continue};
use prism_core::my_library::keep;
use prism_core::pages::{Ask, Pages, State};
use prism_core::search::Trouble;
use prism_core::sync::merge::Typed;
use prism_core::ytm::model::{AlbumRef, BrowseItem, Shelf, Song};
use prism_core::ytm::music::Music;
use serde_json::{Value, json};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering::SeqCst};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use ytm_server::{Asked, Seen, music};

mod ytm_server;

fn expected() -> Value {
    serde_json::from_str(include_str!("fixtures/parity/ytm/home.expected.json")).unwrap()
}

/// The recorded Home, page by page.
fn recorded() -> Vec<String> {
    let dir =
        PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../app/src/androidTest/assets/recorded");
    let files = expected()["files"].as_array().unwrap().clone();
    let read = |f: &Value| {
        let name = format!(
            "music_youtube_com_youtubei_v1_browse_{}.json",
            f.as_str().unwrap()
        );
        let all = std::fs::read_to_string(dir.join(name)).unwrap();
        let all: Value = serde_json::from_str(&all).unwrap();
        all["body"].as_str().unwrap().to_owned()
    };
    files.iter().map(read).collect()
}

/// Each request gets the next of `pages`, and a 500 after them.
fn in_turn(pages: Vec<String>) -> impl Fn(&Asked) -> (u16, String) + Send + Sync + 'static {
    let n = AtomicUsize::new(0);
    move |_| match pages.get(n.fetch_add(1, SeqCst)) {
        Some(page) => (200, page.clone()),
        None => (500, "{}".into()),
    }
}

fn runs(text: &str) -> Value {
    json!({"runs": [{"text": text}]})
}

/// A page of Home with one row of songs, each "id" or "id!" for one of Quick picks.
fn page(title: &str, ids: &[&str], next: Option<&str>) -> String {
    let rows: Vec<Value> = ids
        .iter()
        .map(|given| {
            let id = given.trim_end_matches('!');
            let mut watch = json!({"videoId": id});
            if given.ends_with('!') {
                watch["playlistId"] = json!(format!("RDAMVM{id}"));
            }
            json!({"musicResponsiveListItemRenderer": {
                "flexColumns": [{"musicResponsiveListItemFlexColumnRenderer": {"text": runs(id)}}],
                "playlistItemData": {"videoId": id},
                "overlay": {"musicItemThumbnailOverlayRenderer": {"content": {"musicPlayButtonRenderer":
                    {"playNavigationEndpoint": {"watchEndpoint": watch}}}}},
            }})
        })
        .collect();
    let mut list = json!({"contents": [{"musicCarouselShelfRenderer": {
        "header": {"musicCarouselShelfBasicHeaderRenderer": {"title": runs(title)}}, "contents": rows}}]});
    if let Some(next) = next {
        list["continuations"] = json!([{"nextContinuationData": {"continuation": next}}]);
    }
    json!({"contents": {"sectionListRenderer": list}}).to_string()
}

type Who = Arc<Mutex<Arc<Music>>>;

fn pages(db: Db, first: Music) -> (Pages, Who) {
    let who: Who = Arc::new(Mutex::new(Arc::new(first)));
    let now = who.clone();
    let source = Arc::new(move || now.lock().unwrap().clone());
    let db = Arc::new(Mutex::new(db));
    let p = Pages::start(db, source, Arc::new(|| 1_000), || {}).unwrap();
    (p, who)
}

/// Pages whose network is there while the flag says so.
fn networked(db: Db, music: Music) -> (Pages, Arc<AtomicBool>, Arc<Mutex<Db>>) {
    let (db, music) = (Arc::new(Mutex::new(db)), Arc::new(music));
    let online = Arc::new(AtomicBool::new(true));
    let there = online.clone();
    let source = Arc::new(move || music.clone());
    let clock = Arc::new(|| 1_000);
    let is = move || there.load(SeqCst);
    let p = Pages::start_with(db.clone(), source, clock, || {}, is).unwrap();
    (p, online, db)
}

fn when(p: &Pages, what: &str, is: impl Fn(&Home) -> bool) -> Arc<State> {
    let begun = Instant::now();
    loop {
        let state = p.state();
        if is(&state.home) {
            return state;
        }
        let late = begun.elapsed() > Duration::from_secs(10);
        assert!(!late, "{what}: {:?}", state.home);
        std::thread::sleep(Duration::from_millis(5));
    }
}

fn titles(h: &Home) -> Vec<&str> {
    h.shelves.iter().map(|s| s.title.as_str()).collect()
}

fn asked(seen: &Seen) -> usize {
    seen.lock().unwrap().len()
}

fn db() -> Db {
    Db::open_in_memory().unwrap()
}

// ---------------------------------------------------------------- as Android reads it

#[tokio::test]
async fn f008_ac003_parity_the_recorded_home_page_by_page() {
    let (m, seen) = music(false, in_turn(recorded()));
    for (n, want) in expected()["pages"].as_array().unwrap().iter().enumerate() {
        let (shelves, next) = m.home((n > 0).then_some("TOKEN")).await.unwrap();
        let got: Vec<Value> = shelves
            .iter()
            .map(|s| {
                let items: Vec<_> = s.items.iter().map(BrowseItem::id).collect();
                json!({
                    "title": s.title, "strapline": s.strapline, "items": items,
                    "more_browse_id": s.more_browse_id, "rows": s.rows, "stacked": s.stacked,
                    "starts_radios": s.starts_radios, "kind": kind(s),
                })
            })
            .collect();
        assert_eq!(json!({"shelves": got, "next": next}), *want, "page {n}");
    }
    let seen = seen.lock().unwrap();
    assert_eq!(seen[0].text, "FEmusic_home");
    assert_eq!(seen[1].text, "TOKEN");
}

#[test]
fn f008_ac003_parity_which_shelf_is_quick_picks_and_what_kind_each_is() {
    for case in expected()["cases"].as_array().unwrap() {
        let shelves: Vec<Shelf> = serde_json::from_value(case["shelves"].clone()).unwrap();
        let picks = quick_picks(&shelves, case["owner"].as_str()).map(|s| &s.title);
        assert_eq!(json!(picks), case["picks"], "{case}");
        let kinds: Vec<_> = shelves.iter().map(kind).collect();
        assert_eq!(json!(kinds), case["kinds"], "{case}");
    }
}

// ---------------------------------------------------------------- what shows

#[test]
fn f008_ac003_the_recorded_home_shows_quick_picks_and_three_pages_of_shelves() {
    let (m, seen) = music(false, in_turn(recorded()));
    let (p, _) = pages(db(), m);
    p.ask(Ask::Home);
    let begun = Instant::now();
    while asked(&seen) < 3 && begun.elapsed() < Duration::from_secs(10) {
        std::thread::sleep(Duration::from_millis(5));
    }
    let s = when(&p, "the third page", |h| {
        titles(h).contains(&"Low key vibes")
    });
    let picks = s.home.picks.as_ref().unwrap();
    assert_eq!(picks.title, "Quick picks");
    assert!(!titles(&s.home).contains(&"Quick picks"));
    // Shown again, it is still here.
    p.ask(Ask::Home);
    std::thread::sleep(Duration::from_millis(200));
    assert_eq!(asked(&seen), 3);
}

#[test]
fn f008_ac003_videos_podcasts_and_hidden_kinds_are_left_out() {
    let song = |id: &str| Song::new(id.into(), id.into());
    let item = |song| BrowseItem::Song { song, plays: None };
    let video = |id| {
        item(Song {
            is_video: true,
            ..song(id)
        })
    };
    let episode = item(Song {
        is_episode: true,
        ..song("e")
    });
    let explicit = item(Song {
        explicit: true,
        ..song("x")
    });
    let shelf = |title: &str, items: Vec<BrowseItem>| Shelf {
        title: title.into(),
        items,
        ..Shelf::default()
    };
    let all = [
        shelf(
            "Mostly videos",
            vec![video("v"), video("w"), item(song("a"))],
        ),
        shelf("Only videos", vec![video("v")]),
        shelf("Episodes", vec![episode]),
        shelf("Songs", vec![item(song("b")), explicit]),
        shelf("songs ", vec![item(song("c"))]),
    ];
    let show = |hidden: &str, explicit| -> Vec<String> {
        let home = arranged(&all, None, hidden, explicit);
        let line = |s: &Shelf| {
            let ids: Vec<_> = s.items.iter().map(BrowseItem::id).collect();
            format!("{}: {}", s.title, ids.join(" "))
        };
        home.shelves.iter().map(line).collect()
    };
    let whole = ["Mostly videos: a", "Episodes: e", "Songs: b x"];
    assert_eq!(show("", false), whole);
    assert_eq!(show("VIDEOS", true), ["Episodes: e", "Songs: b"]);
    assert_eq!(show("VIDEOS,PODCASTS", false), ["Songs: b x"]);
}

#[test]
fn f008_ac003_the_phones_choice_of_kinds_is_read_from_the_settings() {
    let db = db();
    let hidden = Typed::Str("PODCASTS".into());
    keep(&db, "settings", "home_hide_kinds", &hidden, 1).unwrap();
    let (m, _) = music(false, in_turn(recorded()));
    let (p, _) = pages(db, m);
    p.ask(Ask::Home);
    let s = when(&p, "the third page", |h| {
        titles(h).contains(&"Low key vibes")
    });
    let title = "Podcasts to get you started";
    assert!(!titles(&s.home).contains(&title));
}

// ---------------------------------------------------------------- late, cut short, or not at all

#[test]
fn f008_ac003_a_further_page_that_does_not_come_leaves_the_first() {
    let (m, seen) = music(
        false,
        in_turn(vec![page("One", &["aaaaaaaaaaa"], Some("T"))]),
    );
    let (p, _) = pages(db(), m);
    p.ask(Ask::Home);
    let s = when(&p, "one", |h| !h.is_empty());
    assert_eq!(titles(&s.home), ["One"]);
    std::thread::sleep(Duration::from_millis(200));
    assert_eq!((asked(&seen), p.state().home.failed), (2, None));
}

#[test]
fn f008_ac003_a_home_that_does_not_load_says_so_and_loads_when_asked_again() {
    let n = AtomicUsize::new(0);
    let (m, _) = music(false, move |_| match n.fetch_add(1, SeqCst) {
        0 => (429, "{}".into()),
        1 => (200, "{}".into()),
        _ => (200, page("One", &["aaaaaaaaaaa"], None)),
    });
    let (p, _) = pages(db(), m);
    p.ask(Ask::Home);
    when(&p, "refused", |h| h.failed == Some(Trouble::Refused));
    p.ask(Ask::Home);
    when(&p, "nothing in it", |h| h.failed == Some(Trouble::Other));
    p.ask(Ask::Home);
    let s = when(&p, "one", |h| !h.is_empty());
    assert_eq!(s.home.failed, None);
}

#[test]
fn f008_ac003_signed_in_it_reads_on_for_quick_picks_but_not_for_ever() {
    let picks = page("Selección", &["aaaaaaaaaaa!", "bbbbbbbbbbb!"], Some("T"));
    let other = |n: usize| page(&format!("Row {n}"), &["ccccccccccc"], Some("T"));
    let mut all: Vec<String> = (0..4).map(other).collect();
    all.extend([picks, other(5)]);
    let (m, seen) = music(true, in_turn(all));
    let (p, who) = pages(db(), m);
    p.ask(Ask::Home);
    when(&p, "the picks", |h| h.picks.is_some());
    std::thread::sleep(Duration::from_millis(200));
    assert_eq!(asked(&seen), 5);
    // Another account, which has none: nothing of the first one's stays.
    let (m, seen) = music(true, move |_| {
        (200, page("Row", &["ccccccccccc"], Some("T")))
    });
    *who.lock().unwrap() = Arc::new(m);
    p.ask(Ask::Home);
    let s = when(&p, "the other's", |h| titles(h) == ["Row"]);
    assert_eq!(s.home.picks, None);
    let begun = Instant::now();
    while asked(&seen) < 8 && begun.elapsed() < Duration::from_secs(10) {
        std::thread::sleep(Duration::from_millis(5));
    }
    std::thread::sleep(Duration::from_millis(200));
    assert_eq!(asked(&seen), 8);
}

#[test]
fn f008_ac003_an_answer_for_an_account_that_left_is_dropped() {
    let (m, _) = music(true, |_| {
        std::thread::sleep(Duration::from_millis(400));
        (200, page("Theirs", &["aaaaaaaaaaa"], None))
    });
    let (p, who) = pages(db(), m);
    p.ask(Ask::Home);
    std::thread::sleep(Duration::from_millis(100));
    let (m, _) = music(false, |_| (500, "{}".into()));
    *who.lock().unwrap() = Arc::new(m);
    std::thread::sleep(Duration::from_millis(600));
    assert_eq!(*p.state().home, Home::default());
}

#[test]
fn f008_ac003_a_network_that_goes_is_said_over_what_is_here_and_taken_back() {
    let (m, seen) = music(false, in_turn(vec![page("One", &["aaaaaaaaaaa"], None)]));
    let (p, online, _) = networked(db(), m);
    p.ask(Ask::Home);
    when(&p, "one", |h| !h.is_empty());
    online.store(false, SeqCst);
    let s = when(&p, "offline", |h| h.failed == Some(Trouble::Offline));
    assert_eq!(titles(&s.home), ["One"]);
    online.store(true, SeqCst);
    let s = when(&p, "online", |h| h.failed.is_none());
    assert_eq!(titles(&s.home), ["One"]);
    // All of it was here: nothing is read again.
    assert_eq!(asked(&seen), 1);
}

#[test]
fn f008_ac003_what_did_not_load_loads_once_the_network_is_back() {
    let n = AtomicUsize::new(0);
    let (m, _) = music(false, move |_| match n.fetch_add(1, SeqCst) {
        0 => (500, "{}".into()),
        _ => (200, page("One", &["aaaaaaaaaaa"], None)),
    });
    let (p, online, _) = networked(db(), m);
    online.store(false, SeqCst);
    p.ask(Ask::Home);
    when(&p, "offline", |h| h.failed == Some(Trouble::Offline));
    online.store(true, SeqCst);
    let s = when(&p, "one", |h| !h.is_empty());
    assert_eq!(s.home.failed, None);
}

#[test]
fn f008_ac003_a_refresh_cut_short_keeps_the_whole_home_and_is_tried_again() {
    let all = vec![
        page("One", &["aaaaaaaaaaa"], Some("T")),
        page("Two", &["bbbbbbbbbbb"], None),
        page("New", &["ccccccccccc"], Some("T")),
    ];
    let (m, seen) = music(false, in_turn(all));
    let (p, _, db) = networked(db(), m);
    p.ask(Ask::Home);
    when(&p, "both", |h| titles(h) == ["One", "Two"]);
    // The phone's choice came: shown again, Home is read by it.
    let hidden = Typed::Str("VIDEOS".into());
    keep(
        &db.lock().unwrap(),
        "settings",
        "home_hide_kinds",
        &hidden,
        1,
    )
    .unwrap();
    let until = |n: usize| {
        let begun = Instant::now();
        while asked(&seen) < n && begun.elapsed() < Duration::from_secs(10) {
            std::thread::sleep(Duration::from_millis(5));
        }
        std::thread::sleep(Duration::from_millis(200));
        assert_eq!(asked(&seen), n);
        assert_eq!(titles(&p.state().home), ["One", "Two"]);
    };
    p.ask(Ask::Home);
    until(4);
    p.ask(Ask::Home);
    until(5);
}

// ---------------------------------------------------------------- the tiles

#[test]
fn f008_ac003_a_tile_for_each_album_and_the_last_one_to_go_on_with() {
    let song = |id: &str, album: Option<(&str, Option<&str>)>| {
        let album = album.map(|(title, id)| AlbumRef {
            title: title.into(),
            id: id.map(String::from),
        });
        let song = Song {
            album,
            ..Song::new(id.into(), id.into())
        };
        ("Today".to_owned(), song)
    };
    let mut episode = song("talk", None);
    episode.1.is_episode = true;
    let plays = [
        episode,
        song("alone", None),
        song("a", Some(("No page", None))),
        song("b", Some(("no page ", None))),
        song("c", Some(("Discovery", Some("MP1")))),
        song("d", Some(("Discovery", Some("MP1")))),
        song("e", Some(("Homework", Some("MP2")))),
        song("alone", None),
    ];
    let ids: Vec<_> = recent(&plays, 9).iter().map(|s| s.id.as_str()).collect();
    assert_eq!(ids, ["alone", "a", "c", "e"]);
    assert_eq!(recent(&plays, 3).len(), 3);
    assert_eq!(to_continue(&plays), Some(("MP1", "Discovery")));
    assert_eq!(to_continue(&plays[..4]), None);
}
