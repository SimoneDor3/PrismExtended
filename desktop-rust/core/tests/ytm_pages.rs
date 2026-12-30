//! Plan S2.8a, groundwork for F-004 AC-002: the album, playlist and artist pages (`ytm::music`), against a local server
//! that gives the answers of `fixtures/parity/ytm/pages.json`. `InnerTubeParityTest.kt` has Android's own code read the
//! same answers and writes `pages.expected.json`.

use prism_core::ytm::YtError;
use prism_core::ytm::client::{InnerTube, Locale};
use prism_core::ytm::model::BrowseItem;
use prism_core::ytm::music::Music;
use prism_core::ytm::search_rank::Taste;
use prism_core::ytm::{parser, req::SearchFilter};
use serde_json::{Value, json};
use ytm_server::{Seen, music};

mod ytm_server;

fn input() -> Value {
    serde_json::from_str(include_str!("fixtures/parity/ytm/pages.json")).unwrap()
}

fn expected() -> Value {
    serde_json::from_str(include_str!("fixtures/parity/ytm/pages.expected.json")).unwrap()
}

/// Gives each page its answer, and a 404 to one it doesn't have.
fn youtube(signed_in: bool) -> (Music, Seen) {
    let input = input();
    music(signed_in, move |a| match input["answers"].get(&a.text) {
        Some(page) => (200, page.to_string()),
        None => (404, "{}".into()),
    })
}

/// Every page of `kind` that Android read, as the port reads it.
async fn check(kind: &str, read: impl AsyncFn(&Music, &str) -> Value) {
    let expected = expected();
    for (who, signed_in) in [("signed_in", true), ("signed_out", false)] {
        let (m, _) = youtube(signed_in);
        let pages = expected["pages"][who][kind].as_object().unwrap();
        assert!(!pages.is_empty());
        for (id, want) in pages {
            assert_eq!(&read(&m, id).await, want, "{kind} {id}, {who}");
        }
    }
}

#[tokio::test]
async fn f004_ac002_parity_album_pages() {
    check("album", async |m, id| json!(m.album(id).await.unwrap())).await;
}

#[tokio::test]
async fn f004_ac002_parity_playlist_pages() {
    check("playlist", async |m, id| {
        json!(m.playlist(id).await.unwrap())
    })
    .await;
    check("playlist_page", async |m, token| {
        json!(m.playlist_page(token).await.unwrap())
    })
    .await;
}

#[tokio::test]
async fn f004_ac002_parity_whole_playlists_and_whether_they_are_whole() {
    check("playlist_all", async |m, id| {
        json!(m.playlist_all(id, 2000).await.unwrap())
    })
    .await;
}

#[tokio::test]
async fn f004_ac002_a_playlist_stops_at_the_limit_and_says_it_is_not_whole() {
    let (m, seen) = youtube(true);
    let (page, whole) = m.playlist_all("PLsaved", 2).await.unwrap();
    assert_eq!((page.songs.len(), whole), (2, false));
    assert_eq!(seen.lock().unwrap().len(), 1);
}

#[tokio::test]
async fn f004_ac002_parity_artist_pages() {
    check("artist", async |m, id| json!(m.artist(id).await.unwrap())).await;
}

#[test]
fn f004_ac002_parity_shelves() {
    let input = input();
    let pages = input["shelves"].as_array().unwrap();
    let got: Vec<_> = pages.iter().map(parser::shelves).collect();
    assert_eq!(json!(got), expected()["shelves"]);
}

#[test]
fn f004_ac002_parity_episodes() {
    let input = input();
    let rows = input["episodes"].as_array().unwrap().iter();
    let got: Vec<_> = rows
        .map(|r| {
            parser::episode(
                r["musicMultiRowListItemRenderer"]
                    .as_object()
                    .expect("a row"),
            )
        })
        .collect();
    assert_eq!(json!(got), expected()["episodes"]);
}

/// Android shows a mix that didn't load as an empty one. Here the page must be able to say so (F-004 AC-004).
#[tokio::test]
async fn f004_ac004_a_page_that_does_not_load_is_an_error() {
    let (m, _) = youtube(false);
    let is_404 = |e: YtError| matches!(e, YtError::Http { status: 404, .. });
    assert!(is_404(m.album("MPREnone").await.unwrap_err()));
    assert!(is_404(m.artist("UCnone").await.unwrap_err()));
    for id in ["PLnone", "RDnone"] {
        assert!(is_404(m.playlist(id).await.unwrap_err()), "{id}");
    }
    assert!(is_404(m.playlist_page("GONE").await.unwrap_err()));
}

/// A mix whose songs are asked for once more, and refused.
#[tokio::test]
async fn f004_ac004_a_mix_whose_songs_do_not_come_is_an_error() {
    let (m, _) = music(false, |a| match (a.endpoint.as_str(), a.text.as_str()) {
        ("next", "RDmix") => {
            let bare =
                json!({"continuations": [{"reloadContinuationData": {"continuation": "RELOAD"}}]});
            (200, bare.to_string())
        }
        ("next", _) => (500, "{}".into()),
        _ => (200, "{}".into()),
    });
    let e = m.playlist("RDmix").await.unwrap_err();
    assert!(matches!(e, YtError::Http { status: 500, .. }), "{e}");
}

/// Android says nothing of these: its queue's page has no token left.
#[tokio::test]
async fn f004_ac002_a_radio_and_a_queue_cut_short_are_not_whole() {
    let (m, _) = youtube(true);
    for id in ["RDTMAKtest", "TLGGtest"] {
        let (page, whole) = m.playlist_all(id, 2000).await.unwrap();
        assert_eq!((page.songs.len(), whole), (2, false), "{id}");
    }
}

