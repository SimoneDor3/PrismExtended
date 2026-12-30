//! Plan S2.8, F-004 AC-003: what the pages change in this PC's library, stamped for a later sync.

use prism_core::db::Db;
use prism_core::library::{
    KEEP_ARTISTS, Library, add_songs, delete_list, dislike, edit_list, is_saved, keep_artist,
    kept_artist, move_song, new_list, own_page, pin, read, remove_song, save, star,
};
use prism_core::ytm::model::{
    AlbumRef, ArtistPage, ArtistRef, CollectionKind, CollectionPage, Song,
};
use serde_json::{Value, json};

fn db() -> Db {
    Db::open_in_memory().unwrap()
}

fn page(kind: CollectionKind, id: &str) -> CollectionPage {
    CollectionPage {
        id: id.into(),
        kind,
        title: "Discovery".into(),
        subtitle: "Daft Punk".into(),
        second_subtitle: "Album • 2001".into(),
        description: None,
        thumbnail: Some("https://lh3.googleusercontent.com/a".into()),
        songs: Vec::new(),
        next: None,
        playlist_id: Some("OLAK5uy_a".into()),
        artists: Vec::new(),
        track_plays: Default::default(),
        artist_thumbnail: None,
        owned: false,
        privacy: None,
        saved_to_library: None,
        set_video_ids: Default::default(),
        other_versions: Vec::new(),
        library_id: None,
        explicit: false,
    }
}

fn artist(id: &str) -> ArtistPage {
    ArtistPage {
        id: id.into(),
        name: format!("Artist {id}"),
        thumbnail: None,
        description: None,
        subscribers: Some("61M monthly audience".into()),
        shelves: Vec::new(),
        radio_playlist_id: None,
        shuffle_playlist_id: None,
        radio_params: None,
        radio_video_id: None,
        shuffle_video_id: None,
        shuffle_params: None,
        views: None,
        channel_id: None,
        subscribed: false,
    }
}

fn song(id: &str) -> Song {
    Song {
        artists: vec![
            ArtistRef {
                name: "Daft Punk".into(),
                id: Some("UCdaft".into()),
            },
            ArtistRef {
                name: "Romanthony".into(),
                id: None,
            },
        ],
        album: Some(AlbumRef {
            title: "Discovery".into(),
            id: Some("MPREdiscovery".into()),
        }),
        duration_sec: 320,
        thumbnail: Some("https://lh3.googleusercontent.com/s".into()),
        ..Song::new(id.into(), format!("Song {id}"))
    }
}

/// The rows of a table, each as its columns.
fn rows(db: &Db, sql: &str) -> Vec<Vec<Value>> {
    let mut q = db.conn().prepare(sql).unwrap();
    let n = q.column_count();
    let rows = q.query_map([], |r| {
        (0..n)
            .map(|i| {
                Ok(match r.get_ref(i)? {
                    rusqlite::types::ValueRef::Integer(n) => json!(n),
                    rusqlite::types::ValueRef::Text(t) => json!(std::str::from_utf8(t).unwrap()),
                    _ => Value::Null,
                })
            })
            .collect()
    });
    rows.unwrap().map(Result::unwrap).collect()
}

#[test]
fn f004_ac003_an_album_is_saved_as_android_words_it_and_its_removal_keeps_the_row() {
    let db = db();
    let album = page(CollectionKind::Album, "MPREdiscovery");
    save(&db, &album, true, 10).unwrap();
    assert!(is_saved(&read(&db).unwrap(), &album));
    let all = "SELECT subtitle, playlist_id, saved_at, changed_at, deleted FROM saved_albums";
    let line = json!("Album • Daft Punk • 2001");
    let id = json!("OLAK5uy_a");
    assert_eq!(
        rows(&db, all),
        [[line.clone(), id.clone(), json!(10), json!(10), json!(0)]]
    );
    save(&db, &album, false, 20).unwrap();
    assert!(!is_saved(&read(&db).unwrap(), &album));
    assert_eq!(rows(&db, all), [[line, id, json!(10), json!(20), json!(1)]]);
}

#[test]
fn f004_ac003_a_playlist_is_one_whichever_way_its_id_is_written() {
    let db = db();
    db.conn()
        .execute_batch(
            "INSERT INTO saved_playlists (id, title, saved_at, changed_at) VALUES ('VLPLa', 'From the phone', 1, 1)",
        )
        .unwrap();
    let list = page(CollectionKind::Playlist, "PLa");
    assert!(is_saved(&read(&db).unwrap(), &list));
    save(&db, &list, false, 5).unwrap();
    assert!(!is_saved(&read(&db).unwrap(), &list));
    save(&db, &list, true, 6).unwrap();
    assert_eq!(
        rows(
            &db,
            "SELECT id, title, changed_at, deleted FROM saved_playlists"
        ),
        [[json!("VLPLa"), json!("Discovery"), json!(6), json!(0)]]
    );
}

