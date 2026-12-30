//! Plan S2.10a, groundwork for F-003 AC-005: the changes to the account's library (`ytm::music`). The requests, the
//! answers to a playlist's edit and an owned playlist are Android's (`InnerTubeParityTest.s210aWritesTheWrites`); the
//! rest runs against a local server with made-up answers, much of it Android's `PlaylistEditsTest.kt`. Nothing here
//! reaches YouTube.

use prism_core::ytm::YtError;
use prism_core::ytm::music::{Music, PlaylistAdd};
use prism_core::ytm::playlist_edits::{self, Outcome};
use prism_core::ytm::req::{self, Request};
use serde_json::{Value, json};
use std::path::Path;
use ytm_server::{Asked, Seen, music};

mod ytm_server;

const A: &str = "songsong-_1";
const B: &str = "songsong002";

fn writes() -> Value {
    let dir = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/parity/ytm");
    serde_json::from_str(&std::fs::read_to_string(dir.join("writes.json")).unwrap()).unwrap()
}

fn list(ids: &[&str]) -> Vec<String> {
    ids.iter().map(|id| id.to_string()).collect()
}

/// `n` video ids, "song0000000" and on.
fn many(n: usize) -> Vec<String> {
    (0..n).map(|i| format!("song{i:07}")).collect()
}

fn builder(name: &str) -> Request {
    match name {
        "like" => req::like(A, true),
        "unlike" => req::like(A, false),
        "dislike" => req::dislike(A, true),
        "undislike" => req::dislike(A, false),
        "add" => req::add_songs("VLPLmine", &list(&[A, B])),
        "create" => {
            let ids = list(&[A, "local:1", B, A, "tooshort"]);
            req::create_playlist("Mine \"é\"", &ids, "About it", "UNLISTED")
        }
        "create_empty" => req::create_playlist("Mine", &[], "", "PRIVATE"),
        "edit" => req::edit_playlist("VLPLmine", Some("New"), Some(""), Some("PUBLIC")),
        "edit_title" => req::edit_playlist("PLmine", Some("New"), None, None),
        "remove" => req::remove_from_playlist("VLPLmine", &[(A, Some("SLOT1"))]),
        "remove_by_video" => req::remove_from_playlist("PLmine", &[(A, None)]),
        "remove_all" => {
            req::remove_from_playlist("VLPLmine", &[(A, Some("SLOT1")), (B, Some("SLOT2"))])
        }
        "move" => req::move_item("VLPLmine", "SLOT1", Some("SLOT2")),
        "move_to_end" => req::move_item("PLmine", "SLOT1", None),
        "delete" => req::delete_playlist("VLPLmine"),
        "save" => req::set_saved("VLPLtheirs", true),
        "unsave" => req::set_saved("PLtheirs", false),
        "subscribe" => req::subscribe("UCartist", true),
        "unsubscribe" => req::subscribe("UCartist", false),
        other => panic!("writes.json has a name the test does not know: {other}"),
    }
}

#[test]
fn f003_ac005_parity_every_write_equals_its_builder() {
    let writes = writes();
    let requests = writes["requests"].as_array().unwrap();
    assert_eq!(requests.len(), 19);
    for e in requests {
        let name = e["name"].as_str().unwrap();
        let built = builder(name);
        assert_eq!(built.endpoint, e["endpoint"].as_str().unwrap(), "{name}");
        assert_eq!(built.body, e["body"], "{name}");
        assert_eq!(built.query, "", "{name}");
    }
}

#[test]
fn f003_ac005_parity_what_an_answer_to_an_edit_says() {
    let writes = writes();
    let answers = writes["answers"].as_array().unwrap();
    assert!(!answers.is_empty());
    for e in answers {
        let asked = e["asked"].as_u64().unwrap() as usize;
        let read = match playlist_edits::read(&e["answer"], asked) {
            Outcome::Done(added) => json!({ "done": added }),
            Outcome::Refused(why) => json!({ "refused": why }),
            Outcome::Unclear => json!("unclear"),
        };
        assert_eq!(read, e["read"], "{}", e["answer"]);
    }
}

