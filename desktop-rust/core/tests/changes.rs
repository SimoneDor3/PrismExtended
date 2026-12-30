//! Plan S2.10, F-003 AC-003 and AC-005: what the listener changes, through the pages' worker. The account is a made-up one
//! on this PC that keeps what it is told, refuses, answers late or not at all. Nothing here reaches YouTube.

use prism_core::db::Db;
use prism_core::library;
use prism_core::pages::{Ask, NewList, Page, Pages, Place, Radio, State};
use prism_core::player::queue::Source;
use prism_core::ytm::model::{BrowseItem, Song};
use prism_core::ytm::music::Music;
use serde_json::{Value, json};
use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, Ordering::SeqCst};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use ytm_server::{Asked, music};

mod ytm_server;

type Kept = Arc<Mutex<Db>>;
const NOW: i64 = 1_000;

fn id(n: usize) -> String {
    format!("song{n:07}")
}

fn song(n: usize) -> Song {
    Song::new(id(n), format!("Song {n}"))
}

/// A playlist: its id, its name, and its songs, each with the number of its place.
type List = (String, String, Vec<(usize, String)>);

/// The account: its playlists and liked songs, what it was asked to change, and how it answers.
#[derive(Default)]
struct Account {
    /// Id, name, and the songs by number; a song's slot is its place in the list at first.
    lists: Vec<List>,
    liked: Vec<usize>,
    /// The playlists that its saved albums, each "MPRE" and the same, are saved by.
    albums: Vec<String>,
    /// "endpoint what", in order.
    told: Vec<String>,
    bodies: Vec<Value>,
    /// The answer to the changes of an endpoint, instead of making them.
    refuses: HashMap<&'static str, (u16, String)>,
    /// It makes changes, but its lists don't show them yet.
    slow_to_show: bool,
    /// The songs it won't take into a playlist.
    wont_take: Vec<usize>,
    /// How often its library was read.
    reads: usize,
}

fn browse_card(id: &str, title: &str, count: usize) -> Value {
    json!({"musicTwoRowItemRenderer": {
        "title": {"runs": [{"text": title}]},
        "subtitle": {"runs": [{"text": "Playlist"}, {"text": " • "}, {"text": format!("{count} songs")}]},
        "navigationEndpoint": {"browseEndpoint": {"browseId": format!("VL{id}"),
            "browseEndpointContextSupportedConfigs": {"browseEndpointContextMusicConfig":
                {"pageType": "MUSIC_PAGE_TYPE_PLAYLIST"}}}},
        "menu": {"deletePlaylistEndpoint": {"playlistId": id}},
    }})
}

fn album_card(list: &str) -> Value {
    let mut card = browse_card("x", "An album", 0);
    let item = &mut card["musicTwoRowItemRenderer"];
    item["navigationEndpoint"] = json!({"browseEndpoint": {
        "browseId": format!("MPRE{list}"),
        "browseEndpointContextSupportedConfigs": {"browseEndpointContextMusicConfig": {"pageType": "MUSIC_PAGE_TYPE_ALBUM"}},
    }});
    item["thumbnailOverlay"] = json!({"musicItemThumbnailOverlayRenderer": {"content": {"musicPlayButtonRenderer": {
        "playNavigationEndpoint": {"watchPlaylistEndpoint": {"playlistId": list}},
    }}}});
    card
}

fn song_row(n: usize, slot: &str) -> Value {
    json!({"musicResponsiveListItemRenderer": {
        "playlistItemData": {"videoId": id(n), "playlistSetVideoId": slot},
        "flexColumns": [{"musicResponsiveListItemFlexColumnRenderer":
            {"text": {"runs": [{"text": format!("Song {n}")}]}}}],
    }})
}

fn next_page(token: &str) -> Value {
    json!([{"nextContinuationData": {"continuation": token}}])
}

impl Account {
    fn list(&mut self, id: &str) -> Option<&mut List> {
        let id = id.strip_prefix("VL").unwrap_or(id).to_owned();
        self.lists.iter_mut().find(|l| l.0 == id)
    }

    fn songs(&mut self, id: &str) -> Vec<usize> {
        self.list(id).unwrap().2.iter().map(|(n, _)| *n).collect()
    }

    fn page_of(&mut self, id: &str, from: usize) -> (u16, String) {
        let size = 100;
        let Some((id, title, songs)) = self.list(id).cloned() else {
            return (404, "{}".into());
        };
        let rows = songs.iter().skip(from).take(size);
        let mut shelf =
            json!({"contents": rows.map(|(n, slot)| song_row(*n, slot)).collect::<Vec<_>>()});
        if songs.len() > from + size {
            shelf["continuations"] = next_page(&format!("{id}+{}", from + size));
        }
        let page = match from {
            0 => json!({
                "header": {"musicEditablePlaylistDetailHeaderRenderer": {
                    "header": {"musicResponsiveHeaderRenderer": {"title": {"runs": [{"text": title}]}}},
                    "editHeader": {"musicPlaylistEditHeaderRenderer": {"privacy": "PRIVATE"}},
                }},
                "contents": {"musicPlaylistShelfRenderer": shelf},
            }),
            _ => json!({"continuationContents": {"musicPlaylistShelfContinuation": shelf}}),
        };
        (200, page.to_string())
    }