#[test]
fn f004_ac003_a_star_goes_on_top_of_the_phones_and_comes_off() {
    let db = db();
    let phone = r#"s:[{"id":"UCold","name":"Old","thumbnail":null,"at":3}]"#;
    db.conn()
        .execute(
            "INSERT INTO prefs (store, key, value, changed_at) VALUES ('artist_prefs', 'favorites', ?1, 1)",
            [phone],
        )
        .unwrap();
    assert!(star(&db, &artist("UCnew"), true, 9).unwrap());
    assert!(star(&db, &artist("UCnew"), true, 10).unwrap());
    let kept = rows(&db, "SELECT value, changed_at FROM prefs");
    let text = kept[0][0].as_str().unwrap().strip_prefix("s:").unwrap();
    assert_eq!(
        serde_json::from_str::<Value>(text).unwrap(),
        json!([
            {"id": "UCnew", "name": "Artist UCnew", "thumbnail": null, "at": 10},
            {"id": "UCold", "name": "Old", "thumbnail": null, "at": 3},
        ])
    );
    assert_eq!(kept[0][1], 10);
    star(&db, &artist("UCnew"), false, 11).unwrap();
    let starred = read(&db).unwrap().starred;
    assert_eq!(starred, ["UCold".to_owned()].into());
}

#[test]
fn f004_ac003_stars_that_cannot_be_read_are_not_written_over() {
    let db = db();
    db.conn()
        .execute_batch(
            "INSERT INTO prefs (store, key, value, changed_at) VALUES ('artist_prefs', 'favorites', 's:[{', 1)",
        )
        .unwrap();
    assert!(!star(&db, &artist("UCnew"), true, 9).unwrap());
    assert_eq!(
        rows(&db, "SELECT value, changed_at FROM prefs"),
        [[json!("s:[{"), json!(1)]]
    );
}

#[test]
fn f004_ac003_a_pin_goes_to_the_top_of_home_and_comes_off() {
    let db = db();
    pin(&db, "pin:album:a", "A", None, true, 1).unwrap();
    pin(&db, "pin:artist:b", "B", Some("https://b"), true, 2).unwrap();
    let order = "SELECT id, changed_at FROM home_layout WHERE deleted = 0 ORDER BY position";
    let (a, b) = (json!("pin:album:a"), json!("pin:artist:b"));
    assert_eq!(
        rows(&db, order),
        [[b.clone(), json!(2)], [a.clone(), json!(1)]]
    );
    // Android's `HomeSectionConfig`.
    let data = rows(
        &db,
        "SELECT data FROM home_layout WHERE id = 'pin:artist:b'",
    );
    assert_eq!(
        serde_json::from_str::<Value>(data[0][0].as_str().unwrap()).unwrap(),
        json!({"key": "pin:artist:b", "title": "B", "visible": true, "style": "LIST", "name": null,
            "art": "https://b", "tile": false})
    );
    pin(&db, "pin:artist:b", "B", None, false, 3).unwrap();
    assert_eq!(rows(&db, order), [[a.clone(), json!(1)]]);
    assert_eq!(read(&db).unwrap().pins, ["pin:album:a".to_owned()].into());
    pin(&db, "pin:album:a", "A", None, false, 4).unwrap();
    pin(&db, "pin:artist:b", "B", None, true, 5).unwrap();
    assert_eq!(rows(&db, order), [[b, json!(5)]]);
}

#[test]
fn f004_ac003_songs_join_the_end_of_an_own_playlist_once() {
    let mut db = db();
    let id = new_list(&db, "  Late night drive ", 1).unwrap();
    assert!(id.starts_with("prism:") && id.len() == 18, "{id}");
    let (a, b, c) = (
        song("aaaaaaaaaaa"),
        song("bbbbbbbbbbb"),
        song("ccccccccccc"),
    );
    let first = [a.clone(), b.clone(), a.clone()];
    assert_eq!(add_songs(&mut db, &id, &first, 2).unwrap(), Some(2));
    assert_eq!(
        add_songs(&mut db, &id, &[b.clone(), c.clone()], 3).unwrap(),
        Some(1)
    );
    // Nothing new: not a change.
    assert_eq!(
        add_songs(&mut db, &id, std::slice::from_ref(&c), 4).unwrap(),
        Some(0)
    );
    let page = own_page(&db, &id).unwrap().unwrap();
    assert_eq!(page.title, "Late night drive");
    assert_eq!(page.songs, [a, b, c]);
    assert_eq!(
        rows(&db, "SELECT updated_at, changed_at FROM playlists"),
        [[json!(3), json!(3)]]
    );
    let lists = read(&db).unwrap().lists;
    assert_eq!(
        (lists[0].title.as_str(), lists[0].songs),
        ("Late night drive", 3)
    );
}

