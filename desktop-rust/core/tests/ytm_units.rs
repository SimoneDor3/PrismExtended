//! Plan S0.4 (D-031): the pieces of the InnerTube port one at a time, from the interface the plan names and from what
//! Android's `data/innertube/` does with the same input (`Json.kt`, `Models.kt`, `Parser.kt`, `SearchRank.count`,
//! `YouTubeMusic.SearchFilter` and the request bodies of `YouTubeMusic.kt`). Offline, no cookie, no network.
//!
//! S0.4 has no acceptance criteria of its own; each test is named `s0_4_<module>_<what>`.

use prism_core::ytm::client::{self, Locale};
use prism_core::ytm::json::{self, at, find_all, find_first, str_at};
use prism_core::ytm::model::{
    AlbumRef, ArtistRef, BrowseItem, Page, Song, Suggestions, TopPage, UploadRows,
};
use prism_core::ytm::parser;
use prism_core::ytm::req::{self, SearchFilter};
use serde_json::{Map, Value, json};
use std::collections::BTreeMap;

fn to_json<T: serde::Serialize>(v: &T) -> Value {
    serde_json::to_value(v).expect("serialises")
}

fn maps(v: &[Value]) -> Vec<&Map<String, Value>> {
    v.iter()
        .map(|x| x.as_object().expect("an object"))
        .collect()
}

const ARTIST: &str = "MUSIC_PAGE_TYPE_ARTIST";
const ALBUM: &str = "MUSIC_PAGE_TYPE_ALBUM";
const PLAYLIST: &str = "MUSIC_PAGE_TYPE_PLAYLIST";
const PODCAST: &str = "MUSIC_PAGE_TYPE_PODCAST_SHOW_DETAIL_PAGE";
const LIBRARY_ARTIST: &str = "MUSIC_PAGE_TYPE_LIBRARY_ARTIST";
const ATV: &str = "MUSIC_VIDEO_TYPE_ATV";
const OMV: &str = "MUSIC_VIDEO_TYPE_OMV";
const UPLOAD: &str = "MUSIC_VIDEO_TYPE_PRIVATELY_OWNED_TRACK";
const EPISODE: &str = "MUSIC_VIDEO_TYPE_PODCAST_EPISODE";

fn run(text: &str) -> Value {
    json!({ "text": text })
}

fn nav(id: &str, page_type: &str) -> Value {
    json!({ "browseEndpoint": { "browseId": id, "browseEndpointContextSupportedConfigs": {
        "browseEndpointContextMusicConfig": { "pageType": page_type } } } })
}

fn link(text: &str, id: &str, page_type: &str) -> Value {
    json!({ "text": text, "navigationEndpoint": nav(id, page_type) })
}

fn col(runs: Vec<Value>) -> Value {
    json!({ "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": runs } } })
}

fn watch(video_id: &str, video_type: &str) -> Value {
    json!({ "watchEndpoint": { "videoId": video_id, "watchEndpointMusicSupportedConfigs": {
        "watchEndpointMusicConfig": { "musicVideoType": video_type } } } })
}

fn overlay(video_id: &str, video_type: &str) -> Value {
    json!({ "musicItemThumbnailOverlayRenderer": { "content": { "musicPlayButtonRenderer": {
        "playNavigationEndpoint": watch(video_id, video_type) } } } })
}

fn thumbs(urls: &[&str]) -> Value {
    let list: Vec<Value> = urls.iter().map(|u| json!({ "url": u })).collect();
    json!({ "musicThumbnailRenderer": { "thumbnail": { "thumbnails": list } } })
}

fn fixed(text: &str) -> Value {
    json!([{ "musicResponsiveListItemFixedColumnRenderer": { "text": { "runs": [ { "text": text } ] } } }])
}

/// A song row as a list gives it: id in `playlistItemData`, the title, the artists and the rest in flex columns.
fn song_row(id: &str, video_type: &str, cols: Vec<Value>) -> Value {
    json!({ "playlistItemData": { "videoId": id }, "overlay": overlay(id, video_type), "flexColumns": cols })
}

fn responsive(row: &Value) -> Option<Value> {
    parser::responsive(row.as_object().unwrap()).map(|i| to_json(&i))
}

fn two_row(row: &Value) -> Option<Value> {
    parser::two_row(row.as_object().unwrap()).map(|i| to_json(&i))
}

fn card(row: &Value) -> Option<Value> {
    parser::card(row.as_object().unwrap()).map(|i| to_json(&i))
}

// ---------------------------------------------------------------- ytm::json (Json.kt)

#[test]
fn s0_4_json_at_walks_keys() {
    let v = json!({ "a": { "b": { "c": 1 } }, "list": [1, 2] });
    assert_eq!(at(Some(&v), &["a", "b", "c"]), Some(&json!(1)));
    assert_eq!(at(Some(&v), &["a", "x"]), None);
    assert_eq!(at(Some(&v), &["a", "b", "c", "d"]), None);
    assert_eq!(at(None, &["a"]), None);
    assert_eq!(at(Some(&v), &[]), Some(&v), "no keys is the value itself");
    assert_eq!(
        at(Some(&v), &["list", "0"]),
        None,
        "a key does not index an array"
    );
}

#[test]
fn s0_4_json_str_at_reads_text_numbers_and_bools() {
    let v = json!({ "s": "text", "n": 5, "t": true, "f": false, "z": null, "o": {}, "l": [], "q": "null", "e": "" });
    let s = |k: &str| str_at(Some(&v), &[k]);
    assert_eq!(s("s").as_deref(), Some("text"));
    assert_eq!(s("n").as_deref(), Some("5"));
    assert_eq!(s("t").as_deref(), Some("true"));
    assert_eq!(s("f").as_deref(), Some("false"));
    assert_eq!(s("z"), None, "JSON null gives None");
    assert_eq!(s("missing"), None);
    assert_eq!(s("o"), None);
    assert_eq!(s("l"), None);
    assert_eq!(
        s("q").as_deref(),
        Some("null"),
        "the string \"null\" is a string"
    );
    assert_eq!(s("e").as_deref(), Some(""));
    assert_eq!(str_at(None, &["s"]), None);
}