    fn browse(&mut self, id: &str) -> (u16, String) {
        let grid = |items: Vec<Value>| {
            let grid = json!({"contents": {"gridRenderer": {"items": items}}});
            (200, grid.to_string())
        };
        if let Some((list, from)) = id.split_once('+') {
            let list = list.to_owned();
            return self.page_of(&list, from.parse().unwrap());
        }
        match id {
            "FEmusic_liked_playlists" => {
                self.reads += 1;
                let lists = self.lists.iter();
                grid(
                    lists
                        .map(|(id, t, s)| browse_card(id, t, s.len()))
                        .collect(),
                )
            }
            "VLLM" => {
                let rows: Vec<Value> = self.liked.iter().map(|n| song_row(*n, "x")).collect();
                let page = json!({"contents": {"musicPlaylistShelfRenderer": {"contents": rows}}});
                (200, page.to_string())
            }
            "FEmusic_liked_albums" => grid(self.albums.iter().map(|a| album_card(a)).collect()),
            _ if id.starts_with("FEmusic") => grid(Vec::new()),
            id => {
                let id = id.to_owned();
                self.page_of(&id, 0)
            }
        }
    }

    fn change(&mut self, a: &Asked) -> (u16, String) {
        let body = &a.body;
        let number = |v: &Value| {
            v.as_str()
                .and_then(|id| id.strip_prefix("song")?.parse().ok())
        };
        let target = &body["target"];
        let what = target["videoId"].as_str().or(target["playlistId"].as_str());
        let what = what
            .or(body["playlistId"].as_str())
            .or(body["title"].as_str());
        let what = what.or(body["channelIds"][0].as_str()).unwrap_or_default();
        self.told.push(format!("{} {what}", a.endpoint));
        self.bodies.push(body.clone());
        if let Some(answer) = self.refuses.get(a.endpoint.as_str()) {
            return answer.clone();
        }
        if self.slow_to_show {
            return (
                200,
                r#"{"status":"STATUS_SUCCEEDED","playlistId":"PLnew"}"#.into(),
            );
        }
        let mut results = Vec::new();
        match a.endpoint.as_str() {
            _ if what.starts_with("OLAK") => self.albums.retain(|a| a != what),
            "like/like" | "like/removelike" => {
                if let Some(n) = number(&target["videoId"]) {
                    self.liked.retain(|l| *l != n);
                    if a.endpoint == "like/like" {
                        self.liked.insert(0, n);
                    }
                }
            }
            "playlist/create" => {
                let ids = body["videoIds"].as_array().unwrap();
                let songs = ids.iter().filter_map(number);
                let songs = songs.map(|n: usize| (n, format!("s{n}"))).collect();
                let title = body["title"].as_str().unwrap().to_owned();
                self.lists.insert(0, ("PLnew".into(), title, songs));
            }
            "playlist/delete" => self.lists.retain(|l| l.0 != what),
            "browse/edit_playlist" => {
                let mut adds = body["actions"].as_array().unwrap().iter();
                if adds.any(|a| {
                    number(&a["addedVideoId"]).is_some_and(|n| self.wont_take.contains(&n))
                }) {
                    return (400, "{}".into());
                }
                let list = self.list(what).unwrap();
                for action in body["actions"].as_array().unwrap() {
                    let slot = action["setVideoId"].as_str().unwrap_or_default();
                    let at = list.2.iter().position(|(_, s)| s == slot);
                    match action["action"].as_str().unwrap() {
                        "ACTION_ADD_VIDEO" => {
                            let n: usize = number(&action["addedVideoId"]).unwrap();
                            if list.2.iter().all(|(had, _)| *had != n) {
                                list.2.push((n, format!("s{n}")));
                                results.push(
                                    json!({"playlistEditVideoAddedResultData": {"videoId": id(n)}}),
                                );
                            }
                        }
                        "ACTION_REMOVE_VIDEO" => match at {
                            Some(at) => drop(list.2.remove(at)),
                            None => return (400, "{}".into()),
                        },
                        "ACTION_MOVE_VIDEO_BEFORE" => {
                            let moved = list.2.remove(at.unwrap());
                            let next = action["movedSetVideoIdSuccessor"].as_str();
                            let to = list.2.iter().position(|(_, s)| Some(s.as_str()) == next);
                            list.2.insert(to.unwrap_or(list.2.len()), moved);
                        }
                        "ACTION_SET_PLAYLIST_NAME" => {
                            list.1 = action["playlistName"].as_str().unwrap().into();
                        }
                        _ => {}
                    }
                }
            }
            _ => {}
        }
        let answer = json!({"status": "STATUS_SUCCEEDED", "playlistId": "PLnew", "playlistEditResults": results});
        (200, answer.to_string())
    }
}

