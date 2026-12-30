//! Plan S2.8, F-004 AC-002 to AC-004: the pages' worker, against a YouTube Music on this PC that answers, answers late
//! or not at all.

use prism_core::about::split_credit;
use prism_core::db::Db;
use prism_core::pages::{Ask, NewList, Page, Pages, Place, Radio, State};
use prism_core::player::queue::{Kind, Source};
use prism_core::search::{Paging, Trouble};
use prism_core::ytm::model::{BrowseItem, Song, newest_first, popular_tracks};
use serde_json::{Value, json};
use std::collections::BTreeMap;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering::SeqCst};
use std::sync::{Arc, Mutex, mpsc};
use std::time::{Duration, Instant};
use ytm_server::{Asked, Seen, music};

mod ytm_server;

type Kept = Arc<Mutex<Db>>;

fn db() -> Kept {
    Arc::new(Mutex::new(Db::open_in_memory().unwrap()))
}

fn pages(
    db: &Kept,
    answer: impl Fn(&Asked) -> (u16, String) + Send + Sync + 'static,
) -> (Pages, Seen) {
    let (music, seen) = music(false, answer);
    let music = Arc::new(music);
    let source = Arc::new(move || music.clone());
    let p = Pages::start(db.clone(), source, Arc::new(|| 1_000), || {}).unwrap();
    (p, seen)
}