#[test]
fn s0_4_json_obj_and_arr_check_the_type() {
    let v = json!({ "o": { "k": 1 }, "l": [1, 2, 3], "s": "x" });
    assert_eq!(json::obj(Some(&v), &["o"]).map(|m| m.len()), Some(1));
    assert!(json::obj(Some(&v), &["l"]).is_none());
    assert!(json::obj(Some(&v), &["s"]).is_none());
    assert_eq!(json::arr(Some(&v), &["l"]).map(|a| a.len()), Some(3));
    assert!(json::arr(Some(&v), &["o"]).is_none());
    assert!(json::arr(None, &["l"]).is_none());
}

#[test]
fn s0_4_json_text_joins_runs_or_takes_simple_text() {
    let runs = json!({ "runs": [ { "text": "a" }, { "text": "b" }, {}, { "text": "c" } ] });
    assert_eq!(
        json::text(Some(&runs)).as_deref(),
        Some("abc"),
        "a run with no text adds nothing"
    );
    let simple = json!({ "simpleText": "plain" });
    assert_eq!(json::text(Some(&simple)).as_deref(), Some("plain"));
    let both = json!({ "simpleText": "plain", "runs": [ { "text": "x" } ] });
    assert_eq!(
        json::text(Some(&both)).as_deref(),
        Some("plain"),
        "simpleText wins"
    );
    assert_eq!(json::text(Some(&json!({}))), None);
    assert_eq!(
        json::text(Some(&json!({ "runs": [] }))).as_deref(),
        Some("")
    );
    assert_eq!(json::text(Some(&json!("text"))), None, "not an object");
    assert_eq!(json::text(Some(&json!([]))), None);
    assert_eq!(json::text(None), None);
}

#[test]
fn s0_4_json_runs_keeps_the_objects_only() {
    let v = json!({ "runs": [ { "text": "a" }, 5, "x", null, { "text": "b" } ] });
    let r = json::runs(Some(&v));
    assert_eq!(r.len(), 2);
    assert_eq!(r[0]["text"], "a");
    assert_eq!(r[1]["text"], "b");
    assert!(json::runs(Some(&json!({ "runs": "no" }))).is_empty());
    assert!(json::runs(Some(&json!({}))).is_empty());
    assert!(json::runs(None).is_empty());
}

#[test]
fn s0_4_json_best_thumbnail_is_the_last_url_of_the_first_list() {
    let v = json!({ "x": { "thumbnails": [ { "url": "small" }, { "url": "big" } ] } });
    assert_eq!(json::best_thumbnail(Some(&v)).as_deref(), Some("big"));
    assert_eq!(
        json::best_thumbnail(Some(&json!({ "thumbnails": [] }))),
        None
    );
    assert_eq!(
        json::best_thumbnail(Some(&json!({ "thumbnails": [ {} ] }))),
        None
    );
    assert_eq!(
        json::best_thumbnail(Some(&json!({ "thumbnails": "no" }))),
        None
    );
    assert_eq!(json::best_thumbnail(Some(&json!({}))), None);
    assert_eq!(json::best_thumbnail(None), None);
    // As Kotlin's findFirst: a key on the object itself comes before one deeper, even when the deeper one is earlier.
    let both = json!({ "a": { "thumbnails": [ { "url": "deep" } ] }, "thumbnails": [ { "url": "near" } ] });
    assert_eq!(json::best_thumbnail(Some(&both)).as_deref(), Some("near"));
}

#[test]
fn s0_4_json_find_first_checks_the_object_then_goes_deeper() {
    let v = json!({ "a": { "k": 1 }, "k": 2 });
    assert_eq!(find_first(&v, "k"), Some(&json!(2)));
    let w = json!({ "a": [ { "b": { "k": "deep" } } ] });
    assert_eq!(find_first(&w, "k"), Some(&json!("deep")));
    assert_eq!(find_first(&w, "none"), None);
    assert_eq!(find_first(&json!(5), "k"), None);
}

#[test]
fn s0_4_json_find_all_is_document_order_objects_only_and_not_inside_a_match() {
    // Keys are not in alphabetical order: document order is the file's.
    let v =
        json!({ "z": { "k": { "n": 1 } }, "a": { "k": { "n": 2 } }, "m": [ { "k": { "n": 3 } } ] });
    let got: Vec<i64> = find_all(&v, "k")
        .iter()
        .map(|m| m["n"].as_i64().unwrap())
        .collect();
    assert_eq!(got, [1, 2, 3]);
    // A match is not searched inside.
    let nested = json!({ "k": { "n": 1, "x": { "k": { "n": 99 } } } });
    assert_eq!(find_all(&nested, "k").len(), 1);
    // A value that is not an object is no match, and is searched.
    let list = json!({ "k": [ { "k": { "n": 4 } } ], "j": { "k": 7 } });
    let got: Vec<i64> = find_all(&list, "k")
        .iter()
        .map(|m| m["n"].as_i64().unwrap())
        .collect();
    assert_eq!(got, [4]);
    assert!(find_all(&json!(null), "k").is_empty());
}

// ---------------------------------------------------------------- ytm::model

fn a_song() -> Song {
    Song {
        id: "v1".into(),
        title: "Title".into(),
        artists: vec![
            ArtistRef {
                name: "A".into(),
                id: Some("UC1".into()),
            },
            ArtistRef {
                name: "B".into(),
                id: None,
            },
        ],
        album: Some(AlbumRef {
            title: "Alb".into(),
            id: None,
        }),
        duration_sec: 190,
        thumbnail: None,
        is_video: true,
        explicit: false,
        is_episode: false,
        podcast_id: Some("MPSP1".into()),
        is_upload: true,
        unavailable: false,
    }
}

#[test]
fn s0_4_model_song_serialises_every_field_in_snake_case() {
    assert_eq!(
        to_json(&a_song()),
        json!({ "id": "v1", "title": "Title",
            "artists": [ { "name": "A", "id": "UC1" }, { "name": "B", "id": null } ],
            "album": { "title": "Alb", "id": null }, "duration_sec": 190, "thumbnail": null,
            "is_video": true, "explicit": false, "is_episode": false, "podcast_id": "MPSP1", "is_upload": true, "unavailable": false })
    );
}