/// Prism with that account, or signed out.
struct Desk {
    p: Pages,
    db: Kept,
    account: Arc<Mutex<Account>>,
    /// The changes wait until this is set.
    go: Arc<AtomicBool>,
}

fn mine() -> Place {
    Place::Playlist("PLmine".into())
}

impl Desk {
    fn new(signed_in: bool, account: Account) -> Desk {
        let db = Arc::new(Mutex::new(Db::open_in_memory().unwrap()));
        Desk::with(signed_in, Arc::new(Mutex::new(account)), db)
    }

    fn with(signed_in: bool, account: Arc<Mutex<Account>>, db: Kept) -> Desk {
        let go = Arc::new(AtomicBool::new(true));
        let m = Arc::new(service(signed_in, &account, &go));
        let source = Arc::new(move || m.clone());
        let p = Pages::start(db.clone(), source, Arc::new(|| NOW as u64), || {}).unwrap();
        let d = Desk { p, db, account, go };
        if signed_in {
            d.reads(Ask::Shown);
        }
        d
    }

    /// Signed in, with the playlist "Mine" of songs 1 to `n`, open and Library read.
    fn mine(n: usize) -> Desk {
        let songs = (1..=n).map(|n| (n, format!("s{n}"))).collect();
        let other = vec![(90, "s90".to_owned())];
        let d = Desk::new(
            true,
            Account {
                lists: vec![
                    ("PLmine".into(), "Mine".into(), songs),
                    ("PLother".into(), "Other".into(), other),
                ],
                ..Account::default()
            },
        );
        d.p.ask(Ask::Open(mine()));
        d.when("the page", |s| list_songs(s).len() == n);
        d
    }

    /// Has the account's library read again.
    fn read(&self) -> Arc<State> {
        self.reads(Ask::Sync)
    }

    fn reads(&self, ask: Ask) -> Arc<State> {
        let before = self.account.lock().unwrap().reads;
        self.p.ask(ask);
        self.when("the library", |s| {
            self.account.lock().unwrap().reads > before && s.reading.is_empty()
        })
    }

    fn when(&self, what: &str, is: impl Fn(&State) -> bool) -> Arc<State> {
        let begun = Instant::now();
        loop {
            let state = self.p.state();
            if is(&state) {
                return state;
            }
            let told = &self.account.lock().unwrap().told;
            let waited = begun.elapsed();
            assert!(
                waited < Duration::from_secs(10),
                "{what}: {state:?} {told:?}"
            );
            std::thread::sleep(Duration::from_millis(5));
        }
    }

    fn says(&self, word: &str) -> Arc<State> {
        self.when(word, |s| s.word.1 == word)
    }

    /// What the account was told, once it is `n` things.
    fn told(&self, n: usize) -> Vec<String> {
        self.when(&format!("{n} changes"), |_| {
            self.account.lock().unwrap().told.len() >= n
        });
        self.account.lock().unwrap().told.clone()
    }

    fn refuse(&self, endpoint: &'static str, status: u16) {
        let mut a = self.account.lock().unwrap();
        a.refuses.insert(endpoint, (status, "{}".into()));
    }

    fn rows(&self, sql: &str) -> Vec<(String, i64, i64)> {
        let db = self.db.lock().unwrap();
        let mut q = db.conn().prepare(sql).unwrap();
        let rows = q.query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)));
        rows.unwrap().map(Result::unwrap).collect()
    }
}

fn service(signed_in: bool, account: &Arc<Mutex<Account>>, go: &Arc<AtomicBool>) -> Music {
    let (account, go) = (account.clone(), go.clone());
    let answer = move |a: &Asked| match a.endpoint.as_str() {
        "browse" => account.lock().unwrap().browse(&a.text),
        "next" => {
            let song = |n: usize| json!({"playlistPanelVideoRenderer": {"videoId": id(n), "title": {"runs": [{"text": "x"}]}}});
            let panel = json!({"playlistPanelRenderer": {"contents": [song(1), song(2), song(3)]}});
            (200, panel.to_string())
        }
        _ => {
            while !go.load(SeqCst) {
                std::thread::sleep(Duration::from_millis(2));
            }
            account.lock().unwrap().change(a)
        }
    };
    music(signed_in, answer).0
}

