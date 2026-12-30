//! Port of Android's `TasteRepository.searchTaste` (`Taste.kt`): the artists and songs the listener knows, for leaning
//! search their way. A year of plays, liked songs and starred artists. And the artists of the
//! account's library.

use crate::db::{Db, DbError};
use crate::my_library;
use crate::sync::bundle::{ArtistRef, BringSong};
use crate::sync::merge::{UNKNOWN_ARTIST, artists_of, favorites};
use crate::ytm::model::BrowseItem;
use crate::ytm::search_rank::KnownArtist;
use rusqlite::{Row, params};
use std::collections::{HashMap, HashSet};

const YEAR_MS: i64 = 365 * 86_400_000;

/// `tasteTopArtists` (`Database.kt`): the id most of an artist's songs have stands for the name.
const TOP_ARTISTS: &str = "SELECT name, SUM(n), \
    substr(MAX(CASE WHEN id IS NOT NULL THEN printf('%06d%010d', k, n) || id END), 17) \
    FROM (SELECT s.primary_artist AS name, s.artist_id AS id, COUNT(*) AS n, COUNT(DISTINCT p.song_id) AS k, \
          SUM(p.played_ms) AS ms FROM plays p JOIN songs s ON s.id = p.song_id \
          WHERE p.played_at BETWEEN ?1 AND ?2 AND p.excluded = 0 AND p.deleted = 0 AND s.primary_artist != '' \
          GROUP BY s.primary_artist, s.artist_id) \
    GROUP BY name ORDER BY SUM(ms) DESC LIMIT 300";
/// `tasteTopSongs`.
const TOP_SONGS: &str = "SELECT p.song_id, COUNT(*) AS n, s.artist_name, s.primary_artist \
    FROM plays p JOIN songs s ON s.id = p.song_id \
    WHERE p.played_at BETWEEN ?1 AND ?2 AND p.excluded = 0 AND p.deleted = 0 \
    GROUP BY p.song_id ORDER BY SUM(p.played_ms) DESC, n DESC LIMIT 500";
const LIKED: &str = "SELECT s.id, s.artist_name, s.artist_id, s.artists_json \
    FROM likes l JOIN songs s ON s.id = l.song_id WHERE l.deleted = 0 ORDER BY l.liked_at DESC";
/// `SongDao.recentFlow`.
const RECENT: &str = "SELECT s.id, s.artist_name, s.artist_id, s.artists_json \
    FROM plays p JOIN songs s ON s.id = p.song_id WHERE p.deleted = 0 \
    GROUP BY s.id ORDER BY MAX(p.played_at) DESC LIMIT 40";

/// The artists of a row of [LIKED] or [RECENT].
fn artists(r: &Row) -> rusqlite::Result<Vec<ArtistRef>> {
    Ok(artists_of(&BringSong {
        id: r.get(0)?,
        artist_name: r.get(1)?,
        artist_id: r.get(2)?,
        artists_json: r.get(3)?,
        ..BringSong::default()
    }))
}

/// How well something played or liked `n` times is known; from `most` on, fully.
fn known_by(n: f64, most: f64) -> f64 {
    0.5 + 0.5 * ((1.0 + n).ln() / (1.0 + most).ln()).min(1.0)
}

/// Artists by name, with how often they were played and their id.
#[derive(Default)]
struct Counts {
    order: Vec<(String, f64, Option<String>)>,
    at: HashMap<String, usize>,
}

impl Counts {
    fn add(&mut self, name: &str, n: f64, id: Option<String>) {
        let name = name.trim();
        if name.is_empty() {
            return;
        }
        let i = *self.at.entry(name.into()).or_insert_with(|| {
            self.order.push((name.into(), 0.0, None));
            self.order.len() - 1
        });
        let (_, count, known) = &mut self.order[i];
        *count += n;
        if known.is_none() {
            *known = id;
        }
    }
}