#[test]
fn s0_4_model_browse_items_carry_a_kind_tag() {
    let song = BrowseItem::Song {
        song: a_song(),
        plays: Some(7),
    };
    let v = to_json(&song);
    assert_eq!(v["kind"], "song");
    assert_eq!(v["plays"], 7);
    assert_eq!(v["song"]["id"], "v1");
    assert_eq!(
        to_json(&BrowseItem::Song {
            song: a_song(),
            plays: None
        })["plays"],
        Value::Null
    );
    assert_eq!(
        to_json(&BrowseItem::Album {
            id: "a".into(),
            title: "t".into(),
            subtitle: "s".into(),
            thumbnail: None,
            playlist_id: Some("OLAK".into())
        }),
        json!({ "kind": "album", "id": "a", "title": "t", "subtitle": "s", "thumbnail": null, "playlist_id": "OLAK" })
    );
    assert_eq!(
        to_json(&BrowseItem::Playlist {
            id: "p".into(),
            title: "t".into(),
            subtitle: "s".into(),
            thumbnail: Some("u".into()),
            is_mix: true,
            seed_video_id: Some("v".into()),
            params: None,
            owned: false,
        }),
        json!({ "kind": "playlist", "id": "p", "title": "t", "subtitle": "s", "thumbnail": "u",
            "is_mix": true, "seed_video_id": "v", "params": null, "owned": false })
    );
    assert_eq!(
        to_json(&BrowseItem::Artist {
            id: "x".into(),
            title: "t".into(),
            subtitle: "s".into(),
            thumbnail: None
        }),
        json!({ "kind": "artist", "id": "x", "title": "t", "subtitle": "s", "thumbnail": null })
    );
    assert_eq!(
        to_json(&BrowseItem::Podcast {
            id: "x".into(),
            title: "t".into(),
            subtitle: "s".into(),
            thumbnail: None
        }),
        json!({ "kind": "podcast", "id": "x", "title": "t", "subtitle": "s", "thumbnail": null })
    );
}

#[test]
fn s0_4_model_id_and_title_of_each_kind() {
    let items = [
        BrowseItem::Song {
            song: a_song(),
            plays: None,
        },
        BrowseItem::Album {
            id: "alb".into(),
            title: "T2".into(),
            subtitle: String::new(),
            thumbnail: None,
            playlist_id: None,
        },
        BrowseItem::Playlist {
            id: "pl".into(),
            title: "T3".into(),
            subtitle: String::new(),
            thumbnail: None,
            is_mix: false,
            seed_video_id: None,
            params: None,
            owned: false,
        },
        BrowseItem::Artist {
            id: "ar".into(),
            title: "T4".into(),
            subtitle: String::new(),
            thumbnail: None,
        },
        BrowseItem::Podcast {
            id: "po".into(),
            title: "T5".into(),
            subtitle: String::new(),
            thumbnail: None,
        },
    ];
    let got: Vec<(&str, &str)> = items.iter().map(|i| (i.id(), i.title())).collect();
    assert_eq!(
        got,
        [
            ("v1", "Title"),
            ("alb", "T2"),
            ("pl", "T3"),
            ("ar", "T4"),
            ("po", "T5")
        ]
    );
}

#[test]
fn s0_4_model_pages_serialise_with_null_for_none() {
    assert_eq!(
        to_json(&Page {
            items: vec![1, 2],
            next: None
        }),
        json!({ "items": [1, 2], "next": null })
    );
    assert_eq!(
        to_json(&TopPage {
            card: None,
            songs: vec![]
        }),
        json!({ "card": null, "songs": [] })
    );
    assert_eq!(
        to_json(&Suggestions {
            texts: vec!["a".into()],
            items: vec![]
        }),
        json!({ "texts": ["a"], "items": [] })
    );
    let mut entities = BTreeMap::new();
    entities.insert("v".to_string(), "e".to_string());
    assert_eq!(
        to_json(&UploadRows {
            items: vec![],
            rows: 3,
            next: Some("n".into()),
            entities
        }),
        json!({ "items": [], "rows": 3, "next": "n", "entities": { "v": "e" } })
    );
    // Debug, Clone and PartialEq are part of the interface.
    let s = a_song();
    assert_eq!(s.clone(), s);
    assert!(!format!("{s:?}").is_empty());
}

// ---------------------------------------------------------------- ytm::parser: text helpers

#[test]
fn s0_4_parser_canonical_puts_the_english_type_and_year_back() {
    let c = parser::canonical;
    assert_eq!(c("노래 • 아이유 • 2026년"), "Song • 아이유 • 2026");
    assert_eq!(
        c("canción • IU • 3:13"),
        "Song • IU • 3:13",
        "case does not matter"
    );
    assert_eq!(c("Álbum • Banda • 2024"), "Album • Banda • 2024");
    assert_eq!(
        c("Album • Música • 2024"),
        "Album • Música • 2024",
        "only the first segment is a type"
    );
    assert_eq!(c("Música"), "Song");
    assert_eq!(c("Album"), "Album");
    assert_eq!(c("Band • 2026 年"), "Band • 2026");
    assert_eq!(c("Band • 2026年"), "Band • 2026");
    assert_eq!(c("2026년"), "2026");
    assert_eq!(c(""), "");
    assert_eq!(c("Single • Band • 2021"), "Single • Band • 2021");
}

#[test]
fn s0_4_parser_parse_plays() {
    let p = parser::parse_plays;
    assert_eq!(p("54M plays"), Some(54_000_000));
    assert_eq!(p("54m PLAYS"), Some(54_000_000));
    assert_eq!(p("1.5K plays"), Some(1_500));
    assert_eq!(p("2B plays"), Some(2_000_000_000));
    assert_eq!(p("1,234 plays"), Some(1_234));
    assert_eq!(p("1 play"), Some(1));
    assert_eq!(p("  12 plays "), Some(12));
    assert_eq!(p("plays"), None);
    assert_eq!(p("54M views"), None);
    assert_eq!(p("1.2.3 plays"), None);
    assert_eq!(p(""), None);
}