/// The numbers of the songs of [mine] as it shows.
fn list_songs(s: &State) -> Vec<usize> {
    match s.page(&mine()) {
        Some(Page::Collection(c)) => numbers(&c.page.songs),
        _ => Vec::new(),
    }
}

fn numbers(songs: &[Song]) -> Vec<usize> {
    songs.iter().map(|s| s.id[4..].parse().unwrap()).collect()
}

fn names(s: &State) -> Vec<&str> {
    s.yours.playlists.iter().map(BrowseItem::title).collect()
}

fn new(name: &str) -> NewList {
    NewList {
        name: name.into(),
        privacy: "UNLISTED".into(),
    }
}

fn like(n: usize, on: bool) -> Ask {
    Ask::Like(Box::new(song(n)), on)
}

fn item(d: &Desk, name: &str) -> BrowseItem {
    let s = d.p.state();
    let mut all = s.yours.playlists.iter();
    all.find(|i| i.title() == name).unwrap().clone()
}

// ---------------------------------------------------------------- without an account

#[test]
fn f003_ac003_signed_out_a_like_is_this_pcs_and_its_removal_keeps_the_row() {
    let d = Desk::new(false, Account::default());
    d.p.ask(like(1, true));
    let s = d.says("Added to liked songs");
    assert!(s.yours.liked.contains(&id(1)));
    assert_eq!(numbers(&s.yours.songs), [1]);
    let all = "SELECT song_id, changed_at, deleted FROM likes";
    assert_eq!(d.rows(all), [(id(1), NOW, 0)]);
    d.p.ask(like(1, false));
    let s = d.says("Removed from liked songs");
    assert!(s.yours.liked.is_empty() && s.yours.songs.is_empty());
    assert_eq!(d.rows(all), [(id(1), NOW, 1)]);
    assert!(d.account.lock().unwrap().told.is_empty());
}

#[test]
fn f003_ac003_signed_out_a_playlist_is_made_named_rearranged_and_deleted_here() {
    let d = Desk::new(false, Account::default());
    d.p.ask(Ask::AddToNew(new("Drive"), vec![song(1), song(2), song(3)]));
    let s = d.says("Added 3 songs to Drive");
    let place = Place::Playlist(s.library.lists[0].id.clone());
    d.p.ask(Ask::Open(place.clone()));
    let shown = |s: &State| match s.page(&place) {
        Some(Page::Collection(c)) => numbers(&c.page.songs),
        _ => Vec::new(),
    };
    d.when("the page", |s| shown(s) == [1, 2, 3]);
    let reorder = |n: usize, before: Option<usize>| Ask::Reorder {
        place: place.clone(),
        song: id(n),
        before: before.map(id),
    };
    d.p.ask(reorder(3, Some(1)));
    d.p.ask(reorder(1, None));
    d.when("the order", |s| shown(s) == [3, 2, 1]);
    d.p.ask(Ask::Remove(place.clone(), id(2)));
    let s = d.says("Removed from Drive");
    d.when("one less", |s| shown(s) == [3, 1]);
    assert_eq!(s.library.lists[0].songs, 2);
    d.p.ask(Ask::Describe {
        place: place.clone(),
        title: Some(" Night drive ".into()),
        about: Some("For the road".into()),
        privacy: None,
    });
    d.says("Saved");
    let s = d.when("the name", |s| names(s) == ["Night drive"]);
    let Some(Page::Collection(c)) = s.page(&place) else {
        panic!()
    };
    assert_eq!(c.page.title, "Night drive");
    assert_eq!(c.page.description.as_deref(), Some("For the road"));
    d.p.ask(Ask::Delete(item(&d, "Night drive")));
    let s = d.says("Deleted Night drive");
    assert!(names(&s).is_empty() && s.library.lists.is_empty());
    let all = "SELECT title, changed_at, deleted FROM playlists";
    assert_eq!(d.rows(all), [("Night drive".into(), NOW, 1)]);
    d.p.ask(Ask::Open(place.clone()));
    d.when("no page", |s| s.page(&place) == Some(&Page::Gone));
    assert!(d.account.lock().unwrap().told.is_empty());
}

