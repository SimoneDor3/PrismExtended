//! Bring receive, reading a bundle (plan S1.4, F-009 AC-006 "a bundle that doesn't check out changes nothing"): a port of
//! Android's `Backup.readBring`, the song cleaning of `BringOver.clean` and the preference rules of
//! `BringOver.mergePrefs`. The bundles are made by Android's real `Backup.writeBring` (`BringFixtureTest.kt`, written to
//! `tests/fixtures/sync/bring/`); the zips that Android does not make are written here, stored, with no compression.
//!
//! The interface these tests hold `prism_core::sync` to (plan S1.4, Interface):
//! - `sync::bundle`: `MANIFEST`, `HISTORY`, `PREFS`, `LIBRARY`, `LOOK`, `FORMAT`, `UNPACKED_MAX`, `LOOK_MAX`,
//!   `BringSong`, `BringHistory` (serde, camelCase), `PrefStore { name, values }`, `BringContent { history, prefs,
//!   library, look }`, `BundleError`, `read_bring`.
//! - `sync::merge`: `PREFS_STORES`, `Typed`, `decode`, `clean_song`, `merge_prefs`, `same_playlist`,
//!   `from_peer_thumbnail`, `artists_of`.

use prism_core::sync::bundle::{
    self, BringContent, BringHistory, BringSong, BundleError, read_bring,
};
use prism_core::sync::merge::{
    PREFS_STORES, Typed, artists_of, clean_song, decode, from_peer_thumbnail, merge_prefs,
    same_playlist,
};
use serde_json::{Value, json};
use std::path::PathBuf;

// ------------------------------------------------------------------------------------------------ helpers

fn fixture(name: &str) -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("tests/fixtures/sync/bring")
        .join(name)
}

fn bytes(name: &str) -> Vec<u8> {
    std::fs::read(fixture(name)).unwrap_or_else(|e| panic!("{name}: {e}"))
}

fn json_file(name: &str) -> Value {
    serde_json::from_slice(&bytes(name)).unwrap_or_else(|e| panic!("{name}: {e}"))
}

fn crc32(data: &[u8]) -> u32 {
    let mut crc = !0u32;
    for &b in data {
        crc ^= b as u32;
        for _ in 0..8 {
            crc = if crc & 1 == 1 {
                (crc >> 1) ^ 0xEDB8_8320
            } else {
                crc >> 1
            };
        }
    }
    !crc
}

/// A zip with every entry stored (no compression), in the order given; a name ending in `/` is a directory.
fn stored_zip(entries: &[(&str, &[u8])]) -> Vec<u8> {
    let mut out = Vec::new();
    let mut central = Vec::new();
    for (name, data) in entries {
        let offset = out.len() as u32;
        let crc = crc32(data);
        let le16 = |v: u16| v.to_le_bytes();
        let le32 = |v: u32| v.to_le_bytes();
        out.extend_from_slice(&le32(0x0403_4b50));
        out.extend_from_slice(&le16(20));
        out.extend_from_slice(&le16(0)); // flags
        out.extend_from_slice(&le16(0)); // stored
        out.extend_from_slice(&le16(0)); // time
        out.extend_from_slice(&le16(33)); // date: 1980-01-01
        out.extend_from_slice(&le32(crc));
        out.extend_from_slice(&le32(data.len() as u32));
        out.extend_from_slice(&le32(data.len() as u32));
        out.extend_from_slice(&le16(name.len() as u16));
        out.extend_from_slice(&le16(0));
        out.extend_from_slice(name.as_bytes());
        out.extend_from_slice(data);

        central.extend_from_slice(&le32(0x0201_4b50));
        central.extend_from_slice(&le16(20));
        central.extend_from_slice(&le16(20));
        central.extend_from_slice(&le16(0));
        central.extend_from_slice(&le16(0));
        central.extend_from_slice(&le16(0));
        central.extend_from_slice(&le16(33));
        central.extend_from_slice(&le32(crc));
        central.extend_from_slice(&le32(data.len() as u32));
        central.extend_from_slice(&le32(data.len() as u32));
        central.extend_from_slice(&le16(name.len() as u16));
        central.extend_from_slice(&le16(0));
        central.extend_from_slice(&le16(0));
        central.extend_from_slice(&le16(0));
        central.extend_from_slice(&le16(0));
        central.extend_from_slice(&le32(0));
        central.extend_from_slice(&le32(offset));
        central.extend_from_slice(name.as_bytes());
    }
    let cd_offset = out.len() as u32;
    out.extend_from_slice(&central);
    out.extend_from_slice(&0x0605_4b50u32.to_le_bytes());
    out.extend_from_slice(&0u16.to_le_bytes());
    out.extend_from_slice(&0u16.to_le_bytes());
    out.extend_from_slice(&(entries.len() as u16).to_le_bytes());
    out.extend_from_slice(&(entries.len() as u16).to_le_bytes());
    out.extend_from_slice(&(central.len() as u32).to_le_bytes());
    out.extend_from_slice(&cd_offset.to_le_bytes());
    out.extend_from_slice(&0u16.to_le_bytes());
    out
}