#[test]
fn s0_4_parser_count_reads_the_first_number_and_its_size_word() {
    let c = parser::count;
    assert_eq!(c("189M plays"), 189_000_000);
    assert_eq!(c("189 M reproducciones"), 189_000_000);
    assert_eq!(c("79 Mio. Wiedergaben"), 79_000_000);
    assert_eq!(c("65 Mio. Zuschauer/Monat"), 65_000_000);
    assert_eq!(c("7963만회 재생"), 79_630_000);
    assert_eq!(c("조회수 28만회"), 280_000);
    assert_eq!(
        c("443.157 Aufrufe"),
        443_157,
        "a dot before three digits is a thousands mark"
    );
    assert_eq!(
        c("72,5 jt audiens bulanan"),
        72_500_000,
        "a comma before one digit is a decimal"
    );
    assert_eq!(c("1.5K"), 1_500);
    assert_eq!(c("1,234"), 1_234);
    assert_eq!(c("2 mil"), 2_000, "mil is checked before mi");
    assert_eq!(c("52M views"), 52_000_000);
    assert_eq!(c("no number"), 0);
    assert_eq!(c(""), 0);
}

#[test]
fn s0_4_parser_parse_duration() {
    let d = parser::parse_duration;
    assert_eq!(d(Some("3:10")), 190);
    assert_eq!(d(Some("0:00")), 0);
    assert_eq!(d(Some("1:02:03")), 3723);
    assert_eq!(d(Some("2 hr 54 min")), 10_440);
    assert_eq!(d(Some("47 min")), 2_820);
    assert_eq!(d(Some("1 hr")), 3_600);
    assert_eq!(d(Some("35 sec")), 35);
    assert_eq!(d(Some("10")), 10);
    assert_eq!(d(Some("")), 0);
    assert_eq!(d(Some("   ")), 0);
    assert_eq!(d(Some("abc")), 0);
    assert_eq!(d(None), 0);
}

#[test]
fn s0_4_parser_is_video_type() {
    assert!(!parser::is_video_type(None));
    assert!(!parser::is_video_type(Some(ATV)));
    assert!(!parser::is_video_type(Some(UPLOAD)), "an upload is a song");
    assert!(parser::is_video_type(Some(OMV)));
    assert!(parser::is_video_type(Some(EPISODE)));
    assert!(parser::is_video_type(Some("")));
}

#[test]
fn s0_4_parser_artists_from_runs() {
    let runs = [
        link("A", "UC1", ARTIST),
        run(" & "),
        link("B", "UC2", "MUSIC_PAGE_TYPE_USER_CHANNEL"),
        link("Alb", "MPREb_1", ALBUM),
    ];
    let got = parser::artists_from_runs(&maps(&runs));
    assert_eq!(
        got,
        [
            ArtistRef {
                name: "A".into(),
                id: Some("UC1".into())
            },
            ArtistRef {
                name: "B".into(),
                id: Some("UC2".into())
            }
        ]
    );
    // Unlinked: the type label, the length and the views are skipped; names split on ", " and " & ".
    let plain = [
        run("Song"),
        run(" • "),
        run("First & Second, Third"),
        run(" • "),
        run("3:10"),
    ];
    let got = parser::artists_from_runs(&maps(&plain));
    let names: Vec<&str> = got.iter().map(|a| a.name.as_str()).collect();
    assert_eq!(names, ["First", "Second", "Third"]);
    assert!(got.iter().all(|a| a.id.is_none()));
    let spanish = [
        run("Canción"),
        run(" • "),
        run("IU"),
        run(" • "),
        run("3:13"),
    ];
    assert_eq!(
        parser::artists_from_runs(&maps(&spanish)),
        [ArtistRef {
            name: "IU".into(),
            id: None
        }]
    );
    let video = [
        run("Jack Johnson"),
        run(" • "),
        run("120M views"),
        run(" • "),
        run("3:08"),
    ];
    assert_eq!(
        parser::artists_from_runs(&maps(&video)),
        [ArtistRef {
            name: "Jack Johnson".into(),
            id: None
        }]
    );
    assert!(parser::artists_from_runs(&[]).is_empty());
}

#[test]
fn s0_4_parser_album_from_runs() {
    let runs = [
        link("Artist", "UC1", ARTIST),
        run(" • "),
        link("Alb", "MPREb_1", ALBUM),
    ];
    assert_eq!(
        parser::album_from_runs(&maps(&runs)),
        Some(AlbumRef {
            title: "Alb".into(),
            id: Some("MPREb_1".into())
        })
    );
    assert_eq!(parser::album_from_runs(&maps(&runs[..1])), None);
    assert_eq!(parser::album_from_runs(&[]), None);
}

// ---------------------------------------------------------------- ytm::parser: rows

#[test]
fn s0_4_parser_responsive_reads_a_song_row() {
    let mut row = song_row(
        "v1",
        ATV,
        vec![
            col(vec![run("Title")]),
            col(vec![link("Artist", "UCa", ARTIST)]),
            col(vec![link("Album", "MPREb_x", ALBUM)]),
            col(vec![run("189M plays")]),
        ],
    );
    row["thumbnail"] = thumbs(&["small", "big"]);
    row["fixedColumns"] = fixed("3:10");
    row["badges"] =
        json!([{ "musicInlineBadgeRenderer": { "icon": { "iconType": "MUSIC_EXPLICIT_BADGE" } } }]);
    assert_eq!(
        responsive(&row).unwrap(),
        json!({ "kind": "song", "plays": 189_000_000, "song": {
            "id": "v1", "title": "Title", "artists": [ { "name": "Artist", "id": "UCa" } ],
            "album": { "title": "Album", "id": "MPREb_x" }, "duration_sec": 190, "thumbnail": "big",
            "is_video": false, "explicit": true, "is_episode": false, "podcast_id": null, "is_upload": false, "unavailable": false } })
    );
}

#[test]
fn s0_4_parser_responsive_video_takes_its_views_from_the_subtitle() {
    let row = song_row(
        "v2",
        OMV,
        vec![
            col(vec![run("Concert")]),
            col(vec![
                run("Jack Johnson"),
                run(" • "),
                run("120M views"),
                run(" • "),
                run("3:08"),
            ]),
        ],
    );
    let got = responsive(&row).unwrap();
    assert_eq!(got["plays"], 120_000_000);
    assert_eq!(got["song"]["is_video"], true);
    assert_eq!(
        got["song"]["duration_sec"], 188,
        "no fixed column: the last run that looks like a length"
    );
    assert_eq!(
        got["song"]["artists"],
        json!([ { "name": "Jack Johnson", "id": null } ])
    );
}