#[test]
fn f004_ac003_no_songs_join_a_smart_a_removed_or_an_unknown_playlist() {
    let mut db = db();
    db.conn()
        .execute_batch(
            "INSERT INTO playlists (id, title, smart_json, created_at, updated_at, changed_at, deleted) VALUES \
             ('prism:smart', 'Smart', '{}', 1, 1, 1, 0), ('prism:gone', 'Gone', NULL, 1, 1, 1, 1)",
        )
        .unwrap();
    for id in ["prism:smart", "prism:gone", "prism:none"] {
        let added = add_songs(&mut db, id, &[song("aaaaaaaaaaa")], 2).unwrap();
        assert_eq!(added, None, "{id}");
    }
    assert_eq!(read(&db).unwrap(), Library::default());
    assert_eq!(own_page(&db, "prism:gone").unwrap(), None);
}

#[test]
fn f004_ac004_the_artists_seen_last_are_kept() {
    let db = db();
    for i in 0..=KEEP_ARTISTS {
        keep_artist(&db, &artist(&format!("UC{i}")), i as i64).unwrap();
    }
    assert_eq!(kept_artist(&db, "UC0").unwrap(), None);
    assert_eq!(kept_artist(&db, "UC1").unwrap(), Some(artist("UC1")));
}

#[test]
fn f003_ac003_an_own_playlists_songs_are_moved_and_taken_out_and_the_rest_keep_their_order() {
    let mut db = db();
    let id = new_list(&db, "Drive", 1).unwrap();
    let all = ["aaaaaaaaaaa", "bbbbbbbbbbb", "ccccccccccc", "ddddddddddd"];
    add_songs(&mut db, &id, &all.map(song), 2).unwrap();
    let order = |db: &Db| {
        let page = own_page(db, &id).unwrap().unwrap();
        let first = page.songs.iter().map(|s| s.id.chars().next().unwrap());
        first.collect::<String>()
    };
    assert!(move_song(&mut db, &id, all[3], Some(all[1]), 3).unwrap());
    assert_eq!(order(&db), "adbc");
    assert!(move_song(&mut db, &id, all[0], None, 4).unwrap());
    assert_eq!(order(&db), "dbca");
    // Before itself, or one that isn't in it: nothing moves.
    move_song(&mut db, &id, all[1], Some(all[1]), 5).unwrap();
    move_song(&mut db, &id, "eeeeeeeeeee", Some(all[1]), 5).unwrap();
    assert_eq!(order(&db), "dbca");
    assert!(remove_song(&mut db, &id, all[1], 6).unwrap());
    assert_eq!(order(&db), "dca");
    let stamps = "SELECT updated_at, changed_at FROM playlists";
    assert_eq!(rows(&db, stamps), [[json!(6), json!(6)]]);
    assert!(!remove_song(&mut db, "prism:none", all[0], 7).unwrap());
    assert!(!move_song(&mut db, "prism:none", all[0], None, 7).unwrap());
}

#[test]
fn f003_ac003_a_blank_name_leaves_the_one_a_playlist_has() {
    let db = db();
    let id = new_list(&db, "Drive", 1).unwrap();
    assert!(edit_list(&db, &id, Some("  "), Some(" For the road "), 2).unwrap());
    assert_eq!(
        rows(&db, "SELECT title, description, changed_at FROM playlists"),
        [[json!("Drive"), json!("For the road"), json!(2)]]
    );
    let long = "é".repeat(500);
    edit_list(&db, &id, Some(&long), None, 3).unwrap();
    let title = own_page(&db, &id).unwrap().unwrap().title;
    assert_eq!(title.chars().count(), prism_core::library::LONGEST_NAME);
    assert!(delete_list(&db, &id, 4).unwrap());
    // It is gone: a change that comes late does nothing.
    assert!(!edit_list(&db, &id, Some("Back"), None, 5).unwrap());
    assert!(!delete_list(&db, &id, 5).unwrap());
    let kept = rows(&db, "SELECT changed_at, deleted FROM playlists");
    assert_eq!(kept, [[json!(4), json!(1)]]);
}

#[test]
fn f003_ac003_dislikes_that_cannot_be_read_are_not_written_over() {
    let db = db();
    db.conn()
        .execute_batch(
            "INSERT INTO prefs (store, key, value, changed_at) VALUES ('dislikes', 'ids', 'ss:[', 1)",
        )
        .unwrap();
    assert!(!dislike(&db, "aaaaaaaaaaa", true, 2).unwrap());
    let kept = rows(&db, "SELECT value, changed_at FROM prefs");
    assert_eq!(kept, [[json!("ss:["), json!(1)]]);
    assert!(!dislike(&db, "local:1", true, 2).unwrap(), "not YouTube's");
}
