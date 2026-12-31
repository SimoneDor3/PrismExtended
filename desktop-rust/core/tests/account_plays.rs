//! Plan S2.14: what plays on this PC reaches the account's YouTube Music history as Android's `PlaybackService.loadExtras`
//! has it, against a YouTube on this PC.

mod ytm_server;

use prism_core::db::Db;
use prism_core::my_library::keep as set;
use prism_core::player::engine::Tells;
use prism_core::plays::{ToAccount, account_after_ms};
use prism_core::search::Source;
use prism_core::sync::merge::Typed;
use prism_core::ytm::client::{InnerTube, Locale, Session};
use prism_core::ytm::model::Song;
use prism_core::ytm::music::Music;
use prism_core::ytm::player_js::PlayerJs;
use prism_core::ytm::{YtError, req};
use serde_json::{Value, json};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering::SeqCst};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tokio::sync::watch;
use ytm_server::{Asked, Seen, serve};

const A: &str = "aaaaaaaaaaa";
const NOW: u64 = 1_790_000_000_000;

fn parity() -> Value {
    serde_json::from_str(include_str!("fixtures/parity/ytm/play.json")).unwrap()
}

fn session(data_sync_id: &str) -> Option<Session> {
    Some(Session {
        cookie: "SAPISID=abc".into(),
        visitor_data: "VISITOR".into(),
        data_sync_id: data_sync_id.into(),
        auth_user: 0,
    })
}

fn at(base: &str, session: Option<Session>) -> Music {
    Music::new(InnerTube::with_base_url(
        session,
        Locale::new("en", "US"),
        base,
    ))
}

/// The answer of a player request: where to tell of a play.
fn tracked(url: &str) -> String {
    json!({"playbackTracking": {"videostatsPlaybackUrl": {"baseUrl": url}}}).to_string()
}

/// A YouTube with a player, which takes plays at `/stats`.
fn youtube() -> (String, Seen) {
    let own = Arc::new(Mutex::new(String::new()));
    let base = own.clone();
    let (at, seen) = serve(move |a| match &*a.endpoint {
        "/iframe_api" => (200, r"s\/player\/e03ac44d\/www-widgetapi.js".into()),
        "player" => (
            200,
            tracked(&format!("{}/stats?docid=x", base.lock().unwrap())),
        ),
        of if of.starts_with("/s/player/e03ac44d/") => (200, "a={signatureTimestamp:20802}".into()),
        _ => (204, String::new()),
    });
    own.lock().unwrap().clone_from(&at);
    (at, seen)
}

fn endpoints(seen: &Seen) -> Vec<String> {
    let of = |a: &Asked| a.endpoint.split('?').next().unwrap().to_owned();
    seen.lock().unwrap().iter().map(of).collect()
}

fn header(asked: &Asked, name: &str) -> Option<String> {
    asked.head.lines().find_map(|l| {
        let (k, v) = l.split_once(':')?;
        (k.eq_ignore_ascii_case(name)).then(|| v.trim().to_owned())
    })
}

/// The teller, the listener's settings, the time, and whether they are signed in.
struct Pc {
    tells: Arc<ToAccount>,
    signed_in: Arc<AtomicBool>,
    now: Arc<AtomicU64>,
}

fn pc(base: &str) -> Pc {
    let signed_in = Arc::new(AtomicBool::new(true));
    let now = Arc::new(AtomicU64::new(NOW));
    let (clock, account) = (now.clone(), signed_in.clone());
    let (own, other) = (
        Arc::new(at(base, session("brand123||user456"))),
        Arc::new(at(base, None)),
    );
    let music: Source = Arc::new(move || match account.load(SeqCst) {
        true => own.clone(),
        false => other.clone(),
    });
    let tells = Arc::new(ToAccount {
        db: Arc::new(Mutex::new(Db::open_in_memory().unwrap())),
        music,
        clock: Arc::new(move || clock.load(SeqCst)),
        player_js: PlayerJs::new(base),
    });
    Pc {
        tells,
        signed_in,
        now,
    }
}

impl Pc {
    fn set(&self, key: &str, to: Typed) {
        set(&self.tells.db.lock().unwrap(), "settings", key, &to, 1).unwrap();
    }
    /// A play of `id`, all of it heard.
    async fn plays(&self, id: &str) {
        let (_heard, so_far) = watch::channel(Duration::from_secs(700));
        let song = Song::new(id.into(), "One".into());
        self.tells.clone().playing(song, so_far).await;
    }
}