#[test]
fn f003_ac003_a_song_that_is_not_for_the_listener_is_not_liked_and_no_radio_brings_it() {
    let d = Desk::new(false, Account::default());
    d.p.ask(like(2, true));
    d.p.ask(Ask::Dislike(Box::new(song(2)), true));
    let s = d.says("Got it — Prism will steer clear of this song");
    assert!(s.yours.liked.is_empty());
    assert!(s.library.disliked.contains(&id(2)));
    let all =
        "SELECT value, changed_at, deleted FROM prefs WHERE store = 'dislikes' AND key = 'ids'";
    assert_eq!(d.rows(all), [(format!("ss:[\"{}\"]", id(2)), NOW, 0)]);
    let radio = |number, video: Option<usize>| {
        d.p.ask(Ask::Radio {
            number,
            from: Radio {
                list: "RDx".into(),
                video: video.map(id),
                params: None,
            },
            source: Source::default(),
        });
        let s = d.when("a radio", |s| {
            s.radio.as_ref().is_some_and(|r| r.number == number)
        });
        numbers(s.radio.as_ref().unwrap().songs.as_ref().unwrap())
    };
    assert_eq!(radio(1, None), [1, 3]);
    assert_eq!(radio(2, Some(2)), [1, 2, 3], "the one asked for stays");
    d.p.ask(Ask::Dislike(Box::new(song(2)), false));
    d.when("no longer", |s| s.library.disliked.is_empty());
}

// ---------------------------------------------------------------- likes in the account

#[test]
fn f003_ac005_a_like_shows_before_youtube_answers_and_quick_presses_arrive_in_order() {
    let d = Desk::mine(1);
    d.go.store(false, SeqCst);
    for on in [true, false, true] {
        d.p.ask(like(5, on));
    }
    let s = d.when("the like", |s| s.yours.liked.contains(&id(5)));
    assert_eq!(numbers(&s.yours.songs), [5]);
    assert!(d.account.lock().unwrap().told.is_empty());
    d.go.store(true, SeqCst);
    let five = id(5);
    let expected = ["like/like", "like/removelike", "like/like"].map(|e| format!("{e} {five}"));
    assert_eq!(d.told(3), expected);
    assert_eq!(d.account.lock().unwrap().liked, [5]);
    // The account's, not this PC's.
    assert!(
        d.rows("SELECT song_id, changed_at, deleted FROM likes")
            .is_empty()
    );
}

#[test]
fn f003_ac005_a_like_without_a_network_stays_and_goes_again_until_the_account_shows_it() {
    let d = Desk::mine(1);
    d.refuse("like/like", 0);
    d.p.ask(like(5, true));
    let s = d.when("the failure", |s| {
        s.word.1.starts_with("Couldn't sync like.")
    });
    assert!(s.yours.liked.contains(&id(5)));
    let tries = d.account.lock().unwrap().told.len();

    // Prism starts again, and the network is back: the reading doesn't take it away, and it is sent once more.
    d.account.lock().unwrap().refuses.clear();
    let d = Desk::with(true, d.account.clone(), d.db.clone());
    assert!(d.p.state().yours.liked.contains(&id(5)));
    d.told(tries + 1);
    d.when("it landed", |_| d.account.lock().unwrap().liked == [5]);
    let told = d.account.lock().unwrap().told.len();
    d.read();
    // Taken off elsewhere since: nothing holds it here any more.
    d.account.lock().unwrap().liked.clear();
    let s = d.read();
    assert!(s.yours.songs.is_empty());
    assert_eq!(d.account.lock().unwrap().told.len(), told);
}

#[test]
fn f003_ac005_an_unlike_the_account_does_not_show_yet_does_not_come_back() {
    let d = Desk::mine(1);
    d.account.lock().unwrap().liked = vec![5, 6];
    d.read();
    d.account.lock().unwrap().slow_to_show = true;
    d.p.ask(like(5, false));
    d.told(1);
    let s = d.read();
    assert_eq!(numbers(&s.yours.songs), [6]);
    d.read();
    d.read();
    let s = d.says("YouTube Music didn't save 1 of your likes. It stays as you set it in Prism.");
    assert_eq!(numbers(&s.yours.songs), [6]);
    assert_eq!(d.account.lock().unwrap().told.len(), 3, "three tries");
}

#[test]
fn f003_ac005_not_for_me_reaches_the_account_after_its_unlike() {
    let d = Desk::mine(1);
    d.p.ask(like(5, true));
    d.p.ask(Ask::Dislike(Box::new(song(5)), true));
    let five = id(5);
    let expected = ["like/like", "like/removelike", "like/dislike"].map(|e| format!("{e} {five}"));
    assert_eq!(d.told(3), expected);
    let s = d.p.state();
    assert!(!s.yours.liked.contains(&five) && s.library.disliked.contains(&five));
}

// ---------------------------------------------------------------- playlists in the account

#[test]
fn f003_ac005_songs_go_into_the_accounts_playlist_and_what_did_not_is_said() {
    let d = Desk::mine(2);
    let add =
        |songs: &[usize]| Ask::AddTo("PLmine".into(), songs.iter().map(|n| song(*n)).collect());
    d.p.ask(add(&[2, 3]));
    d.says("Added to Mine");
    let s = d.when("the page again", |s| list_songs(s) == [1, 2, 3]);
    assert!(
        matches!(s.page(&mine()), Some(Page::Collection(c)) if c.page.set_video_ids.len() == 3)
    );
    d.p.ask(add(&[3]));
    d.says("Already in Mine");
    // One it won't take: the others go in.
    d.account.lock().unwrap().wont_take = vec![5];
    d.p.ask(add(&[4, 5, 6]));
    d.says("Added 2 songs to Mine. 1 song couldn't be added.");
    d.when("the page again", |s| list_songs(s) == [1, 2, 3, 4, 6]);
    d.p.ask(add(&[5]));
    d.when("a refusal", |s| {
        s.word.1.starts_with("Couldn't add to Mine.")
    });
}

