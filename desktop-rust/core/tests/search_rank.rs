//! Plan S2.7a, groundwork for F-004 AC-001: the search ranking gives what Android's `SearchRank.kt` gives. `InnerTubeParityTest.kt`
//! runs Android's own code on made-up results and writes `fixtures/parity/ytm/search_rank.json`.

use prism_core::ytm::model::{ArtistRef, BrowseItem, Song};
use prism_core::ytm::parser::count;
use prism_core::ytm::req::SearchFilter;
use prism_core::ytm::search_rank::{
    KnownArtist, Section, Taste, TopSearch, matches, norm, predict, rank, score,
};
use serde_json::{Value, json};
use std::collections::HashMap;
use std::sync::LazyLock;

static ANDROID: LazyLock<Value> = LazyLock::new(|| {
    serde_json::from_str(include_str!("fixtures/parity/ytm/search_rank.json")).unwrap()
});

fn list(v: &Value) -> &Vec<Value> {
    v.as_array().expect("a list")
}

fn text(v: &Value) -> &str {
    v.as_str().expect("a text")
}

fn place(v: &Value) -> usize {
    v.as_u64().expect("a place") as usize
}

fn items() -> Vec<BrowseItem> {
    serde_json::from_value(ANDROID["items"].clone()).unwrap()
}

fn tastes() -> Vec<Taste> {
    let artist = |a: &Value| KnownArtist {
        id: a[0].as_str().map(String::from),
        name: text(&a[1]).into(),
        thumbnail: None,
        familiarity: a[2].as_f64().unwrap(),
    };
    let taste = |t: &Value| {
        let songs: HashMap<String, f64> = serde_json::from_value(t["songs"].clone()).unwrap();
        Taste::new(list(&t["artists"]).iter().map(artist).collect(), songs)
    };
    list(&ANDROID["tastes"]).iter().map(taste).collect()
}

const KINDS: [(&str, SearchFilter); 5] = [
    ("SONGS", SearchFilter::Songs),
    ("VIDEOS", SearchFilter::Videos),
    ("ALBUMS", SearchFilter::Albums),
    ("PLAYLISTS", SearchFilter::Playlists),
    ("ARTISTS", SearchFilter::Artists),
];

/// A ranking by its ids, as the fixture has it.
fn ids(r: &TopSearch) -> Value {
    let name = |f: &SearchFilter| KINDS.iter().find(|(_, k)| k == f).unwrap().0;
    let ids = |l: &[BrowseItem]| l.iter().map(|i| i.id().to_owned()).collect::<Vec<_>>();
    let sections = r.sections.iter().map(|(f, l)| json!([name(f), ids(l)]));
    json!({ "top": r.top.as_ref().map(BrowseItem::id), "sections": sections.collect::<Vec<_>>() })
}

#[test]
fn f004_ac001_parity_names_are_read_as_android_reads_them() {
    for case in list(&ANDROID["norm"]) {
        assert_eq!(norm(text(&case[0])), text(&case[1]), "{case}");
    }
}

#[test]
fn f004_ac001_parity_counts_in_any_language() {
    for case in list(&ANDROID["count"]) {
        assert_eq!(Some(count(text(&case[0]))), case[1].as_u64(), "{case}");
    }
}

#[test]
fn f004_ac001_parity_how_well_a_title_matches() {
    let cases = list(&ANDROID["match"]);
    assert!(cases.len() > 1_000);
    for case in cases {
        let got = matches(text(&case[0]), text(&case[1]), text(&case[2]));
        assert_eq!(Some(got), case[3].as_f64(), "{case}");
    }
}

#[test]
fn f004_ac001_parity_scores() {
    let (items, tastes) = (items(), tastes());
    for case in list(&ANDROID["score"]) {
        let (item, taste) = (&items[place(&case[1])], &tastes[place(&case[3])]);
        let got = score(text(&case[0]), item, place(&case[2]), taste);
        let want = case[4].as_f64().unwrap();
        assert!((got - want).abs() < 1e-12, "{case}: {got}");
    }
}

#[test]
fn f004_ac001_parity_completions_from_the_listeners_own_world() {
    let tastes = tastes();
    let recents: Vec<String> = serde_json::from_value(ANDROID["recents"].clone()).unwrap();
    for case in list(&ANDROID["predict"]) {
        let taste = &tastes[place(&case[1])];
        let got = predict(text(&case[0]), taste, &recents, place(&case[2]));
        assert_eq!(json!(got), case[3], "{case}");
    }
}

#[test]
fn f004_ac001_parity_rankings() {
    let (items, tastes) = (items(), tastes());
    let year = ANDROID["year"].as_u64().unwrap() as u32;
    let of = |places: &Value| -> Vec<BrowseItem> {
        let places = list(places).iter();
        places.map(|i| items[place(i)].clone()).collect()
    };
    let cases = list(&ANDROID["rank"]);
    assert!(cases.len() >= 600);
    for case in cases {
        let row = |r: &Value| -> Section {
            let kind = KINDS.iter().find(|(n, _)| *n == text(&r[0])).unwrap().1;
            (kind, of(&r[1]))
        };
        let got = rank(
            text(&case["query"]),
            list(&case["rows"]).iter().map(row).collect(),
            &tastes[place(&case["taste"])],
            case["card"].as_u64().map(|i| items[i as usize].clone()),
            of(&case["page"]),
            year,
        );
        let want = json!({ "top": case["top"], "sections": case["sections"] });
        assert_eq!(ids(&got), want, "{case}");
    }
}