#[test]
fn s0_4_parser_responsive_song_with_no_play_count_says_none() {
    let row = song_row(
        "v3",
        ATV,
        vec![
            col(vec![run("T")]),
            col(vec![run("Someone")]),
            col(vec![run("no number here")]),
        ],
    );
    assert_eq!(responsive(&row).unwrap()["plays"], Value::Null);
}

#[test]
fn s0_4_parser_responsive_an_upload_is_a_song_and_an_upload() {
    let row = song_row(
        "u1",
        UPLOAD,
        vec![col(vec![run("Mine")]), col(vec![run("Me")])],
    );
    let song = responsive(&row).unwrap()["song"].clone();
    assert_eq!(song["is_upload"], true);
    assert_eq!(song["is_video"], false);
}

#[test]
fn s0_4_parser_responsive_an_episode_names_its_show() {
    let row = song_row(
        "e1",
        EPISODE,
        vec![
            col(vec![run("Episode")]),
            col(vec![
                run("Sep 30"),
                run(" • "),
                link("The Show", "MPSPshow", PODCAST),
            ]),
        ],
    );
    let song = responsive(&row).unwrap()["song"].clone();
    assert_eq!(song["is_episode"], true);
    assert_eq!(song["podcast_id"], "MPSPshow");
    assert_eq!(
        song["artists"],
        json!([ { "name": "The Show", "id": null } ])
    );
    assert_eq!(song["duration_sec"], 0);
}

#[test]
fn s0_4_parser_responsive_an_episode_with_no_show_is_a_song_s_video() {
    // #383: YouTube files some songs as episodes; with no show linked it is the video of a song.
    let row = song_row(
        "e2",
        EPISODE,
        vec![col(vec![run("A Song")]), col(vec![run("Some Singer")])],
    );
    let song = responsive(&row).unwrap()["song"].clone();
    assert_eq!(song["is_episode"], false);
    assert_eq!(song["is_video"], true);
    assert_eq!(
        song["artists"],
        json!([ { "name": "Some Singer", "id": null } ])
    );
}

fn browse_row(title: &str, subtitle: Vec<Value>, id: &str, page_type: &str) -> Value {
    json!({ "flexColumns": [ col(vec![run(title)]), col(subtitle) ], "navigationEndpoint": nav(id, page_type) })
}

#[test]
fn s0_4_parser_responsive_reads_the_browse_kinds() {
    let sub = || {
        vec![
            run("앨범"),
            run(" • "),
            run("Band"),
            run(" • "),
            run("2026년"),
        ]
    };
    let album = responsive(&browse_row("Alb", sub(), "MPREb_1", ALBUM)).unwrap();
    assert_eq!(
        album,
        json!({ "kind": "album", "id": "MPREb_1", "title": "Alb", "subtitle": "Album • Band • 2026", "thumbnail": null, "playlist_id": null })
    );
    let artist = responsive(&browse_row("Art", vec![run("Artist")], "UC1", ARTIST)).unwrap();
    assert_eq!(
        (artist["kind"].as_str(), artist["id"].as_str()),
        (Some("artist"), Some("UC1"))
    );
    let channel = responsive(&browse_row(
        "Ch",
        vec![run("x")],
        "UC2",
        "MUSIC_PAGE_TYPE_USER_CHANNEL",
    ))
    .unwrap();
    assert_eq!(channel["kind"], "artist");
    let lib = responsive(&browse_row(
        "Lib",
        vec![run("12 songs")],
        "MPLAUC3",
        LIBRARY_ARTIST,
    ))
    .unwrap();
    assert_eq!(
        (lib["kind"].as_str(), lib["id"].as_str()),
        (Some("artist"), Some("UC3"))
    );
    let pl = responsive(&browse_row("Pl", vec![run("Playlist")], "VLPL4", PLAYLIST)).unwrap();
    assert_eq!(
        (pl["kind"].as_str(), pl["id"].as_str()),
        (Some("playlist"), Some("PL4"))
    );
    assert_eq!(pl["is_mix"], false);
    let show = responsive(&browse_row("Show", vec![run("Host")], "MPSP5", PODCAST)).unwrap();
    assert_eq!(
        (show["kind"].as_str(), show["id"].as_str()),
        (Some("podcast"), Some("MPSP5"))
    );
}

#[test]
fn s0_4_parser_responsive_gives_none_for_what_it_cannot_read() {
    assert_eq!(responsive(&json!({})), None, "no flexColumns");
    assert_eq!(responsive(&json!({ "flexColumns": [] })), None, "no title");
    assert_eq!(responsive(&json!({ "flexColumns": "no" })), None);
    assert_eq!(
        responsive(
            &json!({ "flexColumns": [ col(vec![run("   ")]) ], "navigationEndpoint": nav("UC1", ARTIST) })
        ),
        None,
        "a blank title"
    );
    assert_eq!(
        responsive(&json!({ "flexColumns": [ col(vec![run("T")]) ] })),
        None,
        "no video and no page"
    );
    assert_eq!(
        responsive(&browse_row(
            "T",
            vec![],
            "X1",
            "MUSIC_PAGE_TYPE_SOMETHING_NEW"
        )),
        None,
        "a page type it does not know"
    );
}