/// What [crate::ytm::search_rank::Taste] is made of: the artists, and how well each song is known by its id.
pub fn known(db: &Db, now_ms: i64) -> Result<(Vec<KnownArtist>, HashMap<String, f64>), DbError> {
    let year = params![now_ms - YEAR_MS, now_ms];
    let mut counts = Counts::default();
    let mut songs = HashMap::new();

    let mut q = db.conn().prepare_cached(TOP_ARTISTS)?;
    let mut rows = q.query(year)?;
    while let Some(r) = rows.next()? {
        counts.add(&r.get::<_, String>(0)?, r.get(1)?, r.get(2)?);
    }
    let mut q = db.conn().prepare_cached(TOP_SONGS)?;
    let mut rows = q.query(year)?;
    let mut place = 0;
    while let Some(r) = rows.next()? {
        let plays: f64 = r.get(1)?;
        songs.insert(r.get(0)?, known_by(plays, 30.0));
        // The artists featured on it count a little; Android reads them from the first 300 songs.
        if place < 300 {
            let (all, primary): (String, String) = (r.get(2)?, r.get(3)?);
            let main = main_artist(&all, &primary);
            let rest = all.strip_prefix(main).unwrap_or(&all);
            for name in rest.strip_prefix(", ").unwrap_or(rest).split(", ") {
                counts.add(name, plays * 0.4, None);
            }
        }
        place += 1;
    }
    let mut q = db.conn().prepare_cached(LIKED)?;
    let mut rows = q.query([])?;
    while let Some(r) = rows.next()? {
        for (i, a) in artists(r)?.into_iter().enumerate() {
            match i {
                0 => counts.add(&a.name, 2.0, r.get(2)?),
                _ => counts.add(&a.name, 0.8, None),
            }
        }
    }
    let mut q = db
        .conn()
        .prepare_cached("SELECT song_id FROM likes WHERE deleted = 0")?;
    let mut rows = q.query([])?;
    while let Some(r) = rows.next()? {
        let how = songs.entry(r.get(0)?).or_insert(0.0);
        *how = f64::max(*how, 0.8);
    }

    let mut artists: Vec<KnownArtist> = counts
        .order
        .into_iter()
        .map(|(name, n, id)| KnownArtist {
            id,
            name,
            thumbnail: None,
            familiarity: known_by(n, 60.0),
        })
        .collect();
    let library = my_library::account(db)?;
    let mine = my_library::artists_from(&library.liked).into_iter();
    artists.extend(
        library
            .artists
            .iter()
            .cloned()
            .chain(mine)
            .map(|a| KnownArtist {
                id: Some(a.id().to_owned()),
                name: a.title().to_owned(),
                thumbnail: a.thumbnail().map(str::to_owned),
                familiarity: 0.7,
            }),
    );
    for song in library.liked {
        let how = songs.entry(song.id).or_insert(0.0);
        *how = f64::max(*how, 0.8);
    }
    // Starred artists are known best.
    artists.extend(favorites(db)?.into_iter().map(|f| KnownArtist {
        id: Some(f.id),
        name: f.name,
        thumbnail: f.thumbnail,
        familiarity: 1.0,
    }));
    Ok((artists, songs))
}

/// `SongPlays.mainArtist`.
fn main_artist<'a>(all: &'a str, primary: &'a str) -> &'a str {
    match primary.trim().is_empty() {
        false => primary,
        true if all == UNKNOWN_ARTIST => "",
        true => all.split(", ").next().unwrap_or(""),
    }
}

/// `rememberYourArtists` (`SearchLanding.kt`): the starred artists, then the ones played lately; 16 at most.
pub fn your_artists(db: &Db) -> Result<Vec<BrowseItem>, DbError> {
    let mut all: Vec<(String, String, Option<String>)> = favorites(db)?
        .into_iter()
        .map(|f| (f.id, f.name, f.thumbnail))
        .collect();
    let mut q = db.conn().prepare_cached(RECENT)?;
    let mut rows = q.query([])?;
    while let Some(r) = rows.next()? {
        if let Some(ArtistRef { name, id: Some(id) }) = artists(r)?.into_iter().next() {
            all.push((id, name, None));
        }
    }
    let mut seen = HashSet::new();
    Ok(all
        .into_iter()
        .filter(|(id, ..)| seen.insert(id.clone()))
        .take(16)
        .map(|(id, title, thumbnail)| BrowseItem::Artist {
            id,
            title,
            subtitle: "Artist".into(),
            thumbnail,
        })
        .collect())
}
