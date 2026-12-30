//! Plan S2.9, F-003 AC-002 and AC-004: the Library page's lists, as Android has them (`fixtures/parity/ytm/library.json`,
//! read by `InnerTubeParityTest.kt`), what the listener arranges on them, and the account's part.

use prism_core::db::Db;
use prism_core::library::{add_songs, new_list};
use prism_core::liked_merge;
use prism_core::my_library::{
    Account, NEW_PLAYLIST, ORDER_STORE, SETTINGS_STORE, Tab, Tile, Yours, albums_from, arrange,
    artist_sort_key, artists_from, count_of, hide, in_order, keep, linked_list, move_to,
    new_folder, pin, read, take_apart,
};
use prism_core::pages::{Ask, How, Page, Pages, Place, State};
use prism_core::player::queue::{Kind, Source};
use prism_core::search::Trouble;
use prism_core::sync::merge::Typed;
use prism_core::ytm::YtError;
use prism_core::ytm::model::{BrowseItem, Song};
use prism_core::ytm::music::Music;
use serde_json::{Value, json};
use std::sync::atomic::{AtomicBool, Ordering::SeqCst};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use ytm_server::{Asked, music};

mod ytm_server;

fn input() -> Value {
    serde_json::from_str(include_str!("fixtures/parity/ytm/library.json")).unwrap()
}

fn expected() -> Value {
    serde_json::from_str(include_str!("fixtures/parity/ytm/library.expected.json")).unwrap()
}