#[test]
fn f003_ac005_an_add_whose_answer_is_lost_shows_what_the_playlist_has() {
    let d = Desk::mine(1);
    d.account.lock().unwrap().lists[0].2.push((2, "s2".into()));
    d.refuse("browse/edit_playlist", 0);
    d.p.ask(Ask::AddTo("PLmine".into(), vec![song(2)]));
    d.when("it is told", |s| {
        s.word.1.starts_with("Couldn't add to Mine.")
    });
    // It went in all the same.
    d.when("the page again", |s| list_songs(s) == [1, 2]);
}

#[test]
fn f003_ac005_a_new_playlist_shows_before_youtube_lists_it() {
    let d = Desk::mine(1);
    d.p.ask(Ask::AddToNew(new("Road"), (1..=60).map(song).collect()));
    d.says("Added 60 songs to Road");
    {
        let a = d.account.lock().unwrap();
        assert_eq!(a.bodies[0]["privacyStatus"], "UNLISTED");
        assert_eq!(a.bodies[0]["videoIds"].as_array().unwrap().len(), 50);
        assert_eq!(
            a.told,
            ["playlist/create Road", "browse/edit_playlist PLnew"]
        );
    }
    // YouTube's list is behind.
    let d = Desk::mine(1);
    d.account.lock().unwrap().slow_to_show = true;
    d.p.ask(Ask::NewList(new("Road")));
    d.says("Playlist made");
    let s = d.read();
    assert_eq!(names(&s), ["Road", "Mine", "Other"]);
    let made = ("PLnew".into(), "Road".into(), Vec::new());
    d.account.lock().unwrap().lists.push(made);
    let s = d.read();
    assert_eq!(
        names(&s),
        ["Mine", "Other", "Road"],
        "once, where YouTube has it"
    );
    assert!(s.library.lists.is_empty(), "none on this PC");
}

#[test]
fn f003_ac005_a_playlist_that_was_not_made_is_said_and_not_shown() {
    let d = Desk::mine(1);
    d.refuse("playlist/create", 403);
    d.p.ask(Ask::NewList(new("Road")));
    let s = d.when("the failure", |s| {
        s.word.1.starts_with("Couldn't make the playlist.")
    });
    assert_eq!(names(&s), ["Mine", "Other"]);
    // An answer without an id doesn't say that it was.
    let mut a = d.account.lock().unwrap();
    a.refuses.insert("playlist/create", (200, "{}".into()));
    drop(a);
    let before = s.word.0;
    d.p.ask(Ask::NewList(new("Road")));
    let s = d.when("another", |s| s.word.0 > before);
    assert_eq!(s.word.1, "Couldn't make the playlist.");
}

#[test]
fn f003_ac005_a_song_taken_out_is_gone_at_once_and_back_when_youtube_says_no() {
    let d = Desk::mine(3);
    d.go.store(false, SeqCst);
    d.p.ask(Ask::Remove(mine(), id(2)));
    d.when("gone", |s| list_songs(s) == [1, 3]);
    d.go.store(true, SeqCst);
    d.says("Removed from Mine");
    assert_eq!(d.account.lock().unwrap().songs("PLmine"), [1, 3]);
    d.refuse("browse/edit_playlist", 403);
    d.p.ask(Ask::Remove(mine(), id(1)));
    d.when("the refusal", |s| {
        s.word.1.starts_with("Couldn't remove it.")
    });
    d.when("back", |s| list_songs(s) == [1, 3]);
}

#[test]
fn f003_ac005_one_of_two_copies_is_taken_out_and_the_other_shows() {
    let d = Desk::mine(2);
    d.account.lock().unwrap().lists[0]
        .2
        .push((1, "copy".into()));
    d.p.ask(Ask::AddTo("PLmine".into(), vec![song(2)]));
    d.when(
        "both copies",
        |s| matches!(s.page(&mine()), Some(Page::Collection(c)) if c.twice),
    );
    // Where it stands isn't plain, so it can't be moved.
    d.p.ask(Ask::Reorder {
        place: mine(),
        song: id(2),
        before: None,
    });
    d.says("This playlist has a song in it twice, so it can only be rearranged on YouTube Music");
    d.p.ask(Ask::Remove(mine(), id(1)));
    d.says("Removed from Mine");
    d.when("the other copy", |s| list_songs(s) == [2, 1]);
    let left = d.account.lock().unwrap().lists[0].2.clone();
    assert_eq!(left, [(2, "s2".into()), (1, "copy".into())]);
}