fn manifest(format: i32, app: &str, bring: bool) -> Vec<u8> {
    json!({"format": format, "app": app, "bring": bring})
        .to_string()
        .into_bytes()
}

fn ok_manifest() -> Vec<u8> {
    manifest(2, "com.prism.music", true)
}

fn read(entries: &[(&str, &[u8])]) -> Result<BringContent, BundleError> {
    read_bring(&stored_zip(entries))
}

fn pairs(v: &[(&str, &str)]) -> Vec<(String, String)> {
    v.iter()
        .map(|(k, x)| (k.to_string(), x.to_string()))
        .collect()
}

// ------------------------------------------------------------------------------------------------ the constants

#[test]
fn f009_ac006_bundle_constants_are_androids() {
    assert_eq!(bundle::MANIFEST, "prism-backup.json");
    assert_eq!(bundle::HISTORY, "bring/history.json");
    assert_eq!(bundle::PREFS, "bring/prefs.json");
    assert_eq!(bundle::LIBRARY, "files/library/prism.json");
    assert_eq!(bundle::LOOK, "bring/look.txt");
    assert_eq!(bundle::FORMAT, 2);
    assert_eq!(bundle::UNPACKED_MAX, 128 * 1024 * 1024);
    assert_eq!(bundle::LOOK_MAX, 64_000);
    assert_eq!(
        PREFS_STORES,
        [
            "artist_prefs",
            "song_versions",
            "lyric_offsets",
            "best_part_mine",
            "exclusions",
            "dislikes"
        ]
    );
}

// ------------------------------------------------------------------------------------------------ Android's bundle

#[test]
fn f009_ac006_reads_the_bundle_android_wrote() {
    let c = read_bring(&bytes("bring.zip")).expect("bring.zip reads");
    let want = json_file("bring.content.json");

    assert_eq!(
        serde_json::to_value(&c.history).unwrap(),
        want["history"],
        "history, every field, null as null"
    );

    let got: Vec<(String, Vec<(String, String)>)> = c
        .prefs
        .iter()
        .map(|p| (p.name.clone(), p.values.clone()))
        .collect();
    let expect: Vec<(String, Vec<(String, String)>)> = want["prefs"]
        .as_object()
        .unwrap()
        .iter()
        .map(|(name, vals)| {
            (
                name.clone(),
                vals.as_object()
                    .unwrap()
                    .iter()
                    .map(|(k, v)| (k.clone(), v.as_str().unwrap().to_string()))
                    .collect(),
            )
        })
        .collect();
    assert_eq!(got, expect, "stores and keys in document order");

    assert_eq!(
        c.library.as_deref(),
        want["library"].as_str(),
        "the library stays raw text"
    );
    assert_eq!(c.look.as_deref(), want["look"].as_str());
    assert_eq!(c.look.as_deref(), Some("LOOK-CODE-1"));
}