#[test]
fn s0_4_parser_two_row_reads_the_browse_kinds() {
    let base = |nav: Value| json!({ "title": { "runs": [ run("Title") ] }, "subtitle": { "runs": [ run("Playlist"), run(" • Me") ] }, "navigationEndpoint": nav });
    let pl = two_row(&base(nav("VLPLroad", PLAYLIST))).unwrap();
    assert_eq!(
        pl,
        json!({ "kind": "playlist", "id": "PLroad", "title": "Title", "subtitle": "Playlist • Me", "thumbnail": null,
            "is_mix": false, "seed_video_id": null, "params": null, "owned": false })
    );
    // No page type: a VL, RD or PL browse id is a playlist (only a leading VL is dropped); anything else is nothing.
    for (id, want) in [
        ("VLabc", Some("abc")),
        ("RDabc", Some("RDabc")),
        ("PLabc", Some("PLabc")),
        ("UCabc", None),
    ] {
        let got = two_row(&base(json!({ "browseEndpoint": { "browseId": id } })));
        assert_eq!(got.as_ref().and_then(|v| v["id"].as_str()), want, "{id}");
    }
    let mut album = base(nav("MPREb_1", ALBUM));
    album["thumbnailOverlay"] = json!({ "musicItemThumbnailOverlayRenderer": { "content": { "musicPlayButtonRenderer": {
        "playNavigationEndpoint": { "watchPlaylistEndpoint": { "playlistId": "OLAKx" } } } } } });
    album["thumbnailRenderer"] = thumbs(&["s", "b"]);
    let album = two_row(&album).unwrap();
    assert_eq!(
        (
            album["kind"].as_str(),
            album["playlist_id"].as_str(),
            album["thumbnail"].as_str()
        ),
        (Some("album"), Some("OLAKx"), Some("b"))
    );
    assert_eq!(
        two_row(&base(nav("MPLAUC9", LIBRARY_ARTIST))).unwrap()["id"],
        "UC9"
    );
    assert_eq!(
        two_row(&base(nav("UC8", ARTIST))).unwrap()["kind"],
        "artist"
    );
    assert_eq!(
        two_row(&base(nav("MPSP7", PODCAST))).unwrap()["kind"],
        "podcast"
    );
    assert_eq!(
        two_row(&json!({ "subtitle": { "runs": [] }, "navigationEndpoint": nav("UC8", ARTIST) })),
        None,
        "no title"
    );
}

#[test]
fn s0_4_parser_two_row_stations_and_mixes() {
    let base = |sub: &str, nav: Value| json!({ "title": { "runs": [ run("Mix") ] }, "subtitle": { "runs": [ run(sub) ] }, "navigationEndpoint": nav });
    let station = two_row(&base(
        "Station • Some Band",
        json!({ "watchEndpoint": { "playlistId": "RDEM1", "params": "wAEB" } }),
    ))
    .unwrap();
    assert_eq!(
        station,
        json!({ "kind": "playlist", "id": "RDEM1", "title": "Mix", "subtitle": "Station • Some Band", "thumbnail": null,
            "is_mix": true, "seed_video_id": null, "params": "wAEB", "owned": false })
    );
    let seeded = two_row(&base(
        "Station",
        json!({ "watchEndpoint": { "videoId": "seed", "playlistId": "RDEM2" } }),
    ))
    .unwrap();
    assert_eq!(seeded["is_mix"], true);
    assert_eq!(seeded["seed_video_id"], "seed");
    assert_eq!(seeded["id"], "RDEM2");
    let radio_card = two_row(&base(
        "Mix",
        json!({ "watchEndpoint": { "videoId": "v9", "playlistId": "PLwhatever" } }),
    ))
    .unwrap();
    assert_eq!(
        radio_card["kind"], "playlist",
        "a card that says Mix is a station"
    );
    let wp = two_row(&base(
        "Mix",
        json!({ "watchPlaylistEndpoint": { "playlistId": "RDx", "params": "q" } }),
    ))
    .unwrap();
    assert_eq!(wp["is_mix"], true);
    assert_eq!(wp["params"], "q");
    assert_eq!(wp["seed_video_id"], Value::Null);
}

#[test]
fn s0_4_parser_two_row_a_song_card_with_its_own_radio_is_a_song() {
    let row = json!({ "title": { "runs": [ run("A Song") ] },
        "subtitle": { "runs": [ run("Song"), run(" • "), run("Someone") ] },
        "navigationEndpoint": { "watchEndpoint": { "videoId": "v1", "playlistId": "RDAMVMv1" } } });
    let got = two_row(&row).unwrap();
    assert_eq!(got["kind"], "song");
    assert_eq!(got["song"]["id"], "v1");
    assert_eq!(
        got["song"]["artists"],
        json!([ { "name": "Someone", "id": null } ])
    );
    // A card that says it is a song is one, whatever radio it starts.
    let odd = json!({ "title": { "runs": [ run("A Song") ] },
        "subtitle": { "runs": [ run("Song"), run(" • "), run("Artist") ] },
        "navigationEndpoint": { "watchEndpoint": { "videoId": "v2", "playlistId": "RDEMother" } } });
    assert_eq!(two_row(&odd).unwrap()["kind"], "song");
}

#[test]
fn s0_4_parser_card_reads_an_artist_a_song_and_a_video() {
    let artist = json!({ "title": { "runs": [ link("Top Artist", "UC1", ARTIST) ] },
        "subtitle": { "runs": [ run("Artist"), run(" • "), run("65M monthly audience") ] },
        "thumbnail": thumbs(&["s", "b"]) });
    assert_eq!(
        card(&artist).unwrap(),
        json!({ "kind": "artist", "id": "UC1", "title": "Top Artist", "subtitle": "Artist • 65M monthly audience", "thumbnail": "b" })
    );
    let song = json!({ "title": { "runs": [ { "text": "Card Song", "navigationEndpoint": watch("v1", ATV) } ] },
        "subtitle": { "runs": [ run("Song"), run(" • "), link("Artist", "UCa", ARTIST), run(" • "), link("Album", "MPREb_1", ALBUM), run(" • "), run("3:10") ] } });
    assert_eq!(
        card(&song).unwrap(),
        json!({ "kind": "song", "plays": null, "song": {
            "id": "v1", "title": "Card Song", "artists": [ { "name": "Artist", "id": "UCa" } ],
            "album": { "title": "Album", "id": "MPREb_1" }, "duration_sec": 190, "thumbnail": null,
            "is_video": false, "explicit": false, "is_episode": false, "podcast_id": null, "is_upload": false, "unavailable": false } })
    );
    let video = json!({ "title": { "runs": [ { "text": "A Video", "navigationEndpoint": watch("v2", OMV) } ] },
        "subtitle": { "runs": [ run("Video"), run(" • "), run("Black Gryph0n & Baasik"), run(" • "), run("52M views"), run(" • "), run("2:44") ] } });
    let got = card(&video).unwrap();
    assert_eq!(got["plays"], 52_000_000);
    assert_eq!(got["song"]["is_video"], true);
    assert_eq!(got["song"]["duration_sec"], 164);
    assert_eq!(
        got["song"]["artists"],
        json!([ { "name": "Black Gryph0n", "id": null }, { "name": "Baasik", "id": null } ])
    );
}