fn when(p: &Pages, what: &str, is: impl Fn(&State) -> bool) -> Arc<State> {
    let begun = Instant::now();
    loop {
        let state = p.state();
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

/// `place`, opened, once it is no longer on its way.
fn open(p: &Pages, place: &Place) -> Page {
    p.ask(Ask::Open(place.clone()));
    let s = when(p, "a page", |s| {
        s.page(place).is_some_and(|page| *page != Page::Coming)
    });
    s.page(place).unwrap().clone()
}

/// The made-up pages that Android's own code reads too (`InnerTubeParityTest.kt`).
fn made_up() -> impl Fn(&Asked) -> (u16, String) + Send + Sync + 'static {
    let all: Value = serde_json::from_str(include_str!("fixtures/parity/ytm/pages.json")).unwrap();
    move |a| match all["answers"].get(&a.text) {
        Some(page) => (200, page.to_string()),
        None => (404, "{}".into()),
    }
}

fn new(name: &str) -> NewList {
    NewList {
        name: name.into(),
        privacy: String::new(),
    }
}

fn row(id: &str) -> Value {
    json!({"musicResponsiveListItemRenderer": {
        "flexColumns": [
            {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": format!("Song {id}")}]}}},
            {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Somebody"}]}}},
        ],
        "playlistItemData": {"videoId": id},
    }})
}

fn playlist(ids: &[&str], next: Option<&str>) -> (u16, String) {
    let rows: Vec<Value> = ids.iter().map(|id| row(id)).collect();
    let mut shelf = json!({"contents": rows});
    if let Some(t) = next {
        shelf["continuations"] = json!([{"nextContinuationData": {"continuation": t}}]);
    }
    let page = json!({"contents": {"twoColumnBrowseResultsRenderer": {"secondaryContents":
        {"sectionListRenderer": {"contents": [{"musicPlaylistShelfRenderer": shelf}]}}}}});
    (200, page.to_string())
}

fn rest_of(ids: &[&str], next: Option<&str>) -> (u16, String) {
    let rows: Vec<Value> = ids.iter().map(|id| row(id)).collect();
    let mut shelf = json!({"contents": rows});
    if let Some(t) = next {
        shelf["continuations"] = json!([{"nextContinuationData": {"continuation": t}}]);
    }
    let page = json!({"continuationContents": {"musicPlaylistShelfContinuation": shelf}});
    (200, page.to_string())
}

fn list() -> Place {
    Place::Playlist("PLlong".into())
}

/// The ids of the songs of [list], and how the rest of it stands.
fn songs(s: &State) -> (Vec<&str>, Paging) {
    match s.page(&list()) {
        Some(Page::Collection(c)) => {
            let ids = c.page.songs.iter().map(|s| s.id.as_str());
            (ids.collect(), c.paging)
        }
        other => panic!("{other:?}"),
    }
}

#[test]
fn f004_ac002_albums_playlists_and_artists_open() {
    let (p, _) = pages(&db(), made_up());
    let Page::Collection(album) = open(&p, &Place::Album("MPREsongs".into())) else {
        panic!()
    };
    assert!(!album.page.songs.is_empty());
    let Page::Collection(list) = open(&p, &Place::Playlist("PLowned".into())) else {
        panic!()
    };
    assert_eq!(list.page.title, "Mine");
    let Page::Artist(artist) = open(&p, &Place::Artist("UCartist".into())) else {
        panic!()
    };
    assert_eq!(artist.page.name, "The Invented");
    let titles: Vec<_> = artist.shelves.iter().map(|s| s.title.as_str()).collect();
    assert_eq!(titles, ["Albums", "Playlists", "Fans might also like"]);
}

#[test]
fn f004_ac004_a_slow_page_holds_nothing_up_and_comes_once() {
    let (go, wait) = mpsc::channel::<()>();
    let wait = Mutex::new(wait);
    let (p, seen) = pages(&db(), move |_| {
        let _ = wait.lock().unwrap().recv();
        playlist(&["a", "b"], None)
    });
    let begun = Instant::now();
    p.ask(Ask::Open(list()));
    p.ask(Ask::Open(list()));
    assert!(begun.elapsed() < Duration::from_millis(100));
    when(&p, "waiting", |s| s.page(&list()) == Some(&Page::Coming));
    // What is on this PC goes on meanwhile.
    p.ask(Ask::AddToNew(new("Mine"), Vec::new()));
    when(&p, "a new playlist", |s| s.library.lists.len() == 1);
    assert_eq!(p.state().page(&list()), Some(&Page::Coming));
    go.send(()).unwrap();
    let s = when(&p, "the page", |s| s.page(&list()) != Some(&Page::Coming));
    assert_eq!(songs(&s), (vec!["a", "b"], Paging::Idle));
    // Here already: not asked for again.
    p.ask(Ask::Open(list()));
    p.ask(Ask::AddToNew(new("Other"), Vec::new()));
    when(&p, "another playlist", |s| s.library.lists.len() == 2);
    assert_eq!(seen.lock().unwrap().len(), 1);
}

#[test]
fn f004_ac004_a_page_that_fails_says_so_and_opens_the_second_time() {
    let well = Arc::new(AtomicBool::new(false));
    let now = well.clone();
    let (p, _) = pages(&db(), move |_| match now.load(SeqCst) {
        true => playlist(&["a"], None),
        false => (500, "{}".into()),
    });
    assert!(matches!(open(&p, &list()), Page::Failed(_)));
    well.store(true, SeqCst);
    p.ask(Ask::Open(list()));
    let s = when(&p, "the page", |s| {
        matches!(s.page(&list()), Some(Page::Collection(_)))
    });
    assert_eq!(songs(&s).0, ["a"]);
}

#[test]
fn f004_ac004_a_page_youtube_no_longer_has_is_gone() {
    let (p, _) = pages(&db(), made_up());
    assert_eq!(open(&p, &Place::Album("MPREnone".into())), Page::Gone);
    // One without songs, too.
    let (p, _) = pages(&db(), |_| (200, "{}".into()));
    assert_eq!(open(&p, &Place::Album("MPREbare".into())), Page::Gone);
}

#[test]
fn f004_ac004_the_rest_of_a_long_playlist_comes_and_goes_on_after_a_failure() {
    let well = Arc::new(AtomicBool::new(false));
    let now = well.clone();
    let (p, _) = pages(&db(), move |a| match (a.text.as_str(), now.load(SeqCst)) {
        ("VLPLlong", _) => playlist(&["a", "b"], Some("two")),
        ("two", _) => rest_of(&["b", "c"], Some("three")),
        ("three", false) => (500, "{}".into()),
        // Comes round to itself: that is the end.
        _ => rest_of(&["d"], Some("three")),
    });
    p.ask(Ask::Open(list()));
    let failed = |s: &State| matches!(s.page(&list()), Some(Page::Collection(c)) if c.paging == Paging::Failed);
    let s = when(&p, "a failed page", failed);
    assert_eq!(songs(&s).0, ["a", "b", "c"]);
    well.store(true, SeqCst);
    p.ask(Ask::More(list()));
    let s = when(&p, "the end", |s| songs(s).1 == Paging::Idle);
    assert_eq!(songs(&s).0, ["a", "b", "c", "d"]);
}

#[test]
fn f004_ac004_an_artist_opens_as_last_seen_when_youtube_does_not_answer() {
    let db = db();
    let id = {
        let all: Value =
            serde_json::from_str(include_str!("fixtures/parity/ytm/pages.expected.json")).unwrap();
        let artists = all["pages"]["signed_out"]["artist"].as_object().unwrap();
        let named = artists.iter().find(|(_, a)| a["shelves"][0].is_object());
        named.unwrap().0.clone()
    };
    let place = Place::Artist(id);
    let (p, _) = pages(&db, made_up());
    let Page::Artist(seen) = open(&p, &place) else {
        panic!()
    };
    assert_eq!(seen.kept, None);
    // It is kept once everything of it is here.
    let begun = Instant::now();
    while prism_core::library::kept_artist(&db.lock().unwrap(), place.id())
        .unwrap()
        .is_none()
    {
        assert!(begun.elapsed() < Duration::from_secs(10));
        std::thread::sleep(Duration::from_millis(5));
    }
    let (p, _) = pages(&db, |_| (429, "{}".into()));
    let Page::Artist(kept) = open(&p, &place) else {
        panic!()
    };
    assert!(kept.kept.is_some());
    assert_eq!(kept.page.name, seen.page.name);
}

#[test]
fn f004_ac003_a_radio_comes_with_its_number_and_a_newer_one_wins() {
    let asked = Arc::new(AtomicUsize::new(0));
    let count = asked.clone();
    let (p, seen) = pages(&db(), move |a| {
        count.fetch_add(1, SeqCst);
        if a.text == "RDslow" {
            std::thread::sleep(Duration::from_millis(300));
        }
        let song = json!({"playlistPanelVideoRenderer": {"videoId": a.text, "title": {"runs": [{"text": "x"}]}}});
        let panel = json!({"playlistPanelRenderer": {"contents": [song]}});
        (200, panel.to_string())
    });
    let source = Source {
        kind: Kind::Radio,
        title: "Daft Punk mix".into(),
        origin: None,
    };
    for (number, list) in [(1, "RDslow"), (2, "RDfast")] {
        p.ask(Ask::Radio {
            number,
            from: Radio {
                list: list.into(),
                ..Radio::default()
            },
            source: source.clone(),
        });
    }
    let s = when(&p, "a radio", |s| s.radio.is_some());
    let started = s.radio.as_ref().unwrap();
    assert_eq!((started.number, &started.source), (2, &source));
    assert_eq!(started.songs.as_ref().unwrap()[0].id, "RDfast");
    std::thread::sleep(Duration::from_millis(400));
    assert_eq!(p.state().radio.as_ref().unwrap().number, 2);
    assert!(seen.lock().unwrap().iter().all(|a| a.endpoint == "next"));
}

#[test]
fn f004_ac003_a_radio_that_fails_says_why() {
    let (p, _) = pages(&db(), |_| (403, "{}".into()));
    p.ask(Ask::Radio {
        number: 7,
        from: Radio::default(),
        source: Source::default(),
    });
    let s = when(&p, "a radio", |s| s.radio.is_some());
    let songs = &s.radio.as_ref().unwrap().songs;
    // `Offline` on a PC without a network.
    assert!(matches!(songs, Err(Trouble::Refused | Trouble::Offline)));
}

#[test]
fn f004_ac003_changes_show_and_are_said() {
    let (p, _) = pages(&db(), made_up());
    let place = Place::Album("MPREsongs".into());
    let Page::Collection(album) = open(&p, &place) else {
        panic!()
    };
    let mut word = 0;
    let mut say = |ask: Ask, said: &str| {
        p.ask(ask);
        let s = when(&p, said, |s| s.word.0 > word);
        word = s.word.0;
        assert_eq!(s.word.1, said);
        s
    };
    let s = say(Ask::Save(place.clone(), true), "Saved to your library");
    assert!(s.library.albums.contains("MPREsongs"));
    let s = say(Ask::Pin(place.clone(), true), "Pinned to the top of Home");
    assert!(s.library.pins.contains(&place.pin()));
    say(Ask::Pin(place.clone(), false), "Taken off Home");
    say(Ask::Save(place, false), "Removed from your library");
    let mut song = album.page.songs[0].clone();
    song.id = "aaaaaaaaaaa".into();
    let s = say(
        Ask::AddToNew(new("Drive"), vec![song.clone()]),
        "Added to Drive",
    );
    let id = s.library.lists[0].id.clone();
    say(Ask::AddTo(id.clone(), vec![song]), "Already in Drive");
    say(
        Ask::AddTo("prism:none".into(), Vec::new()),
        "That playlist is no longer here.",
    );
    // Its own page is read from this PC.
    let own = Place::Playlist(id.clone());
    let count = |page: &Page| match page {
        Page::Collection(c) => c.page.songs.len(),
        _ => 0,
    };
    assert_eq!(count(&open(&p, &own)), 1);
    // And shows what joins it from elsewhere.
    p.ask(Ask::AddTo(
        id,
        vec![Song::new("later000001".into(), "Later".into())],
    ));
    let s = when(&p, "the song", |s| {
        s.word.1 == "Added to Drive" && s.library.lists[0].songs == 2
    });
    assert_eq!(s.page(&own).map(count), Some(2));
}

#[test]
fn f004_ac002_an_artists_rows_are_in_androids_order_and_without_videos() {
    let shelf = |title: &str, items: Value| {
        json!({"title": title, "strapline": null, "items": items, "more_browse_id": null, "more_params": null,
            "grid": false, "rows": false, "stacked": false, "starts_radios": false})
    };
    let album = |id: &str, line: &str| json!({"kind": "album", "id": id, "title": id, "subtitle": line, "thumbnail": null, "playlist_id": null});
    let artist =
        json!({"kind": "artist", "id": "UCx", "title": "x", "subtitle": "", "thumbnail": null});
    let page = json!({
        "id": "UCa", "name": "A", "thumbnail": null, "description": null, "subscribers": null,
        "shelves": [
            shelf("Fans might also like", json!([artist])),
            shelf("Something new", json!([album("n", "")])),
            shelf("Videos", json!([album("v", "")])),
            shelf("Singles & EPs", json!([album("s", "Single • 2020")])),
            shelf("Albums", json!([album("old", "2001"), album("new", "Album • 2013"), album("none", "")])),
            shelf("Featured on", json!([album("f", "")])),
        ],
        "radio_playlist_id": null, "shuffle_playlist_id": null, "radio_params": null, "radio_video_id": null,
        "shuffle_video_id": null, "shuffle_params": null, "views": null, "channel_id": null, "subscribed": false,
    });
    let db = db();
    let kept = serde_json::from_value(page).unwrap();
    prism_core::library::keep_artist(&db.lock().unwrap(), &kept, 1).unwrap();
    let (p, _) = pages(&db, |_| (500, "{}".into()));
    let Page::Artist(a) = open(&p, &Place::Artist("UCa".into())) else {
        panic!()
    };
    let titles: Vec<_> = a.shelves.iter().map(|s| s.title.as_str()).collect();
    assert_eq!(
        titles,
        [
            "Albums",
            "Singles & EPs",
            "Featured on",
            "Something new",
            "Fans might also like"
        ]
    );
    let albums: Vec<_> = a.shelves[0].items.iter().map(BrowseItem::id).collect();
    assert_eq!(albums, ["new", "old", "none"]);
}

/// Android's own answers, written by `InnerTubeParityTest.kt`.
#[test]
fn f004_ac002_parity_popular_tracks_newest_first_and_credits() {
    let all: Value =
        serde_json::from_str(include_str!("fixtures/parity/ytm/lists.expected.json")).unwrap();
    for case in all["popular"].as_array().unwrap() {
        let plays: BTreeMap<String, u64> = serde_json::from_value(case["plays"].clone()).unwrap();
        let mut got: Vec<_> = popular_tracks(&plays).into_iter().collect();
        got.sort();
        assert_eq!(json!(got), case["popular"], "{plays:?}");
    }
    for case in all["newest"].as_array().unwrap() {
        let lines: Vec<String> = serde_json::from_value(case["lines"].clone()).unwrap();
        let albums = lines.iter().enumerate().map(|(i, line)| BrowseItem::Album {
            id: i.to_string(),
            title: String::new(),
            subtitle: line.clone(),
            thumbnail: None,
            playlist_id: None,
        });
        let got = newest_first(albums.collect());
        let got: Vec<_> = got.iter().map(BrowseItem::id).collect();
        assert_eq!(json!(got), case["order"], "{lines:?}");
    }
    for case in all["about"].as_array().unwrap() {
        let text = case["text"].as_str().unwrap();
        assert_eq!(json!(split_credit(text)), case["about"], "{text}");
    }
}