#[test]
fn f003_ac005_songs_move_in_the_order_they_were_moved_and_back_when_it_fails() {
    let d = Desk::mine(4);
    let reorder = |n: usize, before: Option<usize>| Ask::Reorder {
        place: mine(),
        song: id(n),
        before: before.map(id),
    };
    d.go.store(false, SeqCst);
    d.p.ask(reorder(4, Some(1)));
    d.p.ask(reorder(1, None));
    d.p.ask(reorder(2, Some(4)));
    d.when("moved", |s| list_songs(s) == [2, 4, 3, 1]);
    d.go.store(true, SeqCst);
    d.told(3);
    d.when("the account too", |_| {
        d.account.lock().unwrap().songs("PLmine") == [2, 4, 3, 1]
    });
    d.refuse("browse/edit_playlist", 409);
    d.p.ask(reorder(1, Some(2)));
    d.when("the refusal", |s| s.word.1.starts_with("Couldn't move it."));
    d.when("back", |s| list_songs(s) == [2, 4, 3, 1]);
}

#[test]
fn f003_ac005_only_what_changed_of_a_playlists_details_is_sent() {
    let d = Desk::mine(1);
    let describe = |title: Option<&str>, privacy: Option<&str>| Ask::Describe {
        place: mine(),
        title: title.map(str::to_owned),
        about: None,
        privacy: privacy.map(str::to_owned),
    };
    // Nothing changed, and a blank name leaves the one it has.
    d.p.ask(describe(Some(" "), None));
    d.p.ask(describe(None, Some("PUBLIC")));
    d.says("Saved");
    let actions = |i: usize| d.account.lock().unwrap().bodies[i]["actions"].clone();
    assert_eq!(
        actions(0),
        json!([{"action": "ACTION_SET_PLAYLIST_PRIVACY", "playlistPrivacy": "PUBLIC"}])
    );
    d.p.ask(describe(Some("Ours"), None));
    let s = d.when("the name", |s| names(s) == ["Ours", "Other"]);
    d.when(
        "the page's",
        |s| matches!(s.page(&mine()), Some(Page::Collection(c)) if c.page.title == "Ours"),
    );
    assert_eq!(actions(1).as_array().unwrap().len(), 1);
    d.refuse("browse/edit_playlist", 0);
    d.p.ask(describe(Some("Theirs"), None));
    let s = d.when("the failure", |now| {
        now.word.0 > s.word.0 && now.word.1 != "Saved"
    });
    assert!(s.word.1.starts_with("Couldn't save."), "{}", s.word.1);
    assert_eq!(names(&s), ["Ours", "Other"]);
}

#[test]
fn f003_ac005_a_deleted_playlist_is_gone_at_once_and_an_old_list_does_not_bring_it_back() {
    let d = Desk::mine(1);
    d.go.store(false, SeqCst);
    d.p.ask(Ask::Delete(item(&d, "Mine")));
    let s = d.when("gone", |s| names(s) == ["Other"]);
    assert_eq!(s.page(&mine()), None);
    // YouTube still lists it.
    let s = d.read();
    assert_eq!(names(&s), ["Other"]);
    d.go.store(true, SeqCst);
    d.says("Deleted Mine");
    assert_eq!(d.told(1), ["playlist/delete PLmine"]);
    // One it keeps is back where it was.
    d.refuse("playlist/delete", 0);
    d.p.ask(Ask::Delete(item(&d, "Other")));
    let s = d.when("the failure", |s| {
        s.word.1.starts_with("Couldn't delete Other.")
    });
    assert_eq!(names(&s), ["Other"]);
}

#[test]
fn f003_ac005_saving_goes_to_the_account_and_a_failure_is_undone() {
    let d = Desk::mine(1);
    let theirs = BrowseItem::Playlist {
        id: "PLtheirs".into(),
        title: "Theirs".into(),
        subtitle: String::new(),
        thumbnail: None,
        is_mix: false,
        seed_video_id: None,
        params: None,
        owned: false,
    };
    // Saved on this PC before signing in, and in the account.
    d.p.ask(Ask::Delete(theirs));
    d.says("Removed from your library");
    assert_eq!(d.told(1), ["like/removelike PLtheirs"]);
    d.refuse("like/like", 0);
    d.p.ask(Ask::Save(mine(), true));
    let s = d.when("the failure", |s| {
        s.word.1.starts_with("Couldn't update your library.")
    });
    let Some(Page::Collection(c)) = s.page(&mine()) else {
        panic!()
    };
    assert_eq!(c.page.saved_to_library, Some(false));
    assert!(
        library::read(&d.db.lock().unwrap())
            .unwrap()
            .playlists
            .is_empty()
    );
}