#[test]
fn s2_14_parity_the_player_request() {
    let of = parity();
    for play in of["plays"].as_array().unwrap() {
        let timestamp = play["timestamp"].as_u64().map(|t| t as u32);
        let built = req::player(of["id"].as_str().unwrap(), timestamp);
        assert_eq!(built.body, play["sent"][0]["body"]);
        assert_eq!(built.endpoint, "player");
    }
}

#[tokio::test]
async fn s2_14_parity_what_youtube_is_told_of_a_play_and_whether_it_counts() {
    let of = parity();
    for play in of["plays"].as_array().unwrap() {
        let code = play["code"].as_u64().unwrap() as u16;
        let given = play["tracking_url"].as_str().map(str::to_owned);
        let own = Arc::new(Mutex::new(String::new()));
        let here = own.clone();
        let (base, seen) = serve(move |a| match (&*a.endpoint, &given) {
            ("player", Some(url)) => {
                let url = url.replace("https://s.youtube.com", &here.lock().unwrap());
                (200, tracked(&url))
            }
            ("player", None) => (200, "{}".into()),
            _ => (code, String::new()),
        });
        own.lock().unwrap().clone_from(&base);
        let music = at(&base, session(play["data_sync_id"].as_str().unwrap()));
        let timestamp = play["timestamp"].as_u64().map(|t| t as u32);
        let told = music
            .register_play(of["id"].as_str().unwrap(), timestamp)
            .await;
        assert_eq!(told.is_ok(), play["counted"].as_bool().unwrap(), "{told:?}");

        let seen = seen.lock().unwrap();
        let sent = play["sent"].as_array().unwrap();
        assert_eq!(seen.len(), sent.len(), "{seen:?}");
        for (asked, sent) in seen.iter().zip(sent) {
            for (name, value) in sent["headers"].as_object().unwrap() {
                let got = header(asked, name).unwrap_or_else(|| panic!("no {name}"));
                match &**name {
                    "authorization" => assert!(got.starts_with(value.as_str().unwrap())),
                    _ => assert_eq!(got, value.as_str().unwrap(), "{name}"),
                }
            }
            let brand = &sent["headers"]["x-goog-pageid"];
            assert_eq!(header(asked, "x-goog-pageid").as_deref(), brand.as_str());
        }
        if let Some(ping) = seen.get(1) {
            let want = sent[1]["url"].as_str().unwrap();
            let want = want.replace("https://s.youtube.com", "").replace("CPN", "");
            let nonce = ping.endpoint.strip_prefix(&want).expect(&ping.endpoint);
            let of = |b: u8| b.is_ascii_alphanumeric() || b == b'-' || b == b'_';
            assert!(nonce.len() == 16 && nonce.bytes().all(of), "{nonce}");
        }
    }
}

#[test]
fn s2_14_parity_how_long_a_song_sounds_before_the_account_hears_of_it() {
    for case in parity()["after"].as_array().unwrap() {
        let db = Db::open_in_memory().unwrap();
        let seconds = Typed::Int(case["seconds"].as_i64().unwrap() as i32);
        let same = Typed::Bool(case["same"].as_bool().unwrap());
        set(&db, "settings", "play_count_seconds", &seconds, 1).unwrap();
        set(&db, "settings", "play_count_account", &same, 1).unwrap();
        let after = account_after_ms(&db).unwrap();
        assert_eq!(after, case["after_ms"].as_i64().unwrap(), "{case}");
    }
    let unset = Db::open_in_memory().unwrap();
    assert_eq!(account_after_ms(&unset).unwrap(), 0);
}

#[tokio::test]
async fn s2_14_the_session_goes_to_no_address_that_isnt_youtubes() {
    let (elsewhere, seen) = serve(|_| (204, String::new()));
    let bad = [
        format!("{elsewhere}/api/stats/playback"),
        "http://s.youtube.com/api/stats/playback".into(),
        "https://s.youtube.com.evil.example/x".into(),
        "https://evilyoutube.com/x".into(),
        "https://s.youtube.com:x@evil.example/x".into(),
        "not an address".into(),
    ];
    for url in bad {
        let answer = tracked(&url);
        let (base, _) = serve(move |_| (200, answer.clone()));
        let told = at(&base, session("")).register_play(A, None).await;
        assert!(matches!(told, Err(YtError::Refused(_))), "{url}: {told:?}");
    }
    assert!(seen.lock().unwrap().is_empty());
}