#[test]
fn s0_4_parser_card_gives_none_for_an_episode_a_missing_title_or_an_unknown_page() {
    let episode = json!({ "title": { "runs": [ { "text": "Ep", "navigationEndpoint": watch("e1", EPISODE) } ] }, "subtitle": { "runs": [] } });
    assert_eq!(card(&episode), None);
    assert_eq!(card(&json!({ "subtitle": { "runs": [] } })), None);
    let unknown = json!({ "title": { "runs": [ link("T", "X1", "MUSIC_PAGE_TYPE_SOMETHING_NEW") ] }, "subtitle": { "runs": [] } });
    assert_eq!(card(&unknown), None);
    let pl = json!({ "title": { "runs": [ link("Pl", "VLPLx", PLAYLIST) ] }, "subtitle": { "runs": [ run("Playlist") ] } });
    assert_eq!(card(&pl).unwrap()["id"], "PLx");
}

#[test]
fn s0_4_parser_continuation_token() {
    let c = |v: Value| parser::continuation(Some(&v));
    assert_eq!(
        c(json!({ "a": { "nextContinuationData": { "continuation": "A" } } })).as_deref(),
        Some("A")
    );
    assert_eq!(
        c(json!({ "nextRadioContinuationData": { "continuation": "R" } })).as_deref(),
        Some("R")
    );
    assert_eq!(
        c(json!({ "x": [ { "continuationCommand": { "token": "C" } } ] })).as_deref(),
        Some("C")
    );
    // By key, not by position: nextContinuationData first, then nextRadioContinuationData, then continuationCommand.
    let all = json!({ "continuationCommand": { "token": "C" }, "nextRadioContinuationData": { "continuation": "R" }, "nextContinuationData": { "continuation": "A" } });
    assert_eq!(c(all).as_deref(), Some("A"));
    let two = json!({ "continuationCommand": { "token": "C" }, "nextRadioContinuationData": { "continuation": "R" } });
    assert_eq!(c(two).as_deref(), Some("R"));
    assert_eq!(c(json!({ "nothing": 1 })), None);
    assert_eq!(parser::continuation(None), None);
}

#[test]
fn s0_4_parser_upload_song_rows_counts_rows_and_keeps_entity_ids() {
    let song = |id: &str, title: &str, entity: Option<&str>| {
        let mut items = vec![
            json!({ "menuServiceItemRenderer": { "serviceEndpoint": { "queueAddEndpoint": { "queueTarget": { "videoId": id } } } } }),
        ];
        if let Some(e) = entity {
            items.push(json!({ "menuNavigationItemRenderer": { "navigationEndpoint": { "confirmDialogEndpoint": { "content": {
                "musicDeletePrivatelyOwnedEntityCommand": { "entityId": e } } } } } }));
        }
        json!({ "musicResponsiveListItemRenderer": {
            "flexColumns": [ col(vec![run(title)]), col(vec![run("Someone")]) ],
            "fixedColumns": fixed("4:28"), "menu": { "menuRenderer": { "items": items } } } })
    };
    let root = json!({ "contents": [
        { "musicResponsiveListItemRenderer": { "flexColumns": [ col(vec![run("Shuffle all")]) ] } },
        song("u1", "One", Some("ENT1")),
        song("u1", "One again", None),
        song("u2", "Two", None),
        { "continuations": [ { "nextContinuationData": { "continuation": "NEXT" } } ] } ] });
    let rows = parser::upload_song_rows(&root);
    assert_eq!(rows.rows, 4, "every row the answer had, readable or not");
    assert_eq!(
        rows.items.iter().map(|s| s.id.as_str()).collect::<Vec<_>>(),
        ["u1", "u2"],
        "distinct by id, the first kept"
    );
    assert_eq!(rows.items[0].title, "One");
    assert!(rows.items.iter().all(|s| s.is_upload));
    assert_eq!(rows.next.as_deref(), Some("NEXT"));
    assert_eq!(rows.entities.get("u1").map(String::as_str), Some("ENT1"));
    assert_eq!(rows.entities.len(), 1);
}

// ---------------------------------------------------------------- ytm::req (the request bodies of YouTubeMusic.kt)

fn body_text(r: &req::Request) -> String {
    serde_json::to_string(&r.body).unwrap()
}

#[test]
fn s0_4_req_endpoint_strings_live_in_req() {
    assert_eq!(req::BROWSE, "browse");
    assert_eq!(req::SEARCH, "search");
    assert_eq!(req::SUGGESTIONS, "music/get_search_suggestions");
    assert_eq!(req::NEXT, "next");
}