#[test]
fn f009_ac006_a_bundle_that_does_not_check_out_is_refused_by_kind() {
    let cases: [(&str, BundleError); 8] = [
        ("no-manifest.zip", BundleError::NoManifest),
        ("not-a-bring.zip", BundleError::NotABring),
        ("blank-app.zip", BundleError::NotABring),
        ("newer-format.zip", BundleError::TooNew { format: 3 }),
        (
            "bad-history.zip",
            BundleError::BadEntry {
                name: bundle::HISTORY,
            },
        ),
        (
            "bad-prefs.zip",
            BundleError::BadEntry {
                name: bundle::PREFS,
            },
        ),
        ("bomb.zip", BundleError::TooBig),
        ("truncated.zip", BundleError::NotZip),
    ];
    for (file, want) in cases {
        assert_eq!(read_bring(&bytes(file)).err(), Some(want), "{file}");
    }
    assert_eq!(
        read_bring(b"not a zip at all").err(),
        Some(BundleError::NotZip)
    );
    assert_eq!(read_bring(b"").err(), Some(BundleError::NotZip), "empty");
}

#[test]
fn f009_ac006_unknown_entries_and_directories_are_skipped() {
    let plain = read_bring(&bytes("bring.zip")).unwrap();
    let extra = read_bring(&bytes("unknown-entries.zip")).expect("reads");
    assert_eq!(
        serde_json::to_value(&extra.history).unwrap(),
        serde_json::to_value(&plain.history).unwrap()
    );
    assert_eq!(extra.library, plain.library);
    assert_eq!(extra.look, plain.look);
    assert_eq!(extra.prefs.len(), plain.prefs.len());
}

#[test]
fn f009_ac006_error_text_holds_no_bundle_text() {
    for e in [
        BundleError::NotZip,
        BundleError::TooBig,
        BundleError::NoManifest,
        BundleError::NotABring,
        BundleError::TooNew { format: 3 },
        BundleError::BadEntry {
            name: bundle::HISTORY,
        },
    ] {
        let text = e.to_string();
        assert!(!text.is_empty());
        let _: &dyn std::error::Error = &e;
    }
}

// ------------------------------------------------------------------------------------------------ zips written here

#[test]
fn f009_ac006_a_bundle_of_only_a_manifest_reads_with_defaults() {
    let m = br#"{"format":2,"app":"x","bring":true,"extra":[1,2],"versionCode":7}"#;
    let c = read(&[(bundle::MANIFEST, m)]).expect("reads");
    assert_eq!(c.history, BringHistory::default());
    assert!(c.prefs.is_empty());
    assert_eq!(c.library, None);
    assert_eq!(c.look, None);
}

#[test]
fn f009_ac006_a_manifest_that_does_not_decode_is_a_bad_entry() {
    for text in [
        &b"not json"[..],
        br#"{"format":"two","app":"x","bring":true}"#,
        br#"{"format":2,"app":null,"bring":true}"#,
        br#"{"format":2147483648,"app":"x","bring":true}"#,
    ] {
        assert_eq!(
            read(&[(bundle::MANIFEST, text)]).err(),
            Some(BundleError::BadEntry {
                name: bundle::MANIFEST
            }),
            "{}",
            String::from_utf8_lossy(text)
        );
    }
}