#[tokio::test]
async fn f003_ac005_parity_an_owned_playlist_gives_each_copy_its_own_slot() {
    let writes = writes();
    let expected = writes["owned_read"].clone();
    let (m, _) = music(true, move |a| (200, writes["owned"][&a.text].to_string()));
    let read = m.owned_playlist("PLtwice").await.unwrap();
    assert_eq!(serde_json::to_value(read).unwrap(), expected);
}

// ---------------------------------------------------------------- a playlist that answers

fn added(ids: &[&str]) -> (u16, String) {
    let results = ids
        .iter()
        .map(|id| json!({ "playlistEditVideoAddedResultData": { "videoId": id } }));
    let results: Vec<Value> = results.collect();
    let answer = json!({ "status": "STATUS_SUCCEEDED", "playlistEditResults": results });
    (200, answer.to_string())
}

fn refused(status: u16) -> (u16, String) {
    let message = "Request contains an invalid argument.";
    let error = json!({ "error": { "code": status, "message": message } });
    (status, error.to_string())
}

fn silent() -> (u16, String) {
    (200, r#"{"responseContext":{}}"#.into())
}

type Answer = (u16, String);

/// The playlist's page: its songs, each with its slot, and the token of the next page.
fn page(rows: &[(&str, &str)], next: Option<&str>) -> (u16, String) {
    let rows = rows.iter().map(|(id, slot)| {
        json!({ "musicResponsiveListItemRenderer": {
            "playlistItemData": { "videoId": id, "playlistSetVideoId": slot },
            "flexColumns": [{ "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "A song" }] } } }],
        } })
    });
    let mut shelf = json!({ "contents": rows.collect::<Vec<_>>() });
    if let Some(t) = next {
        shelf["continuations"] = json!([{ "nextContinuationData": { "continuation": t } }]);
    }
    let owned = json!({ "musicEditablePlaylistDetailHeaderRenderer": {} });
    // A further page says its token elsewhere.
    let further = json!({ "continuations": shelf["continuations"] });
    let page = json!({
        "header": owned,
        "contents": { "musicPlaylistShelfRenderer": shelf },
        "continuationContents": { "musicPlaylistShelfContinuation": further },
    });
    (200, page.to_string())
}

/// The video ids that an edit adds.
fn adds(a: &Asked) -> Vec<&str> {
    let actions = a.body["actions"].as_array().unwrap().iter();
    actions
        .map(|x| x["addedVideoId"].as_str().unwrap())
        .collect()
}

fn is_edit(a: &Asked) -> bool {
    a.endpoint == "browse/edit_playlist"
}

/// The bodies of the edits, without the client's context.
fn edits(seen: &Seen) -> Vec<Value> {
    let seen = seen.lock().unwrap();
    let bodies = seen.iter().filter(|a| is_edit(a)).map(|a| {
        let mut body = a.body.clone();
        body.as_object_mut().unwrap().remove("context");
        body
    });
    bodies.collect()
}

async fn add(m: &Music, ids: &[String]) -> Result<PlaylistAdd, YtError> {
    m.add_to_playlist("PLmine", ids).await
}

#[tokio::test]
async fn f003_ac005_songs_go_in_50_at_a_time_each_once_and_only_youtubes() {
    let (m, seen) = music(true, |a| added(&adds(a)));
    let mut ids = many(120);
    ids.extend(list(&["song0000000", "local:12", "local:12", "episode"]));
    let done = add(&m, &ids).await.unwrap();
    // The two that aren't videos didn't go in; the song given twice is one.
    assert_eq!((done.added, done.already_there, done.refused), (120, 0, 2));
    assert_eq!(done.unsure, [""; 0]);
    let seen = seen.lock().unwrap();
    let sizes: Vec<usize> = seen.iter().map(|a| adds(a).len()).collect();
    assert_eq!(sizes, [50, 50, 20]);
    assert!(seen.iter().all(|a| a.account));
}

#[tokio::test]
async fn f003_ac005_a_batch_turned_down_goes_song_by_song_in_order() {
    let (m, seen) = music(true, |a| {
        let ids = adds(a);
        match ids.contains(&"song0000001") {
            true => refused(400),
            false => added(&ids.into_iter().filter(|i| *i != B).collect::<Vec<_>>()),
        }
    });
    let mut ids = many(3);
    ids.push(B.into());
    let done = add(&m, &ids).await.unwrap();
    assert_eq!((done.added, done.already_there, done.refused), (2, 1, 1));
    // YouTube said no to it: not worth another try.
    assert_eq!(done.unsure, [""; 0]);
    let mut order: Vec<String> = seen
        .lock()
        .unwrap()
        .iter()
        .map(|a| adds(a)[0].into())
        .collect();
    // A refused request goes once more without what can trip it (`InnerTube.kt`).
    order.dedup();
    assert_eq!(order, ids);
}

#[tokio::test]
async fn f003_ac005_a_connection_dropped_midway_keeps_what_went_in() {
    for (status, answer) in [(0, String::new()), refused(429), refused(503)] {
        let (m, _) = music(true, move |a| match adds(a)[0] {
            "song0000050" => (status, answer.clone()),
            _ => added(&adds(a)),
        });
        let ids = many(120);
        let done = add(&m, &ids).await.unwrap();
        assert_eq!((done.added, done.refused), (70, 50), "{status}");
        assert_eq!(done.unsure, ids[50..100], "{status}");
    }
}

#[tokio::test]
async fn f003_ac005_an_answer_that_does_not_say_is_checked_against_the_playlist() {
    for answer in [silent(), (200, "not JSON".into())] {
        let (m, _) = music(true, move |a| match is_edit(a) {
            true => answer.clone(),
            false => page(&[(A, "S1")], None),
        });
        let done = add(&m, &list(&[A, B])).await.unwrap();
        assert_eq!((done.added, done.refused), (1, 1));
        assert_eq!(done.unsure, [""; 0]);
        // Nothing of it got there: an error, not "Added".
        let e = add(&m, &list(&[B])).await.unwrap_err();
        assert!(matches!(e, YtError::Refused(None)), "{e}");
    }
}

#[tokio::test]
async fn f003_ac005_a_playlist_that_cannot_be_read_leaves_the_songs_unsure() {
    // Not there, not the account's, a page that fails, pages that go round, and an empty page before the end.
    let answers: [fn(&Asked) -> Answer; 5] = [
        |_| refused(404),
        |_| (200, "{}".into()),
        |a| match a.text.as_str() {
            "MORE" => (0, String::new()),
            _ => page(&[(A, "S1")], Some("MORE")),
        },
        |_| page(&[(A, "S1")], Some("MORE")),
        |_| page(&[], Some("MORE")),
    ];
    for (i, answer) in answers.into_iter().enumerate() {
        let (m, _) = music(true, move |a| match a.endpoint.as_str() {
            "browse/edit_playlist" if adds(a)[0] == "song0000000" => added(&adds(a)),
            "browse/edit_playlist" => silent(),
            _ => answer(a),
        });
        let mut ids = many(50);
        ids.push(A.into());
        let done = add(&m, &ids).await.unwrap();
        assert_eq!((done.added, done.refused), (50, 1), "{i}");
        assert_eq!(done.unsure, [A], "{i}");
        assert!(add(&m, &list(&[A])).await.is_err(), "{i}");
    }
}

#[tokio::test]
async fn f003_ac005_nothing_added_is_an_error_that_says_why() {
    let no = json!({ "status": "STATUS_FAILED", "x": { "notificationActionRenderer": {
        "responseText": { "simpleText": "This playlist can't be changed" } } } });
    let (m, seen) = music(true, move |_| (200, no.to_string()));
    let e = add(&m, &list(&[A])).await.unwrap_err();
    assert!(
        matches!(&e, YtError::Refused(Some(why)) if why == "This playlist can't be changed"),
        "{e}"
    );
    // The same refusal of any other change to a playlist is not "done" either.
    let e = m.edit_playlist("PLmine", Some("New"), None, None).await;
    assert!(matches!(e, Err(YtError::Refused(Some(_)))));
    // Nothing that YouTube has: nothing is asked.
    let before = seen.lock().unwrap().len();
    let e = add(&m, &list(&["local:1"])).await.unwrap_err();
    assert!(matches!(e, YtError::Refused(None)), "{e}");
    assert_eq!(seen.lock().unwrap().len(), before);
}

/// Every write once.
async fn every_write(m: &Music) -> Vec<Result<(), YtError>> {
    let ids = list(&[A]);
    let items = [(A.to_owned(), "S1".to_owned())];
    vec![
        m.like(A, true).await,
        m.dislike(A, true).await,
        add(m, &ids).await.map(drop),
        m.remove_from_playlist("PLmine", A, Some("S1")).await,
        m.remove_from_playlist("PLmine", A, None).await,
        m.remove_all_from_playlist("PLmine", &items).await,
        m.move_playlist_item("PLmine", "S1", None).await,
        m.create_playlist("New", &ids, "", "PRIVATE")
            .await
            .map(drop),
        m.edit_playlist("PLmine", Some("New"), None, None).await,
        m.delete_playlist("PLmine").await,
        m.set_saved("PLtheirs", true).await,
        m.set_saved("MPREalbum", true).await,
        m.subscribe("UCartist", true).await,
    ]
}

#[tokio::test]
async fn f003_ac005_without_a_network_every_write_is_an_error() {
    let (m, _) = music(true, |_| (0, String::new()));
    for (i, r) in every_write(&m).await.into_iter().enumerate() {
        assert!(matches!(r, Err(YtError::Network)), "{i}: {r:?}");
    }
}

#[tokio::test]
async fn f003_ac005_signed_out_no_write_is_sent() {
    let (m, seen) = music(false, |_| (200, "{}".into()));
    for (i, r) in every_write(&m).await.into_iter().enumerate() {
        assert!(matches!(r, Err(YtError::NotSignedIn)), "{i}: {r:?}");
    }
    assert!(seen.lock().unwrap().is_empty());
}

#[tokio::test]
async fn f003_ac005_a_refused_write_cut_off_when_sent_again_may_have_gone_in() {
    // The request that is sent again goes without a visitor id.
    let plain = |a: &Asked| a.body["context"]["client"]["visitorData"].is_null();
    let (m, _) = music(true, move |a| match plain(a) {
        true => (0, String::new()),
        false => refused(400),
    });
    let e = m.create_playlist("New", &[], "", "PRIVATE").await;
    assert!(matches!(e, Err(YtError::Network)), "{e:?}");
    let (m, _) = music(true, move |a| match (adds(a)[0], adds(a).len()) {
        (A, 1) => added(&[A]),
        (_, 1) if plain(a) => (0, String::new()),
        _ => refused(400),
    });
    let done = add(&m, &list(&[A, B])).await.unwrap();
    assert_eq!((done.added, done.refused), (1, 1));
    assert_eq!(done.unsure, [B]);
}

#[tokio::test]
async fn f003_ac005_a_song_that_is_not_youtubes_is_not_liked_there() {
    let (m, seen) = music(true, |_| (200, "{}".into()));
    for r in [m.like("local:1", true).await, m.dislike("", true).await] {
        assert!(matches!(r, Err(YtError::Refused(None))), "{r:?}");
    }
    assert!(seen.lock().unwrap().is_empty());
}

// ---------------------------------------------------------------- taking songs out

/// A playlist with `rows` in it, where only the slot `good` can be taken out.
fn with_slots(rows: &'static [(&'static str, &'static str)], good: &'static str) -> (Music, Seen) {
    music(true, move |a| {
        if !is_edit(a) {
            return page(rows, None);
        }
        match a.body["actions"][0]["setVideoId"] == good {
            true => (200, r#"{"status":"STATUS_SUCCEEDED"}"#.into()),
            false => refused(400),
        }
    })
}

fn last_slot(seen: &Seen) -> Value {
    edits(seen).last().unwrap()["actions"][0]["setVideoId"].clone()
}

#[tokio::test]
async fn f003_ac005_a_copy_already_gone_never_takes_the_other_one_out() {
    let old = Some("OLD");
    // No longer in the playlist: done.
    let (m, seen) = with_slots(&[(B, "S1")], "");
    m.remove_from_playlist("PLmine", A, old).await.unwrap();
    assert_eq!(last_slot(&seen), "OLD");
    // Another copy is there, the slot is right, or the row doesn't say its own: YouTube's refusal stands, and nothing
    // else is asked for.
    for rows in [
        &[(B, "S1"), (A, "NEW")][..],
        &[(A, "S1"), (A, "OLD")],
        &[(A, "")],
    ] {
        let (m, seen) = with_slots(rows, "S1");
        let e = m.remove_from_playlist("PLmine", A, old).await.unwrap_err();
        assert!(matches!(e, YtError::Http { status: 400, .. }), "{e}");
        assert_eq!(last_slot(&seen), "OLD");
        assert!(
            edits(&seen)
                .iter()
                .all(|b| b["actions"][0]["setVideoId"] == "OLD")
        );
    }
}

#[tokio::test]
async fn f003_ac005_a_removal_refused_with_a_playlist_that_cannot_be_read_stays_refused() {
    let (m, _) = music(true, |a| match is_edit(a) {
        true => refused(400),
        false => page(&[(B, "S1")], Some("ROUND")),
    });
    let e = m.remove_from_playlist("PLmine", A, Some("OLD")).await;
    assert!(matches!(e, Err(YtError::Http { status: 400, .. })), "{e:?}");
}

#[tokio::test]
async fn f003_ac005_many_songs_go_out_50_at_a_time() {
    let (m, seen) = music(true, |_| (200, r#"{"status":"STATUS_SUCCEEDED"}"#.into()));
    let items: Vec<_> = many(60).into_iter().map(|id| (id, "S".into())).collect();
    m.remove_all_from_playlist("PLmine", &items).await.unwrap();
    let sizes: Vec<_> = edits(&seen)
        .iter()
        .map(|b| b["actions"].as_array().unwrap().len())
        .collect();
    assert_eq!(sizes, [50, 10]);
}

// ---------------------------------------------------------------- the rest

#[tokio::test]
async fn f003_ac005_a_new_playlist_gives_its_id_when_youtube_says_it() {
    let (m, _) = music(true, |a| match a.body["title"] == "Named" {
        true => (200, r#"{"playlistId":"PLnew"}"#.into()),
        false => (200, "{}".into()),
    });
    let id = m.create_playlist("Named", &[], "", "PRIVATE").await;
    assert_eq!(id.unwrap().as_deref(), Some("PLnew"));
    let id = m.create_playlist("Other", &[], "", "PRIVATE").await;
    assert_eq!(id.unwrap(), None);
}

#[tokio::test]
async fn f003_ac005_an_edit_of_nothing_is_not_sent() {
    let (m, seen) = music(true, |_| (200, "{}".into()));
    m.edit_playlist("PLmine", None, None, None).await.unwrap();
    assert!(seen.lock().unwrap().is_empty());
    m.edit_playlist("PLmine", None, Some(""), None)
        .await
        .unwrap();
    assert_eq!(edits(&seen).len(), 1);
}

#[tokio::test]
async fn f003_ac005_an_album_is_saved_by_the_playlist_its_button_saves() {
    let button = |target: Value| {
        let endpoint = json!({ "likeEndpoint": { "target": target } });
        json!({ "musicResponsiveHeaderRenderer": { "buttons": [
            { "toggleButtonRenderer": { "defaultServiceEndpoint": endpoint } }] } })
    };
    let with = button(json!({ "playlistId": "OLAKbutton" })).to_string();
    let (m, seen) = music(true, move |a| match a.text.as_str() {
        "MPREwith" => (200, with.clone()),
        _ => (200, "{}".into()),
    });
    m.set_saved("MPREwith", true).await.unwrap();
    {
        let seen = seen.lock().unwrap();
        let last = seen.last().unwrap();
        assert_eq!(last.endpoint, "like/like");
        assert_eq!(last.body["target"]["playlistId"], "OLAKbutton");
    }
    // An album without a playlist can't be saved, and its page's id isn't sent.
    let e = m.set_saved("MPREbare", true).await.unwrap_err();
    assert!(matches!(e, YtError::Refused(None)), "{e}");
    assert_eq!(seen.lock().unwrap().last().unwrap().endpoint, "browse");
}