// ---------------------------------------------------------------- `SearchRankTest.kt`'s cases, by hand

fn song(id: &str, title: &str, artist: &str, video: bool) -> BrowseItem {
    let mut song = Song::new(id.into(), title.into());
    song.artists = vec![ArtistRef {
        name: artist.into(),
        id: None,
    }];
    song.is_video = video;
    BrowseItem::Song { song, plays: None }
}

fn album(id: &str, title: &str, subtitle: &str) -> BrowseItem {
    BrowseItem::Album {
        id: id.into(),
        title: title.into(),
        subtitle: subtitle.into(),
        thumbnail: None,
        playlist_id: None,
    }
}

fn artist(id: &str, title: &str, subtitle: &str) -> BrowseItem {
    BrowseItem::Artist {
        id: id.into(),
        title: title.into(),
        subtitle: subtitle.into(),
        thumbnail: None,
    }
}

fn top(query: &str, rows: Vec<Section>, taste: &Taste, card: Option<BrowseItem>) -> String {
    let ranked = rank(query, rows, taste, card, Vec::new(), 2026);
    ranked.top.expect("a top result").id().to_owned()
}

fn a_day() -> Vec<Section> {
    vec![
        (
            SearchFilter::Songs,
            vec![song("vid1", "A Day", "Someone Else", false)],
        ),
        (
            SearchFilter::Albums,
            vec![album("MPREb_ep", "A Day", "EP • Polar Colors • 2021")],
        ),
        (
            SearchFilter::Artists,
            vec![artist(
                "UCadtr",
                "A Day to Remember",
                "Artist • 2.1M monthly audience",
            )],
        ),
    ]
}

fn fan() -> Taste {
    let adtr = KnownArtist {
        id: Some("UCadtr".into()),
        name: "A Day to Remember".into(),
        thumbnail: None,
        familiarity: 0.6,
    };
    Taste::new(vec![adtr], HashMap::new())
}

#[test]
fn f004_ac001_an_artist_the_listener_plays_comes_first() {
    assert_eq!(top("A Day", a_day(), &Taste::default(), None), "MPREb_ep");
    assert_eq!(top("A Day", a_day(), &fan(), None), "UCadtr");
    // Also when YouTube's artist search left them out.
    let mut rows = a_day();
    rows.pop();
    assert_eq!(top("a day", rows, &fan(), None), "UCadtr");
}

#[test]
fn f004_ac001_a_knock_off_card_does_not_win() {
    let flip = song(
        "flip",
        "Blinding Lights (Reggae Flip)",
        "FlipVersion",
        false,
    );
    let real = song("real", "Blinding Lights", "The Weeknd", false);
    let rows = vec![(SearchFilter::Songs, vec![flip.clone(), real])];
    let got = top("blinding lights", rows, &Taste::default(), Some(flip));
    assert_eq!(got, "real");
}

#[test]
fn f004_ac001_a_video_card_gives_way_to_its_song() {
    let video = song("vid", "HUMBLE.", "Kendrick Lamar", true);
    let track = song("trk", "HUMBLE.", "Kendrick Lamar", false);
    let rows = vec![
        (SearchFilter::Songs, vec![track]),
        (SearchFilter::Videos, vec![video.clone()]),
    ];
    let got = top("humble kendrick", rows, &Taste::default(), Some(video));
    assert_eq!(got, "trk");
}

#[test]
fn f004_ac001_nothing_found_ranks_as_nothing() {
    let empty = rank("x", Vec::new(), &Taste::default(), None, Vec::new(), 2026);
    assert_eq!(empty, TopSearch::default());
}

/// `StudioTrackI320Test.kt`'s cases, and names that are only symbols.
#[test]
fn f004_ac001_a_video_card_finds_its_song_by_the_featured_artist() {
    let by = |song_title: &str, song_artist: &str, video_title: &str, video_artist: &str| {
        let video = song("video", video_title, video_artist, true);
        let rows = vec![
            (
                SearchFilter::Songs,
                vec![song("song", song_title, song_artist, false)],
            ),
            (SearchFilter::Videos, vec![video.clone()]),
        ];
        top("zzz", rows, &Taste::default(), Some(video))
    };
    let (soco, soco_video) = (
        "Soco (feat. Wizkid, Ceeza Milli, Spotless & Terri)",
        "Soco (feat. Wizkid, Ceeza Milli & Terri)",
    );
    assert_eq!(by(soco, "Starboy", soco_video, "Wizkid"), "song");
    let (road, road_video) = (
        "Old Town Road (Remix) (feat. Billy Ray Cyrus)",
        "Old Town Road (Official Movie) ft. Billy Ray Cyrus",
    );
    assert_eq!(by(road, "Lil Nas X", road_video, "Lil Nas X"), "song");
    let other = "Soco (feat. Someone Else)";
    assert_eq!(by(other, "Other Artist", soco_video, "Wizkid"), "video");
    assert_eq!(by("Stay", "???", "Stay", "!!!"), "video");
}