#[test]
fn s0_4_req_browse() {
    let r = req::browse("FEmusic_home", None);
    assert_eq!(r.endpoint, req::BROWSE);
    assert_eq!(body_text(&r), r#"{"browseId":"FEmusic_home"}"#);
    assert_eq!(r.query, "");
    let r = req::browse("B", Some("P"));
    assert_eq!(body_text(&r), r#"{"browseId":"B","params":"P"}"#);
}

#[test]
fn s0_4_req_continuation() {
    for endpoint in [req::BROWSE, req::SEARCH] {
        let r = req::continuation(endpoint, "T0K");
        assert_eq!(r.endpoint, endpoint);
        assert_eq!(body_text(&r), r#"{"continuation":"T0K"}"#);
        assert_eq!(r.query, "&ctoken=T0K&continuation=T0K&type=next");
    }
}

#[test]
fn s0_4_req_search_filters_send_android_s_params() {
    let table = [
        (SearchFilter::Top, None),
        (SearchFilter::Songs, Some("EgWKAQIIAWoMEA4QChADEAQQCRAF")),
        (SearchFilter::Videos, Some("EgWKAQIQAWoMEA4QChADEAQQCRAF")),
        (SearchFilter::Albums, Some("EgWKAQIYAWoMEA4QChADEAQQCRAF")),
        (SearchFilter::Artists, Some("EgWKAQIgAWoMEA4QChADEAQQCRAF")),
        (
            SearchFilter::FeaturedPlaylists,
            Some("EgeKAQQoADgBagwQDhAKEAMQBBAJEAU="),
        ),
        (
            SearchFilter::Playlists,
            Some("EgeKAQQoAEABagwQDhAKEAMQBBAJEAU="),
        ),
        (SearchFilter::Podcasts, Some("EgWKAQJQAWoMEA4QChADEAQQCRAF")),
        (SearchFilter::Episodes, Some("EgWKAQJIAWoMEA4QChADEAQQCRAF")),
    ];
    for (filter, params) in table {
        assert_eq!(filter.params(), params, "{filter:?}");
        let r = req::search("a query", filter);
        assert_eq!(r.endpoint, req::SEARCH);
        assert_eq!(r.query, "");
        let want = match params {
            Some(p) => format!(r#"{{"query":"a query","params":"{p}"}}"#),
            None => r#"{"query":"a query"}"#.to_string(),
        };
        assert_eq!(body_text(&r), want, "{filter:?}");
    }
    let copy = SearchFilter::Top;
    let again = copy;
    assert_eq!(copy, again);
}

#[test]
fn s0_4_req_search_keeps_the_query_text_as_given() {
    for q in [
        "",
        "日本語 🎵",
        "a\"b\\c",
        "'; DROP TABLE x; --",
        "  spaced  ",
    ] {
        assert_eq!(req::search(q, SearchFilter::Top).body["query"], q);
        assert_eq!(req::suggestions(q).body["input"], q);
    }
}

#[test]
fn s0_4_req_suggestions() {
    let r = req::suggestions("test query");
    assert_eq!(r.endpoint, req::SUGGESTIONS);
    assert_eq!(body_text(&r), r#"{"input":"test query"}"#);
    assert_eq!(r.query, "");
}

#[test]
fn s0_4_req_next_keeps_the_body_key_order() {
    let tail = r#""isAudioOnly":true,"enablePersistentPlaylistPanel":true,"tunerSettingValue":"AUTOMIX_SETTING_NORMAL""#;
    let r = req::next(Some("v"), Some("RDAMVMv"), None, None);
    assert_eq!((r.endpoint, r.query.as_str()), (req::NEXT, ""));
    assert_eq!(
        body_text(&r),
        format!(r#"{{"videoId":"v","playlistId":"RDAMVMv",{tail}}}"#)
    );
    assert_eq!(
        body_text(&req::next(Some("v"), None, None, None)),
        format!(r#"{{"videoId":"v",{tail}}}"#)
    );
    assert_eq!(
        body_text(&req::next(None, Some("PL"), Some("P"), None)),
        format!(r#"{{"playlistId":"PL","params":"P",{tail}}}"#)
    );
    assert_eq!(
        body_text(&req::next(Some("v"), Some("PL"), Some("P"), Some("C"))),
        format!(r#"{{"videoId":"v","playlistId":"PL","params":"P","continuation":"C",{tail}}}"#)
    );
    assert_eq!(
        body_text(&req::next(None, None, None, None)),
        format!("{{{tail}}}")
    );
}

// ---------------------------------------------------------------- ytm::client (pure parts)

#[test]
fn s0_4_client_authorization_is_sapisidhash() {
    let h = |cookie: &str| client::authorization(cookie, 1_700_000_000);
    let want = Some("SAPISIDHASH 1700000000_2f3ec011e870f3fbd0238c090c2062c208cead32".to_string());
    assert_eq!(h("SAPISID=abc"), want);
    assert_eq!(
        h("__Secure-3PAPISID=abc; other=1"),
        want,
        "the 3P cookie is the fallback"
    );
    assert_eq!(
        h("__Secure-3PAPISID=zzz; SAPISID=abc"),
        want,
        "SAPISID comes first"
    );
    assert_eq!(
        h("x=1;  SAPISID=abc  "),
        want,
        "names and values are trimmed"
    );
    assert_eq!(h("x=1; y=2"), None);
    assert_eq!(h(""), None);
    assert_eq!(h("XSAPISID=abc"), None, "the name must match whole");
    let later = client::authorization("SAPISID=abc", 5).unwrap();
    assert!(later.starts_with("SAPISIDHASH 5_"), "{later}");
    assert_ne!(Some(later), want);
}

#[test]
fn s0_4_client_locale_validates_as_android_does() {
    let l = |hl: &str, gl: &str| {
        let l = Locale::new(hl, gl);
        (l.hl, l.gl)
    };
    let pair = |a: &str, b: &str| (a.to_string(), b.to_string());
    assert_eq!(l("en", "US"), pair("en", "US"));
    assert_eq!(l("pt", "BR"), pair("pt", "BR"));
    assert_eq!(
        l("fil", "PH"),
        pair("fil", "PH"),
        "a three-letter language is valid"
    );
    assert_eq!(l("EN", "us"), pair("en", "US"), "case is fixed");
    assert_eq!(
        l("es", "419"),
        pair("es", "US"),
        "a region that is not a country gives US"
    );
    assert_eq!(l("", ""), pair("en", "US"));
    assert_eq!(l("english", "USA"), pair("en", "US"));
    assert_eq!(l("e1", "U1"), pair("en", "US"));
}

/// As `hiRes` gives them on Android.
#[test]
fn f005_ac002_a_cover_is_asked_for_at_its_size() {
    use prism_core::ytm::model::hi_res;
    let google = "https://lh3.googleusercontent.com/abc-d";
    for old in ["", "=w60-h60-l90-rj", "=s576", "=w1200-h1200"] {
        let want = format!("{google}=w226-h226-l90-rj");
        assert_eq!(hi_res(&format!("{google}{old}"), 226), want, "{old}");
    }
    let odd = "https://lh3.googleusercontent.com/a=b/c";
    assert_eq!(hi_res(odd, 96), format!("{odd}=w96-h96-l90-rj"));
    assert_eq!(
        hi_res("https://i.ytimg.com/vi/dQw4w9WgXcQ/sddefault.jpg?sqp=x", 96),
        "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg"
    );
    assert_eq!(
        hi_res("https://example.org/a.jpg", 96),
        "https://example.org/a.jpg"
    );
}

/// Android's own answers (`CoverParityTest.kt`).
#[test]
fn f005_ac002_cover_addresses_are_androids() {
    let cases: Vec<serde_json::Value> =
        serde_json::from_str(include_str!("fixtures/parity/player/hi_res.json")).unwrap();
    assert!(!cases.is_empty());
    for c in cases {
        let url = c["url"].as_str().unwrap();
        let size = c["size"].as_u64().unwrap() as u32;
        let got = prism_core::ytm::model::hi_res(url, size);
        assert_eq!(
            Some(got.as_str()),
            c["expected"].as_str(),
            "{url} at {size}"
        );
    }
}