/// The account `who` of the fixture; a 404 to what it doesn't have.
fn account(who: &'static str) -> impl Fn(&Asked) -> (u16, String) + Send + Sync + 'static {
    let input = input();
    move |a| match input["answers"][who].get(&a.text) {
        Some(page) => (200, page.to_string()),
        None => (404, "{}".into()),
    }
}

fn texts(v: &Value) -> Vec<&str> {
    let all = v.as_array().unwrap().iter();
    all.map(|v| v.as_str().unwrap()).collect()
}

// ---------------------------------------------------------------- as Android reads it

#[tokio::test]
async fn f003_ac002_parity_the_accounts_lists_whole_and_cut_short() {
    for who in ["whole", "cut"] {
        let (m, seen) = music(true, account(who));
        let liked = m.liked_songs(5_000).await.unwrap();
        let got = json!({
            "playlists": m.library_playlists().await.unwrap(),
            "albums": m.library_albums().await.unwrap(),
            "artists": m.library_artists().await.unwrap(),
            "liked": liked,
            "history": m.history().await.unwrap(),
        });
        assert_eq!(got, expected()["accounts"][who], "{who}");
        let seen = seen.lock().unwrap();
        let without: Vec<_> = seen.iter().filter(|a| !a.account).collect();
        assert!(without.is_empty(), "{without:?}");
    }
}

#[tokio::test]
async fn f003_ac002_a_list_that_does_not_come_is_an_error_not_an_empty_library() {
    let (m, _) = music(true, |_| (500, "{}".into()));
    let is_500 = |e: YtError| matches!(e, YtError::Http { status: 500, .. });
    assert!(is_500(m.library_playlists().await.unwrap_err()));
    assert!(is_500(m.library_artists().await.unwrap_err()));
    assert!(is_500(m.liked_songs(10).await.unwrap_err()));
    assert!(is_500(m.uploaded_songs_page(None).await.unwrap_err()));
}

#[tokio::test]
async fn f003_ac002_a_list_without_end_stops_after_20_pages() {
    let next = json!({"continuationContents": {"gridContinuation": {
        "items": [], "continuations": [{"nextContinuationData": {"continuation": "AGAIN"}}]}}});
    let (m, seen) = music(true, move |_| (200, next.to_string()));
    m.library_playlists().await.unwrap();
    assert_eq!(seen.lock().unwrap().len(), 20);
}

#[test]
fn f003_ac004_parity_sorting_names_order_albums_and_artists() {
    let (input, want) = (input(), expected());
    let names: Vec<_> = texts(&input["names"])
        .into_iter()
        .map(artist_sort_key)
        .collect();
    assert_eq!(json!(names), want["names"]);
    let all = texts(&input["order"][0]).into_iter().map(list).collect();
    let ordered = in_order(all, &texts(&input["order"][1]));
    assert_eq!(ids(&ordered), texts(&want["order"]));
    let songs: Vec<Song> = serde_json::from_value(want["songs"].clone()).unwrap();
    assert_eq!(json!(albums_from(&songs)), want["albums_of"]);
    assert_eq!(json!(artists_from(&songs)), want["artists_of"]);
    let twice: Vec<Song> = serde_json::from_value(want["twice"].clone()).unwrap();
    let merged = liked_merge::merge(twice);
    let merged: Vec<_> = merged.iter().map(|s| s.id.as_str()).collect();
    assert_eq!(merged, texts(&want["merged"]));
}

#[test]
fn f003_ac004_a_pin_holds_with_and_without_vl() {
    let db = Db::open_in_memory().unwrap();
    pin(&db, "PL1", true, 1).unwrap();
    let account = Account {
        playlists: vec![list("VLPL2"), list("VLPL1")],
        ..Account::default()
    };
    let yours = || read(&db, Some(&account), false, 0).unwrap();
    assert!(yours().pinned("VLPL1"));
    assert_eq!(ids(&yours().sorted_playlists()), ["VLPL1", "VLPL2"]);
    pin(&db, "VLPL1", false, 2).unwrap();
    assert!(!yours().pinned("PL1"));
}

#[test]
fn f003_ac004_songs_sort_by_their_first_artist_and_a_video_goes_unless_kept() {
    let db = Db::open_in_memory().unwrap();
    let song = |id: &str, by: &[&str], album: &str| -> Song {
        let by: Vec<_> = by.iter().map(|n| json!({"name": n})).collect();
        let mut s = Song::new(id.into(), "One".into());
        s.artists = serde_json::from_value(json!(by)).unwrap();
        s.album = Some(serde_json::from_value(json!({"title": album})).unwrap());
        s
    };
    let mut video = song("video", &["A"], "");
    (video.is_video, video.album) = (true, None);
    let liked = vec![
        song("2", &["A"], "Z"),
        song("3", &["B"], "A"),
        song("1", &["A", "C"], "B"),
        video,
    ];
    let account = Account {
        liked,
        ..Account::default()
    };
    keep(
        &db,
        ORDER_STORE,
        "sort:library:songs",
        &Typed::Str("ARTIST".into()),
        1,
    )
    .unwrap();
    let sorted = |db: &Db| {
        let yours = read(db, Some(&account), false, 0).unwrap();
        yours
            .sorted_songs()
            .into_iter()
            .map(|s| s.id)
            .collect::<Vec<_>>()
    };
    assert_eq!(sorted(&db), ["1", "2", "3"]);
    keep(
        &db,
        SETTINGS_STORE,
        "merge_liked_videos",
        &Typed::Bool(false),
        1,
    )
    .unwrap();
    assert_eq!(sorted(&db), ["video", "1", "2", "3"]);
}

// ---------------------------------------------------------------- what the page shows

fn list(id: &str) -> BrowseItem {
    BrowseItem::Playlist {
        id: id.into(),
        title: format!("List {id}"),
        subtitle: "Playlist".into(),
        thumbnail: None,
        is_mix: false,
        seed_video_id: None,
        params: None,
        owned: false,
    }
}

fn ids(all: &[BrowseItem]) -> Vec<&str> {
    all.iter().map(BrowseItem::id).collect()
}

/// A tab's tiles in one line: "+" for New playlist, "^" for Uploads, folders by name in brackets.
fn shown(yours: &Yours, tab: Tab) -> String {
    let cell = |c: &Tile| match c {
        Tile::New => "+".into(),
        Tile::Uploads => "^".into(),
        Tile::Folder(f) => format!("[{}: {}]", f.name, f.lists.join(" ")),
        Tile::Item(i) => i.id().to_owned(),
    };
    let all: Vec<String> = yours.cells(tab).iter().map(cell).collect();
    all.join(" ")
}

fn theirs() -> Account {
    Account {
        playlists: ["LM", "PLa", "PLb", "PLc"].map(list).to_vec(),
        uploads: true,
        ..Account::default()
    }
}

fn yours(db: &Db) -> Yours {
    read(db, Some(&theirs()), false, 0).unwrap()
}

fn set(db: &Db, store: &str, key: &str, value: &str) {
    keep(db, store, key, &Typed::Str(value.into()), 1).unwrap();
}

fn folder_named(db: &Db, name: &str) -> String {
    let yours = yours(db);
    let f = yours.folders.iter().find(|f| f.name == name).unwrap();
    f.id.clone()
}

#[test]
fn f003_ac004_folders_pins_order_and_hiding() {
    let mut db = Db::open_in_memory().unwrap();
    // "Liked Music" is the Songs tab.
    assert_eq!(shown(&yours(&db), Tab::Playlists), "+ ^ PLa PLb PLc");

    new_folder(&mut db, " Weekend ", "PLb", 5).unwrap();
    assert_eq!(
        shown(&yours(&db), Tab::Playlists),
        "+ ^ [Weekend: PLb] PLa PLc"
    );
    let weekend = folder_named(&db, "Weekend");
    assert!(move_to(&mut db, "VLPLc", Some(&weekend), 6).unwrap());
    let y = yours(&db);
    assert_eq!(ids(&y.lists_in(&y.folders[0])), ["PLb", "PLc"]);
    // One folder at most.
    new_folder(&mut db, "", "PLc", 7).unwrap();
    assert_eq!(
        shown(&yours(&db), Tab::Playlists),
        "+ ^ [Weekend: PLb] [Folder: PLc] PLa"
    );
    assert!(!move_to(&mut db, "PLa", Some("folder:gone"), 8).unwrap());

    let y = yours(&db);
    pin(&db, &y.folders[1].pin(), true, 9).unwrap();
    pin(&db, "PLa", true, 9).unwrap();
    assert_eq!(
        shown(&yours(&db), Tab::Playlists),
        "[Folder: PLc] + ^ [Weekend: PLb] PLa"
    );
    keep(
        &db,
        SETTINGS_STORE,
        "library_folders_last",
        &Typed::Bool(true),
        9,
    )
    .unwrap();
    assert_eq!(
        shown(&yours(&db), Tab::Playlists),
        "[Folder: PLc] + ^ PLa [Weekend: PLb]"
    );

    take_apart(&db, &weekend, 10).unwrap();
    move_to(&mut db, "PLc", None, 10).unwrap();
    // Pinned ones lead whatever the order.
    assert_eq!(
        shown(&yours(&db), Tab::Playlists),
        "[Folder: ] + ^ PLa PLb PLc"
    );
    arrange(&mut db, &["PLc", "PLb"].map(String::from), 11).unwrap();
    assert_eq!(yours(&db).sort(Tab::Playlists), "CUSTOM");
    assert_eq!(
        shown(&yours(&db), Tab::Playlists),
        "[Folder: ] + ^ PLa PLc PLb"
    );
    hide(&db, "VLPLc", true, 12).unwrap();
    assert_eq!(shown(&yours(&db), Tab::Playlists), "[Folder: ] + ^ PLa PLb");
    hide(&db, "PLc", false, 13).unwrap();
    assert!(!yours(&db).hidden("PLc"));

    // The folder that went keeps its row, for the sync.
    let sql = "SELECT changed_at FROM folders WHERE deleted = 1";
    let at: i64 = db.conn().query_row(sql, [], |r| r.get(0)).unwrap();
    assert_eq!(at, 10);
}

#[test]
fn f003_ac004_views_tabs_and_tiles_are_kept_as_android_keeps_them() {
    let db = Db::open_in_memory().unwrap();
    let y = yours(&db);
    assert!(!y.as_list(Tab::Playlists) && y.shows_tab(Tab::History));
    set(&db, SETTINGS_STORE, "library_view", "LIST");
    set(
        &db,
        SETTINGS_STORE,
        "library_views",
        &y.views_with(Tab::Albums, false),
    );
    set(
        &db,
        SETTINGS_STORE,
        "library_hidden_tabs",
        &y.tabs_with(Tab::History, false),
    );
    set(
        &db,
        SETTINGS_STORE,
        "library_tiles",
        &y.tiles_with(NEW_PLAYLIST, false),
    );
    let y = yours(&db);
    assert!(y.as_list(Tab::Playlists) && !y.as_list(Tab::Albums));
    assert!(!y.shows_tab(Tab::History) && y.shows_tab(Tab::Songs));
    assert_eq!(shown(&y, Tab::Playlists), "^ PLa PLb PLc");
    // The tiles this PC doesn't have yet stay as the phone set them.
    assert!(y.text("library_tiles").unwrap().contains("REPLAY"));
    assert!(y.shows_tab(Tab::Playlists));
    assert_eq!(
        y.views_with(Tab::Albums, true),
        "ALBUMS=LIST",
        "one entry for a tab"
    );
}

#[test]
fn f003_ac002_signed_out_the_likes_of_this_pc_make_the_library() {
    let db = Db::open_in_memory().unwrap();
    let sql = "
        INSERT INTO songs (id, title, artist_name, artist_id, artists_json, album_title, album_id, duration_sec, is_video)
          VALUES ('one', 'B one', 'Queen', 'UCq', NULL, 'Jazz', 'MPj', 1, 0),
                 ('two', 'A two', 'Queen', 'UCq', NULL, 'Jazz', 'MPj', 1, 0),
                 ('three', 'C three', 'ABBA', 'UCa', NULL, NULL, NULL, 1, 0);
        INSERT INTO likes (song_id, liked_at, changed_at, deleted)
          VALUES ('one', 1, 1, 0), ('two', 2, 2, 0), ('three', 3, 3, 0);
        INSERT INTO plays (song_id, played_at, played_ms, changed_at) VALUES
          ('one', 8640000000 + 43200000, 1, 1), ('two', 17280000000 + 43200000, 1, 1), ('two', 17280000000 + 43200001, 1, 1);";
    db.conn().execute_batch(sql).unwrap();
    let y = read(&db, None, false, 86_400_000 * 200 + 43_200_002).unwrap();
    let songs = |y: &Yours| {
        let all = y.sorted_songs().into_iter();
        all.map(|s| s.id).collect::<Vec<_>>().join(" ")
    };
    assert_eq!(songs(&y), "three two one");
    assert_eq!(shown(&y, Tab::Albums), "MPj");
    assert_eq!(shown(&y, Tab::Artists), "UCq UCa");
    let plays: Vec<_> = y.plays.iter().map(|(_, s)| s.id.as_str()).collect();
    assert_eq!(plays, ["two", "one"], "one after another shows once");
    assert_eq!(y.plays[0].0, "Today");
    assert_eq!(y.plays[1].0, "11 April 1970");

    set(&db, ORDER_STORE, &Tab::Songs.sort_key(), "TITLE");
    set(&db, ORDER_STORE, &Tab::Artists.sort_key(), "NAME");
    let y = read(&db, None, false, 0).unwrap();
    assert_eq!(songs(&y), "two one three");
    assert_eq!(shown(&y, Tab::Artists), "UCa UCq");
}

#[test]
fn f003_ac004_a_link_opens_only_a_playlist_of_youtubes() {
    let good = [
        (
            "https://music.youtube.com/playlist?list=PLabc-_1&si=x",
            "PLabc-_1",
        ),
        (
            "look: https://www.youtube.com/watch?v=a&list=RDmix",
            "RDmix",
        ),
        ("HTTPS://YOUTU.BE/a?list=PL1", "PL1"),
    ];
    for (text, id) in good {
        assert_eq!(linked_list(text).as_deref(), Some(id), "{text}");
    }
    for text in [
        "",
        "PLabc",
        "https://youtube.com.evil.test/?list=PL1",
        "https://notyoutube.com/?list=PL1",
        "https://evil.test/youtube.com?list=PL1",
        "https://www.youtube.com/watch?v=a",
        "https://www.youtube.com/playlist?list=a%2Fb",
        "https://www.youtube.com/playlist?list=",
        "file://youtube.com/?list=PL1",
    ] {
        assert_eq!(linked_list(text), None, "{text}");
    }
    assert_eq!(count_of(1, "song"), "1 song");
    assert_eq!(count_of(1_234_567, "song"), "1,234,567 songs");
}

// ---------------------------------------------------------------- the worker

type Kept = Arc<Mutex<Db>>;

fn worker(db: &Kept, source: impl Fn() -> Arc<Music> + Send + Sync + 'static) -> Pages {
    Pages::start(db.clone(), Arc::new(source), Arc::new(|| 1_000), || {}).unwrap()
}

fn kept() -> Kept {
    Arc::new(Mutex::new(Db::open_in_memory().unwrap()))
}

fn when(p: &Pages, what: &str, is: impl Fn(&State) -> bool) -> Arc<State> {
    let begun = Instant::now();
    loop {
        let state = p.state();
        if is(&state) {
            return state;
        }
        let waited = begun.elapsed();
        assert!(waited < Duration::from_secs(10), "{what}: {state:?}");
        std::thread::sleep(Duration::from_millis(5));
    }
}

fn read_by(p: &Pages) -> Arc<State> {
    p.ask(Ask::Shown);
    when(p, "the library", |s| {
        s.reading.is_empty() && (!s.yours.playlists.is_empty() || !s.unread.is_empty())
    })
}

/// Waits until the account's lists are kept.
fn stored(db: &Kept) {
    let sql = "SELECT COUNT(*) FROM prefs WHERE store = 'account' AND key = 'library'";
    let begun = Instant::now();
    while db
        .lock()
        .unwrap()
        .conn()
        .query_row(sql, [], |r| r.get::<_, i64>(0))
        .unwrap()
        == 0
    {
        assert!(begun.elapsed() < Duration::from_secs(10), "nothing kept");
        std::thread::sleep(Duration::from_millis(5));
    }
}

#[test]
fn f003_ac002_the_accounts_library_shows_and_is_there_offline_the_next_time() {
    let db = kept();
    let (m, seen) = music(true, account("whole"));
    let m = Arc::new(m);
    let p = worker(&db, move || m.clone());
    let s = read_by(&p);
    assert!(s.unread.is_empty(), "{:?}", s.unread);
    assert_eq!(ids(&s.yours.playlists), ["PLone", "PLtwo"]);
    assert_eq!(s.yours.songs.len(), 3);
    assert_eq!(s.yours.albums.len(), 2);
    assert_eq!(s.yours.artists.len(), 3);
    stored(&db);
    // Not again so soon.
    let asked = seen.lock().unwrap().len();
    p.ask(Ask::Shown);
    p.ask(Ask::Keep(ORDER_STORE, "x".into(), Typed::Bool(true)));
    std::thread::sleep(Duration::from_millis(50));
    assert_eq!(seen.lock().unwrap().len(), asked);

    // The next start, without a network.
    let (m, _) = music(true, |_| (500, "{}".into()));
    let m = Arc::new(m);
    let p = worker(&db, move || m.clone());
    let s = read_by(&p);
    assert_eq!(s.unread.len(), 4, "{:?}", s.unread);
    assert_eq!(ids(&s.yours.playlists), ["PLone", "PLtwo"]);
    assert_eq!(s.yours.songs.len(), 3);
}

#[test]
fn f003_ac002_likes_cut_short_take_nothing_away() {
    let db = kept();
    let cut = Arc::new(AtomicBool::new(false));
    let (whole, part, now) = (account("whole"), account("cut"), cut.clone());
    let (m, _) = music(true, move |a| match now.load(SeqCst) {
        true => part(a),
        false => whole(a),
    });
    let m = Arc::new(m);
    let p = worker(&db, move || m.clone());
    assert_eq!(read_by(&p).yours.songs.len(), 3);
    cut.store(true, SeqCst);
    p.ask(Ask::Sync);
    let s = when(&p, "the second read", |s| {
        s.reading.is_empty() && s.yours.albums.is_empty()
    });
    assert_eq!(s.yours.songs.len(), 3);
}

#[test]
fn f003_ac002_another_account_shows_nothing_of_the_one_before() {
    let db = kept();
    let first = Arc::new(music(true, account("whole")).0);
    let none = Arc::new(music(false, |_| (404, "{}".into())).0);
    let out = Arc::new(AtomicBool::new(false));
    let now = out.clone();
    let p = worker(&db, move || match now.load(SeqCst) {
        true => none.clone(),
        false => first.clone(),
    });
    read_by(&p);
    stored(&db);
    // What signing out does, `ACCOUNT_SCOPED`.
    for sql in prism_core::account::ACCOUNT_SCOPED {
        db.lock().unwrap().conn().execute(sql, []).unwrap();
    }
    out.store(true, SeqCst);
    p.ask(Ask::Shown);
    let s = when(&p, "signed out", |s| !s.yours.signed_in);
    assert!(s.yours.playlists.is_empty() && s.yours.songs.is_empty());
    assert!(s.yours.artists.is_empty() && s.yours.albums.is_empty());
}

#[test]
fn f003_ac004_gathered_songs_come_once_each_and_what_fails_is_left_out() {
    let db = kept();
    let own = new_list(&db.lock().unwrap(), "Mine", 1).unwrap();
    let songs = [Song::new("song0000001".into(), "One".into())];
    add_songs(&mut db.lock().unwrap(), &own, &songs, 1).unwrap();
    let (m, _) = music(true, account("whole"));
    let m = Arc::new(m);
    let p = worker(&db, move || m.clone());
    let source = Source {
        kind: Kind::Library,
        origin: None,
        title: "Weekend".into(),
    };
    let gather = |number, from: Vec<Place>| {
        p.ask(Ask::Gather {
            number,
            from,
            source: source.clone(),
            how: How::Shuffle,
        });
        let s = when(&p, "the songs", |s| {
            s.radio.as_ref().is_some_and(|r| r.number == number)
        });
        s.radio.clone().unwrap()
    };
    let all = gather(
        1,
        vec![
            Place::Playlist(own),
            Place::Playlist("LM".into()),
            Place::Playlist("PLgone".into()),
        ],
    );
    assert_eq!(all.how, How::Shuffle);
    let all: Vec<_> = all.songs.unwrap().into_iter().map(|s| s.id).collect();
    assert_eq!(all, ["song0000001", "song0000002", "song0000003"]);
    let none = gather(2, vec![Place::Playlist("PLgone".into())]);
    assert!(
        matches!(none.songs, Err(Trouble::Other | Trouble::Offline)),
        "{none:?}"
    );
}

#[test]
fn f003_ac004_a_folders_page_follows_what_is_moved_and_goes_with_it() {
    let db = kept();
    let (m, _) = music(true, account("whole"));
    let m = Arc::new(m);
    let p = worker(&db, move || m.clone());
    read_by(&p);
    p.ask(Ask::NewFolder("Weekend".into(), "PLone".into()));
    let s = when(&p, "the folder", |s| !s.yours.folders.is_empty());
    let id = s.yours.folders[0].id.clone();
    let place = Place::Folder(id.clone());
    p.ask(Ask::Open(place.clone()));
    let holds = |s: &State, want: &[&str]| matches!(s.page(&place), Some(Page::Items(i)) if ids(&i.items) == want);
    when(&p, "its page", |s| holds(s, &["PLone"]));
    p.ask(Ask::MoveTo("PLtwo".into(), Some(id.clone())));
    when(&p, "what moved", |s| holds(s, &["PLone", "PLtwo"]));
    p.ask(Ask::TakeApart(id));
    when(&p, "the folder gone", |s| {
        s.page(&place) == Some(&Page::Gone)
    });
}

#[test]
fn f003_ac002_the_accounts_history_comes_when_asked_for() {
    let db = kept();
    let (m, _) = music(true, account("whole"));
    let m = Arc::new(m);
    let p = worker(&db, move || m.clone());
    p.ask(Ask::History);
    let s = when(&p, "the history", |s| s.history.is_some());
    let days = s.history.clone().unwrap().unwrap();
    let days: Vec<_> = days.iter().map(|(d, s)| (d.as_str(), s.len())).collect();
    assert_eq!(days, [("Today", 2), ("Last week", 1)]);
}

fn own_list(id: &str) -> BrowseItem {
    BrowseItem::Playlist {
        id: id.into(),
        title: id.into(),
        subtitle: String::new(),
        thumbnail: None,
        is_mix: false,
        seed_video_id: None,
        params: None,
        owned: true,
    }
}

#[test]
fn f003_ac005_parity_a_new_playlist_shows_ten_minutes_before_youtube_lists_it() {
    let f: serde_json::Value =
        serde_json::from_str(include_str!("fixtures/parity/library_changes.json")).unwrap();
    let text = |v: &serde_json::Value| v.as_str().unwrap().to_owned();
    let texts = |v: &serde_json::Value| v.as_array().unwrap().iter().map(text).collect::<Vec<_>>();
    let now = 1_000_000_000;
    let mut a = Account::default();
    for m in f["made"].as_array().unwrap() {
        a.put(own_list(&text(&m["id"])), now - m["ms"].as_i64().unwrap());
    }
    let fetched = texts(&f["fetched"]);
    a.playlists_came(fetched.iter().map(|id| own_list(id)).collect(), now);
    let shown: Vec<_> = a.playlists.iter().map(|i| i.id().to_owned()).collect();
    assert_eq!(shown, texts(&f["shown"]));
    let mut still: Vec<_> = a.changes.iter().map(|c| c.item.id().to_owned()).collect();
    still.sort();
    assert_eq!(still, texts(&f["still"]));
}

#[test]
fn f003_ac005_a_playlist_taken_out_stays_out_for_ten_minutes_at_most() {
    let list = own_list("PL");
    let mut a = Account {
        playlists: vec![list.clone()],
        ..Account::default()
    };
    a.take_out(&list, 0);
    a.playlists_came(vec![list.clone()], 600_000);
    assert!(a.playlists.is_empty());
    a.playlists_came(vec![list.clone()], 600_001);
    assert_eq!(a.playlists, [list]);
}
