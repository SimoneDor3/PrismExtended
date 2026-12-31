//! Plan S2.11, F-008 AC-003: which plays this PC keeps, as Android's `HistoryRules.kt` and `Exclusions.kt` have it.

use prism_core::db::Db;
use prism_core::my_library::{keep as set, read};
use prism_core::player::queue::{Kind, Source};
use prism_core::plays::keep;
use prism_core::sync::merge::Typed;
use prism_core::ytm::model::{ArtistRef, Song};
use serde_json::Value;

const NOW: i64 = 1_790_000_000_000;
const A: &str = "aaaaaaaaaaa";

fn db() -> Db {
    Db::open_in_memory().unwrap()
}

fn song(id: &str, by: &str) -> Song {
    Song {
        artists: vec![ArtistRef {
            name: by.into(),
            id: Some(format!("UC{by}")),
        }],
        ..Song::new(id.into(), "One".into())
    }
}

fn from(kind: Kind, origin: Option<&str>) -> Source {
    Source {
        kind,
        title: "A list".into(),
        origin: origin.map(String::from),
    }
}

fn play(db: &mut Db, song: &Song, ms: i64, at: i64) -> bool {
    keep(db, song, &from(Kind::Album, None), ms, at).unwrap()
}

#[test]
fn f008_ac003_ten_seconds_make_a_play_unless_the_listener_picked_another_time() {
    let mut db = db();
    let one = song(A, "Air");
    assert!(!play(&mut db, &one, 9_999, NOW));
    assert!(play(&mut db, &one, 10_000, NOW));
    set(&db, "settings", "play_count_seconds", &Typed::Int(30), 1).unwrap();
    assert!(!play(&mut db, &one, 29_999, NOW + 1));
    set(&db, "settings", "play_count_seconds", &Typed::Int(0), 2).unwrap();
    assert!(play(&mut db, &one, 1, NOW + 2));
    assert!(!play(&mut db, &one, 0, NOW + 3));
}

#[test]
fn f008_ac003_nothing_is_kept_while_history_is_paused_nor_of_episodes() {
    let mut db = db();
    let until = Typed::Long(NOW + 60_000);
    set(&db, "settings", "history_paused_until", &until, 1).unwrap();
    assert!(!play(&mut db, &song(A, "Air"), 60_000, NOW));
    assert!(play(&mut db, &song(A, "Air"), 60_000, NOW + 60_000));
    let episode = Song {
        is_episode: true,
        ..song(A, "Air")
    };
    assert!(!play(&mut db, &episode, 60_000, NOW + 70_000));
}

#[test]
fn f008_ac003_a_play_shows_in_history_and_is_stamped_for_a_sync() {
    let mut db = db();
    assert!(play(&mut db, &song(A, "Air"), 61_500, NOW));
    assert!(play(&mut db, &song("bbbbbbbbbbb", "Air"), 20_000, NOW + 5));
    let yours = read(&db, None, false, NOW + 10).unwrap();
    let shown: Vec<_> = yours.plays.iter().map(|(d, s)| (&**d, &*s.id)).collect();
    assert_eq!(shown, [("Today", "bbbbbbbbbbb"), ("Today", A)]);
    let row: (i64, i64, String, bool, i64) = db
        .conn()
        .query_row(
            "SELECT played_at, played_ms, source, excluded, changed_at FROM plays WHERE song_id = ?1",
            [A],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)),
        )
        .unwrap();
    assert_eq!(row, (NOW, 61_500, "album".into(), false, NOW));
}

#[test]
fn f008_ac003_what_is_left_out_of_the_taste_is_kept_but_marked() {
    let mut db = db();
    let list = |id: &str, name: &str| Typed::Str(format!(r#"[{{"id":"{id}","name":"{name}"}}]"#));
    set(&db, "exclusions", "artists", &list("UCx", "air"), 1).unwrap();
    set(&db, "exclusions", "playlists", &list("PLkids", "Kids"), 1).unwrap();
    set(&db, "exclusions", "songs", &list("sssssssssss", "S"), 1).unwrap();
    let mut marked = |song: Song, origin: Option<&str>, at: i64| -> bool {
        assert!(keep(&mut db, &song, &from(Kind::Playlist, origin), 20_000, at).unwrap());
        let sql = "SELECT excluded FROM plays WHERE played_at = ?1";
        db.conn().query_row(sql, [at], |r| r.get(0)).unwrap()
    };
    assert!(marked(song(A, "Air"), None, 1));
    assert!(marked(song(A, "Moby"), Some("VLPLkids"), 2));
    assert!(marked(song("sssssssssss", "Moby"), None, 3));
    assert!(!marked(song(A, "Moby"), Some("PLother"), 4));
}

#[test]
fn f008_ac003_parity_which_plays_are_kept_and_which_say_nothing_of_the_taste() {
    let of: Value = serde_json::from_str(include_str!("fixtures/parity/plays.json")).unwrap();
    let now = of["now"].as_i64().unwrap();
    for case in of["rules"].as_array().unwrap() {
        let mut db = db();
        let seconds = Typed::Int(case["seconds"].as_i64().unwrap() as i32);
        let until = Typed::Long(case["paused_until"].as_i64().unwrap());
        set(&db, "settings", "play_count_seconds", &seconds, 1).unwrap();
        set(&db, "settings", "history_paused_until", &until, 1).unwrap();
        let song = Song {
            is_episode: case["episode"].as_bool().unwrap(),
            ..song(A, "Air")
        };
        let kept = play(&mut db, &song, case["ms"].as_i64().unwrap(), now);
        assert_eq!(kept, case["kept"].as_bool().unwrap(), "{case}");
    }
    let mut db = db();
    for (key, list) in of["left_out"].as_object().unwrap() {
        let list = Typed::Str(list.as_str().unwrap().into());
        set(&db, "exclusions", key, &list, 1).unwrap();
    }
    for (at, case) in (1..).zip(of["taste"].as_array().unwrap()) {
        let mut played = song(case["id"].as_str().unwrap(), "");
        let text = |v: &Value| v.as_str().map(String::from);
        let artists = case["artists"].as_array().unwrap().iter();
        played.artists = artists
            .map(|a| ArtistRef {
                name: text(&a["name"]).unwrap(),
                id: text(&a["id"]),
            })
            .collect();
        let from = from(Kind::Playlist, case["origin"].as_str());
        assert!(keep(&mut db, &played, &from, 20_000, at).unwrap());
        let sql = "SELECT excluded FROM plays WHERE played_at = ?1";
        let marked: bool = db.conn().query_row(sql, [at], |r| r.get(0)).unwrap();
        assert_eq!(marked, case["excluded"].as_bool().unwrap(), "{case}");
    }
}