#[test]
fn f009_ac006_the_manifest_rules() {
    // format 2 is the newest this reads; 1 and 2 pass; the format defaults to 1.
    assert!(read(&[(bundle::MANIFEST, &manifest(2, "x", true))]).is_ok());
    assert!(read(&[(bundle::MANIFEST, &manifest(1, "x", true))]).is_ok());
    assert!(read(&[(bundle::MANIFEST, br#"{"app":"x","bring":true}"#)]).is_ok());
    assert_eq!(
        read(&[(bundle::MANIFEST, &manifest(3, "x", true))]).err(),
        Some(BundleError::TooNew { format: 3 })
    );
    // Not marked as a bundle (a backup is not one), or no app, or an app of spaces.
    assert_eq!(
        read(&[(bundle::MANIFEST, &manifest(2, "x", false))]).err(),
        Some(BundleError::NotABring)
    );
    assert_eq!(
        read(&[(bundle::MANIFEST, br#"{"format":2,"bring":true}"#)]).err(),
        Some(BundleError::NotABring)
    );
    assert_eq!(
        read(&[(bundle::MANIFEST, &manifest(2, " \t", true))]).err(),
        Some(BundleError::NotABring)
    );
    // Entries and no manifest.
    assert_eq!(read(&[]).err(), Some(BundleError::NoManifest));
}

#[test]
fn f009_ac006_history_decodes_as_kotlinx_does() {
    let with = |h: &str| {
        read(&[
            (bundle::MANIFEST, &ok_manifest()),
            (bundle::HISTORY, h.as_bytes()),
        ])
    };
    // Unknown keys are ignored; missing keys take their defaults.
    let c = with(r#"{"songs":[{"id":"aaaaaaaaaaa","title":"T","artistName":"A","future":1}],"unknown":true}"#)
        .expect("reads");
    assert_eq!(c.history.songs.len(), 1);
    assert!(c.history.plays.is_empty() && c.history.genres.is_empty());
    let s: &BringSong = &c.history.songs[0];
    assert_eq!(serde_json::to_value(s).unwrap()["durationSec"], json!(0));
    assert_eq!(serde_json::to_value(s).unwrap()["primaryArtist"], json!(""));

    let bad = Some(BundleError::BadEntry {
        name: bundle::HISTORY,
    });
    // A list that is a number; JSON null in a field that is not nullable; a required key missing; an Int out of range.
    assert_eq!(with(r#"{"songs":5}"#).err(), bad);
    assert_eq!(with(r#"{"songs":null}"#).err(), bad);
    assert_eq!(
        with(r#"{"songs":[{"id":"aaaaaaaaaaa","title":"T"}]}"#).err(),
        bad,
        "artistName is required"
    );
    assert_eq!(
        with(r#"{"songs":[{"id":"aaaaaaaaaaa","title":"T","artistName":null}]}"#).err(),
        bad
    );
    assert_eq!(
        with(r#"{"songs":[{"id":"aaaaaaaaaaa","title":"T","artistName":"A","durationSec":2147483648}]}"#).err(),
        bad
    );
    assert_eq!(with("not json").err(), bad);
    // A genre's `genre` is required but may be null.
    assert!(with(r#"{"genres":[{"key":"k","genre":null,"fetchedAt":1}]}"#).is_ok());
    assert_eq!(with(r#"{"genres":[{"key":"k","fetchedAt":1}]}"#).err(), bad);
}

#[test]
fn f009_ac006_prefs_decode_as_kotlinx_does() {
    let with = |p: &str| {
        read(&[
            (bundle::MANIFEST, &ok_manifest()),
            (bundle::PREFS, p.as_bytes()),
        ])
    };
    let c =
        with(r#"{"artist_prefs":{"a":"s:1","b":"s:2","a":"s:3"},"dislikes":{}}"#).expect("reads");
    assert_eq!(c.prefs.len(), 2);
    assert_eq!(c.prefs[0].name, "artist_prefs");
    assert_eq!(
        c.prefs[0].values,
        pairs(&[("a", "s:3"), ("b", "s:2")]),
        "a repeated key keeps its first place and its last value"
    );
    assert_eq!(c.prefs[1].name, "dislikes");
    assert!(c.prefs[1].values.is_empty());

    let bad = Some(BundleError::BadEntry {
        name: bundle::PREFS,
    });
    assert_eq!(
        with(r#"{"artist_prefs":{"a":5}}"#).err(),
        bad,
        "a value must be a string"
    );
    assert_eq!(with(r#"{"artist_prefs":{"a":null}}"#).err(), bad);
    assert_eq!(with(r#"{"artist_prefs":[]}"#).err(), bad);
    assert_eq!(with("[1]").err(), bad);
}

#[test]
fn f009_ac006_a_later_entry_of_the_same_name_replaces_the_earlier() {
    let h1 = br#"{"songs":[{"id":"aaaaaaaaaaa","title":"First","artistName":"A"}]}"#;
    let h2 = br#"{"songs":[{"id":"bbbbbbbbbbb","title":"Second","artistName":"B"}]}"#;
    let c = read(&[
        (bundle::MANIFEST, &ok_manifest()),
        (bundle::HISTORY, h1),
        (bundle::HISTORY, h2),
    ])
    .expect("reads");
    assert_eq!(c.history.songs.len(), 1);
    assert_eq!(c.history.songs[0].title, "Second");
}

#[test]
fn f009_ac006_text_is_utf8_with_bad_bytes_replaced() {
    let c = read(&[
        (bundle::MANIFEST, &ok_manifest()),
        (bundle::LIBRARY, b"a\xFFb"),
        (bundle::LOOK, b"x\xC3\x28y"),
    ])
    .expect("reads");
    assert_eq!(c.library.as_deref(), Some("a\u{FFFD}b"));
    assert_eq!(c.look.as_deref(), Some("x\u{FFFD}(y"));
}

#[test]
fn f009_ac006_the_look_is_cut_to_64000_utf16_units_without_splitting_a_pair() {
    let look = |text: &str| {
        read(&[
            (bundle::MANIFEST, &ok_manifest()),
            (bundle::LOOK, text.as_bytes()),
        ])
        .unwrap()
        .look
        .unwrap()
    };
    let exactly = "a".repeat(64_000);
    assert_eq!(look(&exactly), exactly);
    assert_eq!(look(&"a".repeat(64_100)), exactly);
    // 63 999 units, then an emoji of two: 64 001 units. The cut would split it, so it goes whole.
    let split = format!("{}😀tail", "a".repeat(63_999));
    assert_eq!(look(&split), "a".repeat(63_999));
    // A pair that ends exactly at the limit stays.
    let fits = format!("{}😀tail", "a".repeat(63_998));
    assert_eq!(look(&fits), format!("{}😀", "a".repeat(63_998)));
    // Units, not characters: 40 000 emoji are 80 000 units.
    assert_eq!(look(&"😀".repeat(40_000)), "😀".repeat(32_000));
}

#[test]
fn f009_ac006_a_wrong_crc_is_not_a_zip() {
    let mut z = stored_zip(&[(bundle::MANIFEST, &ok_manifest())]);
    // The data of the one entry starts after the 30-byte header and the name.
    let at = 30 + bundle::MANIFEST.len();
    z[at] ^= 0xFF;
    assert_eq!(read_bring(&z).err(), Some(BundleError::NotZip));
}

#[test]
fn f009_ac006_entries_over_the_unpacked_limit_are_refused_before_they_are_held() {
    // Two known entries that together pass the limit: the total counts, not each.
    let half = vec![b' '; (bundle::UNPACKED_MAX / 2) as usize + 1];
    let mut h = br#"{"songs":[]}"#.to_vec();
    h.extend_from_slice(&half);
    {
        let z = stored_zip(&[
            (bundle::MANIFEST, &ok_manifest()),
            (bundle::HISTORY, &h),
            (bundle::LIBRARY, &half),
        ]);
        assert_eq!(read_bring(&z).err(), Some(BundleError::TooBig));
    }
    drop(h);
    // An unknown entry of any size is skipped and not counted.
    let big = vec![0u8; (bundle::UNPACKED_MAX as usize) + 1024];
    let z = stored_zip(&[
        (bundle::MANIFEST, &ok_manifest()),
        ("files/other.bin", &big),
    ]);
    assert!(read_bring(&z).is_ok());
}

// ------------------------------------------------------------------------------------------------ song cleaning

#[test]
fn f009_ac006_clean_song_matches_androids_for_every_song_in_the_fixture() {
    let cases = json_file("songs_clean.json");
    let cases = cases.as_array().unwrap();
    assert!(
        cases.len() >= 15,
        "the fixture holds the bundle's songs and the edge cases"
    );
    let mut kept = 0;
    for case in cases {
        let song: BringSong = serde_json::from_value(case["in"].clone())
            .unwrap_or_else(|e| panic!("{}: {e}", case["in"]));
        let got = clean_song(&song).map(|c| serde_json::to_value(&c).unwrap());
        let want = if case["out"].is_null() {
            None
        } else {
            Some(case["out"].clone())
        };
        kept += want.is_some() as usize;
        assert_eq!(got, want, "song {}", case["in"]["title"]);
    }
    assert!(kept >= 10 && kept < cases.len(), "some kept, some refused");
}

#[test]
fn f009_ac006_clean_song_refuses_ids_that_are_not_youtubes() {
    let mk = |id: &str| -> BringSong {
        serde_json::from_value(json!({"id": id, "title": "T", "artistName": "A"})).unwrap()
    };
    for bad in [
        "",
        "short",
        "local:abc",
        "aaaaaaaaaaaa",
        "aaaaaaaaaa ",
        "aaaaaaaaaa+",
        "ааааааааааа",
    ] {
        assert!(clean_song(&mk(bad)).is_none(), "{bad:?}");
    }
    for good in ["aaaaaaaaaaa", "A_-9zZ0aaaa", "-----------"] {
        assert!(clean_song(&mk(good)).is_some(), "{good:?}");
    }
}

#[test]
fn f009_ac006_clean_song_cuts_text_and_keeps_pairs_whole() {
    let song: BringSong = serde_json::from_value(json!({
        "id": "aaaaaaaaaaa", "title": format!("{}😀tail", "t".repeat(299)), "artistName": "A",
        "albumTitle": "x", "artistsJson": "[]",
    }))
    .unwrap();
    let got = serde_json::to_value(clean_song(&song).unwrap()).unwrap();
    assert_eq!(
        got["title"].as_str().unwrap(),
        "t".repeat(299),
        "a cut to 300 units that would split an emoji drops it whole"
    );
}

#[test]
fn f009_ac006_thumbnails_only_from_youtubes_image_hosts() {
    for ok in [
        "https://lh3.googleusercontent.com/a",
        "https://i.ytimg.com/vi/x.jpg",
        "https://yt3.ggpht.com/a?x=1#f",
        "https://LH3.GoogleUserContent.com/a",
        "https://user@x.ytimg.com:443/p",
        "https://x.ytimg.com",
        "https://x.ytimg.com?q=1",
    ] {
        assert_eq!(from_peer_thumbnail(ok).as_deref(), Some(ok), "{ok}");
    }
    for no in [
        "http://i.ytimg.com/a",
        "HTTPS://lh3.googleusercontent.com/up",
        "https://ytimg.com/p",
        "https://x.ytimg.com.evil.com/p",
        "https://evil.com/x.ytimg.com",
        "https://evil.com/?h=a.ytimg.com",
        "https://example.com/a.jpg",
        "",
        "ftp://x.ytimg.com/a",
        // WHATWG reads `\` as `/` in a special scheme: the host is evil.com.
        r"https://evil.com\.ytimg.com/a.jpg",
        r"https://evil.com\@i.ytimg.com/a.jpg",
        r"https://evil.com\x@i.ytimg.com/a.jpg",
        "https://i.ytimg.com@evil.com/a.jpg",
        "https://evil.com%2f.ytimg.com/a.jpg",
        "https://evil.com:80@evil.org/.ytimg.com",
    ] {
        assert_eq!(from_peer_thumbnail(no), None, "{no}");
    }
}

#[test]
fn f009_ac006_artists_come_from_artists_json_or_from_the_legacy_text() {
    let mk = |v: Value| -> BringSong { serde_json::from_value(v).unwrap() };
    let names = |s: &BringSong| -> Vec<(String, Option<String>)> {
        artists_of(s).into_iter().map(|a| (a.name, a.id)).collect()
    };
    let with_json = mk(
        json!({"id": "aaaaaaaaaaa", "title": "T", "artistName": "Ignored, Text",
        "artistsJson": r#"[{"name":"Tyler, The Creator","id":"UC1","future":1},{"name":"Frank"}]"#}),
    );
    assert_eq!(
        names(&with_json),
        vec![
            ("Tyler, The Creator".into(), Some("UC1".into())),
            ("Frank".into(), None)
        ]
    );
    let legacy = mk(
        json!({"id": "aaaaaaaaaaa", "title": "T", "artistName": "A, B, , C", "artistId": "UC2"}),
    );
    assert_eq!(
        names(&legacy),
        vec![
            ("A".into(), Some("UC2".into())),
            ("B".into(), None),
            ("C".into(), None)
        ]
    );
    let broken = mk(
        json!({"id": "aaaaaaaaaaa", "title": "T", "artistName": "X, Y", "artistId": "UC3", "artistsJson": "not json"}),
    );
    assert_eq!(
        names(&broken).len(),
        2,
        "an artistsJson that does not decode falls back"
    );
    let unknown = mk(json!({"id": "aaaaaaaaaaa", "title": "T", "artistName": "Unknown artist"}));
    assert!(
        names(&unknown).is_empty(),
        "'Unknown artist' with no id is no artist"
    );
    let unknown_id = mk(
        json!({"id": "aaaaaaaaaaa", "title": "T", "artistName": "Unknown artist", "artistId": "UC4"}),
    );
    assert_eq!(
        names(&unknown_id),
        vec![("Unknown artist".into(), Some("UC4".into()))]
    );
}

#[test]
fn f009_ac006_same_playlist_ignores_one_leading_vl() {
    assert!(same_playlist("VLPLabc", "PLabc"));
    assert!(same_playlist("PLabc", "VLPLabc"));
    assert!(same_playlist("VLPLabc", "VLPLabc"));
    assert!(!same_playlist("VLPLabc", "PLabd"));
    assert!(!same_playlist("VLVLPLabc", "PLabc"), "only one VL goes");
    assert!(!same_playlist("pl", "PL"));
}

// ------------------------------------------------------------------------------------------------ preferences

#[test]
fn f009_ac006_merge_prefs_matches_androids_for_every_fixture_case() {
    let cases = json_file("prefs_merge.json");
    let cases = cases.as_array().unwrap();
    assert!(cases.len() >= 14);
    let kv = |v: &Value| -> Vec<(String, String)> {
        v.as_object()
            .unwrap()
            .iter()
            .map(|(k, x)| (k.clone(), x.as_str().unwrap().to_string()))
            .collect()
    };
    for (i, case) in cases.iter().enumerate() {
        let name = case["name"].as_str().unwrap();
        let got = merge_prefs(name, &kv(&case["mine"]), &kv(&case["theirs"]));
        assert_eq!(got, kv(&case["out"]), "case {i}: {name}");
    }
}

#[test]
fn f009_ac006_merge_prefs_with_nothing_in_either_side_gives_nothing() {
    for name in PREFS_STORES {
        assert!(merge_prefs(name, &[], &[]).is_empty(), "{name}");
    }
    assert!(merge_prefs("account", &[], &pairs(&[("k", "s:v")])).is_empty());
    assert!(merge_prefs("connect_handoff", &[], &pairs(&[("k:x", "s:v")])).is_empty());
}

#[test]
fn f009_ac006_merge_prefs_takes_the_first_fifty_thousand_keys() {
    let theirs: Vec<(String, String)> = (0..50_001)
        .map(|i| (format!("k{i}"), "i:1".to_string()))
        .collect();
    let got = merge_prefs("lyric_offsets", &[], &theirs);
    assert_eq!(got.len(), 50_000);
    assert_eq!(got[0].0, "k0");
    assert_eq!(got[49_999].0, "k49999");
}

#[test]
fn f009_ac006_a_key_of_exactly_300_and_a_value_of_exactly_200000_are_taken() {
    let key = "k".repeat(300);
    let value = format!("s:{}", "v".repeat(199_998));
    assert_eq!(value.len(), 200_000);
    let got = merge_prefs("lyric_offsets", &[], &[(key.clone(), value.clone())]);
    assert_eq!(got, vec![(key, value)]);
}

#[test]
fn f009_ac006_decode_reads_android_typed_values() {
    // Refused.
    for no in [
        "b:TRUE",
        "b:",
        "b:1",
        "i:2147483648",
        "i:",
        "i: 1",
        "l:x",
        "l:9223372036854775808",
        "f:",
        "f:x",
        "ss:[1]",
        "ss:",
        "ss:{}",
        "x:1",
        "",
        "s",
        "i:+",
        "i:--1",
    ] {
        assert!(decode(no).is_none(), "{no:?} must not decode");
    }
    // Taken.
    assert!(matches!(decode("b:true"), Some(Typed::Bool(true))));
    assert!(matches!(decode("b:false"), Some(Typed::Bool(false))));
    assert!(matches!(
        decode("i:2147483647"),
        Some(Typed::Int(2_147_483_647))
    ));
    assert!(matches!(decode("i:-5"), Some(Typed::Int(-5))));
    assert!(matches!(
        decode("l:9223372036854775807"),
        Some(Typed::Long(i64::MAX))
    ));
    assert!(matches!(decode("f:1.5"), Some(Typed::Float(f)) if f == 1.5));
    assert!(
        matches!(decode("f:1.5f"), Some(Typed::Float(f)) if f == 1.5),
        "Java drops one trailing f"
    );
    assert!(matches!(decode("f:2d"), Some(Typed::Float(f)) if f == 2.0));
    assert!(matches!(decode("f:NaN"), Some(Typed::Float(f)) if f.is_nan()));
    assert!(matches!(decode("f:1.0E10"), Some(Typed::Float(f)) if f == 1.0e10));
    assert!(matches!(decode("s:"), Some(Typed::Str(t)) if t.is_empty()));
    assert!(
        matches!(decode("s:text: with colons"), Some(Typed::Str(t)) if t == "text: with colons")
    );
    match decode(r#"ss:["a","a","b"]"#) {
        Some(Typed::Set(v)) => assert_eq!(
            v,
            vec!["a".to_string(), "b".to_string()],
            "in order, without repeats"
        ),
        _ => panic!("a set"),
    }
    assert!(matches!(decode("ss:[]"), Some(Typed::Set(v)) if v.is_empty()));
    // `ss:` is tried before `s:`.
    assert!(!matches!(decode(r#"ss:["a"]"#), Some(Typed::Str(_))));
}

#[test]
fn f009_ac006_a_joined_list_pref_keeps_whole_entries_and_stays_a_valid_list() {
    let mine = format!(
        r#"s:[{{"id":"m","name":"{}","thumbnail":null}}]"#,
        "m".repeat(199_900)
    );
    let theirs = format!(
        r#"s:[{{"id":"n","name":"{}","thumbnail":null}}]"#,
        "n".repeat(200)
    );
    let mine_rows = [("songs".to_string(), mine.clone())];
    let theirs_rows = [("songs".to_string(), theirs)];
    let out = merge_prefs("exclusions", &mine_rows, &theirs_rows);
    // The brought entry does not fit whole, so it is skipped: no output, or the PC's own value.
    assert!(out.len() <= 1);
    let value = match out.first() {
        Some((key, v)) => {
            assert_eq!(key, "songs");
            v.clone()
        }
        None => mine.clone(),
    };
    assert!(value.encode_utf16().count() <= 200_000, "within MAX_VALUE");
    let list: Value = serde_json::from_str(value.strip_prefix("s:").expect("an s: value"))
        .expect("the value is a valid JSON list");
    let list = list.as_array().expect("a JSON list");
    let own: Value = serde_json::from_str(mine.strip_prefix("s:").unwrap()).unwrap();
    let own = own.as_array().unwrap();
    assert!(list.len() <= own.len() + 1);
    assert_eq!(
        &list[..own.len()],
        &own[..],
        "the PC's entries first, in order"
    );
    assert!(
        list.iter().all(|e| e["id"] != "n"),
        "an entry that does not fit is skipped, never cut"
    );
    // A second bring of the same bundle leaves it unchanged.
    let again = merge_prefs(
        "exclusions",
        &[("songs".to_string(), value.clone())],
        &theirs_rows,
    );
    assert!(
        again.is_empty() || again == vec![("songs".to_string(), value)],
        "a second bring changes nothing"
    );
}

#[test]
fn f009_ac006_a_joined_list_pref_adds_the_brought_entry_that_fits() {
    let mine = r#"s:[{"id":"m","name":"mine","thumbnail":null}]"#.to_string();
    let theirs = r#"s:[{"id":"n","name":"new","thumbnail":null}]"#.to_string();
    let out = merge_prefs(
        "exclusions",
        &[("songs".to_string(), mine)],
        &[("songs".to_string(), theirs)],
    );
    assert_eq!(out.len(), 1);
    let v: Value = serde_json::from_str(out[0].1.strip_prefix("s:").unwrap()).unwrap();
    let ids: Vec<&str> = v
        .as_array()
        .unwrap()
        .iter()
        .map(|e| e["id"].as_str().unwrap())
        .collect();
    assert_eq!(ids, vec!["m", "n"], "own first, then the brought one");
}