#[tokio::test]
async fn s2_14_a_play_reaches_the_history_and_the_player_is_read_once_without_the_account() {
    let (base, seen) = youtube();
    let pc = pc(&base);
    pc.plays(A).await;
    pc.plays("bbbbbbbbbbb").await;
    let js = "/s/player/e03ac44d/tv-player-ias.vflset/tv-player-ias.js";
    let want = ["/iframe_api", js, "player", "/stats", "player", "/stats"];
    assert_eq!(endpoints(&seen), want);
    let seen = seen.lock().unwrap();
    for asked in &*seen {
        let js = asked.endpoint == "/iframe_api" || asked.endpoint.starts_with("/s/");
        assert_eq!(asked.account, !js, "{}", asked.endpoint);
    }
    let playback = &seen[2].body["playbackContext"]["contentPlaybackContext"];
    assert_eq!(playback["signatureTimestamp"], 20802);
}

#[tokio::test]
async fn s2_14_nothing_is_sent_signed_out_while_paused_or_for_what_isnt_youtubes() {
    let (base, seen) = youtube();
    let pc = pc(&base);
    pc.signed_in.store(false, SeqCst);
    pc.plays(A).await;
    pc.signed_in.store(true, SeqCst);
    pc.plays("local:1").await;
    pc.set("history_paused_until", Typed::Long(NOW as i64 + 1));
    pc.plays(A).await;
    assert!(endpoints(&seen).is_empty(), "{:?}", endpoints(&seen));
    // The pause is over.
    pc.now.store(NOW + 1, SeqCst);
    pc.plays(A).await;
    assert_eq!(endpoints(&seen).last().unwrap(), "/stats");
}

#[tokio::test]
async fn s2_14_with_the_same_rule_for_both_histories_it_waits_until_the_play_counts() {
    let (base, seen) = youtube();
    let pc = pc(&base);
    pc.set("play_count_account", Typed::Bool(true));
    pc.set("play_count_seconds", Typed::Int(30));
    let (heard, so_far) = watch::channel(Duration::ZERO);
    let song = Song::new(A.into(), "One".into());
    let telling = tokio::spawn(pc.tells.clone().playing(song.clone(), so_far));
    heard.send_replace(Duration::from_millis(29_999));
    tokio::time::sleep(Duration::from_millis(200)).await;
    assert!(endpoints(&seen).is_empty());
    heard.send_replace(Duration::from_secs(30));
    telling.await.unwrap();
    assert_eq!(endpoints(&seen).last().unwrap(), "/stats");

    // Paused, or signed out, while it waited.
    let before = endpoints(&seen).len();
    for stop in [
        &(|| pc.set("history_paused_until", Typed::Long(i64::MAX))) as &dyn Fn(),
        &|| {
            pc.set("history_paused_until", Typed::Long(0));
            pc.signed_in.store(false, SeqCst);
        },
    ] {
        let (heard, so_far) = watch::channel(Duration::ZERO);
        let telling = tokio::spawn(pc.tells.clone().playing(song.clone(), so_far));
        tokio::time::sleep(Duration::from_millis(50)).await;
        stop();
        heard.send_replace(Duration::from_secs(30));
        telling.await.unwrap();
    }
    assert_eq!(endpoints(&seen).len(), before);
}

#[tokio::test]
async fn s2_14_the_desktop_copy_of_the_player_stands_in_and_offline_there_is_no_number() {
    let (base, _) = serve(|a| match &*a.endpoint {
        "/iframe_api" => (200, "/s/player/0123abcd/x.js".into()),
        "/s/player/0123abcd/player_ias.vflset/en_US/base.js" => (200, "sts: 20123,".into()),
        _ => (404, "sts:11111".into()),
    });
    let js = PlayerJs::new(&base);
    assert_eq!(js.signature_timestamp().await, Some(20123));
    let none = PlayerJs::new("http://127.0.0.1:1");
    assert_eq!(none.signature_timestamp().await, None);
}