#[tokio::test]
async fn f004_ac002_an_artist_named_without_a_link_is_found_by_name() {
    let artists = |a: &ytm_server::Asked| {
        let row = |name: &str, id: &str| {
            json!({"musicResponsiveListItemRenderer": {
                "flexColumns": [{"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": name}]}}}],
                "navigationEndpoint": {"browseEndpoint": {"browseId": id, "browseEndpointContextSupportedConfigs":
                    {"browseEndpointContextMusicConfig": {"pageType": "MUSIC_PAGE_TYPE_ARTIST"}}}}}})
        };
        assert!(a.is(SearchFilter::Artists));
        let rows =
            json!({"contents": [row("Charly", "UCother"), row("CHARLY GARCIA", "UCcharly")]});
        (200, rows.to_string())
    };
    let (m, seen) = music(false, artists);
    let id = m.artist_id_by_name("Charly García").await.unwrap();
    assert_eq!(id.as_deref(), Some("UCcharly"));
    assert_eq!(m.artist_id_by_name("Sting").await.unwrap(), None);
    assert_eq!(m.artist_id_by_name(" ").await.unwrap(), None);
    assert_eq!(seen.lock().unwrap().len(), 2);
}

/// "After Hours", a title track whose album YouTube's album search left out (`SearchRankTest.kt`). `kind`: what the
/// album's page says it is; `None`, that the page doesn't load.
async fn after_hours(kind: Option<&'static str>) -> (Vec<String>, String) {
    let (m, _) = music(false, move |a| {
        if a.is(SearchFilter::Songs) {
            let album = json!({"browseEndpoint": {"browseId": "MPREb_ah", "browseEndpointContextSupportedConfigs":
                {"browseEndpointContextMusicConfig": {"pageType": "MUSIC_PAGE_TYPE_ALBUM"}}}});
            let col = |runs: Value| json!({"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": runs}}});
            let row = |id: &str, title: &str| {
                json!({"musicResponsiveListItemRenderer": {
                    "flexColumns": [
                        col(json!([{"text": title}])),
                        col(json!([{"text": "The Weeknd"}, {"text": " • "}, {"text": "After Hours", "navigationEndpoint": album}])),
                    ],
                    "playlistItemData": {"videoId": id}}})
            };
            let rows =
                json!({"contents": [row("ah", "After Hours"), row("bl", "Blinding Lights")]});
            return (200, rows.to_string());
        }
        match (a.text.as_str(), kind) {
            ("MPREb_ah", Some(kind)) => {
                let page = json!({"musicResponsiveHeaderRenderer": {
                    "title": {"runs": [{"text": "After Hours"}]}, "subtitle": {"runs": [{"text": kind}]}}});
                (200, page.to_string())
            }
            ("MPREb_ah", None) => (500, "{}".into()),
            _ => (200, "{}".into()),
        }
    });
    let r = m
        .search_top("after hours", &Taste::default())
        .await
        .unwrap();
    let top = r.top.unwrap();
    let mut ids = vec![top.id().to_owned()];
    ids.extend(
        r.sections[0]
            .1
            .iter()
            .map(|i: &BrowseItem| i.id().to_owned()),
    );
    (ids, top.subtitle().into_owned())
}

#[tokio::test]
async fn f004_ac001_a_title_track_on_top_gives_way_to_its_album() {
    let (ids, subtitle) = after_hours(Some("Album • 2020")).await;
    assert_eq!(ids, ["MPREb_ah", "ah", "bl"]);
    assert_eq!(subtitle, "Album • The Weeknd • 2020");
    // Not to a single, nor to a page that doesn't load.
    for kind in [Some("Single • 2020"), None] {
        assert_eq!(after_hours(kind).await.0, ["ah", "bl"]);
    }
}

/// `cargo test -p prism_core --test ytm_pages -- --ignored --nocapture`
#[tokio::test]
#[ignore = "goes to YouTube; run by hand"]
async fn the_real_pages() {
    let m = Music::new(InnerTube::new(None, Locale::new("en", "US")));
    let taste = Taste::default();
    let top = m
        .search_top("after hours the weeknd", &taste)
        .await
        .unwrap();
    let rows = top.sections.iter().flat_map(|(_, items)| items);
    let items: Vec<&BrowseItem> = top.top.iter().chain(rows).collect();
    let first = |of: fn(&BrowseItem) -> bool| items.iter().find(|i| of(i)).unwrap().id();

    let album = m
        .album(first(|i| matches!(i, BrowseItem::Album { .. })))
        .await
        .unwrap();
    println!(
        "{} | {} | {} | {} songs, {} with plays, {} other versions",
        album.title,
        album.subtitle,
        album.second_subtitle,
        album.songs.len(),
        album.track_plays.len(),
        album.other_versions.len()
    );
    assert!(!album.songs.is_empty() && album.playlist_id.is_some());

    let artist = album.artists[0].id.as_deref().unwrap();
    let artist = m.artist(artist).await.unwrap();
    let shelves = artist.shelves.iter().map(|s| (&s.title, s.items.len()));
    println!(
        "{} | {:?} | {:?}",
        artist.name,
        artist.subscribers,
        shelves.collect::<Vec<_>>()
    );
    assert!(!artist.shelves.is_empty() && artist.radio_playlist_id.is_some());

    let id = first(|i| matches!(i, BrowseItem::Playlist { .. }));
    let (playlist, whole) = m.playlist_all(id, 300).await.unwrap();
    println!(
        "{} | {} | {} songs, whole: {whole}",
        playlist.title,
        playlist.second_subtitle,
        playlist.songs.len()
    );
    assert!(!playlist.songs.is_empty());
}