#[test]
fn f003_ac005_what_was_asked_in_one_account_never_goes_to_another() {
    let db = Arc::new(Mutex::new(Db::open_in_memory().unwrap()));
    let (a, b) = (
        Arc::<Mutex<Account>>::default(),
        Arc::<Mutex<Account>>::default(),
    );
    let go = Arc::new(AtomicBool::new(false));
    let first = Arc::new(service(true, &a, &go));
    let second = Arc::new(service(true, &b, &go));
    let other = Arc::new(AtomicBool::new(false));
    let now = other.clone();
    let source = move || match now.load(SeqCst) {
        true => second.clone(),
        false => first.clone(),
    };
    let p = Pages::start(db.clone(), Arc::new(source), Arc::new(|| NOW as u64), || {}).unwrap();
    let d = Desk {
        p,
        db,
        account: a.clone(),
        go,
    };
    d.p.ask(like(1, true));
    d.p.ask(like(2, true));
    d.when("both", |s| s.yours.liked.len() == 2);
    // What signing out does.
    for sql in prism_core::account::ACCOUNT_SCOPED {
        d.db.lock().unwrap().conn().execute(sql, []).unwrap();
    }
    other.store(true, SeqCst);
    d.go.store(true, SeqCst);
    d.p.ask(Ask::Shown);
    d.p.ask(like(3, true));
    d.when("the other's", |s| s.yours.liked.len() == 1);
    d.when("sent", |_| !b.lock().unwrap().told.is_empty());
    let third = format!("like/like {}", id(3));
    // Once more when the first reading of the account came before it.
    assert!(b.lock().unwrap().told.iter().all(|t| *t == third));
    assert!(
        a.lock().unwrap().told.len() <= 1,
        "the one that was on its way"
    );
}

/// An album in the account, saved by the playlist `list`.
fn with_album(list: &str) -> (Desk, BrowseItem) {
    let d = Desk::new(
        true,
        Account {
            albums: vec![list.into()],
            ..Account::default()
        },
    );
    let s = d.when("the album", |s| !s.yours.albums.is_empty());
    let album = s.yours.albums[0].clone();
    (d, album)
}

#[test]
fn f003_ac005_an_album_leaves_by_the_playlist_it_was_saved_by() {
    let (d, album) = with_album("OLAKone");
    d.p.ask(Ask::Delete(album));
    d.says("Removed from your library");
    assert_eq!(d.told(1), ["like/removelike OLAKone"]);
    assert!(d.p.state().yours.albums.is_empty());
}

#[test]
fn f003_ac005_an_album_the_account_keeps_is_not_said_to_be_gone() {
    let (d, album) = with_album("OLAKone");
    // YouTube says yes, and has it all the same.
    d.account.lock().unwrap().slow_to_show = true;
    d.p.ask(Ask::Delete(album));
    let s = d.when("the failure", |s| {
        s.word.1.starts_with("Couldn't update your library.")
    });
    assert_eq!(s.yours.albums.len(), 1);
}

#[test]
fn f003_ac005_what_this_pc_saved_comes_back_when_the_account_says_no() {
    let (d, album) = with_album("OLAKone");
    let sql = "INSERT INTO saved_albums (id, title, saved_at, changed_at, deleted) VALUES (?1, 'x', 1, 1, 0)";
    let db = d.db.clone();
    db.lock()
        .unwrap()
        .conn()
        .execute(sql, [album.id()])
        .unwrap();
    d.refuse("like/removelike", 0);
    d.p.ask(Ask::Delete(album.clone()));
    d.when("the failure", |s| {
        s.word.1.starts_with("Couldn't update your library.")
    });
    let kept = "SELECT id, changed_at, deleted FROM saved_albums";
    assert_eq!(d.rows(kept), [(album.id().to_owned(), NOW, 0)]);
}

#[test]
fn f003_ac005_a_deleted_playlist_leaves_home_too() {
    let d = Desk::mine(1);
    d.p.ask(Ask::Pin(mine(), true));
    d.when("the pin", |s| !s.library.pins.is_empty());
    d.p.ask(Ask::Delete(item(&d, "Mine")));
    d.says("Deleted Mine");
    assert!(d.p.state().library.pins.is_empty());
}

#[test]
fn f003_ac005_the_state_says_which_asks_it_shows() {
    let d = Desk::mine(2);
    let first = d.p.ask(like(1, true));
    let second = d.p.ask(like(2, true));
    let s = d.when("both", |s| s.handled >= second);
    assert_eq!(second, first + 1);
    assert!(s.yours.liked.contains(&id(1)) && s.yours.liked.contains(&id(2)));
}
