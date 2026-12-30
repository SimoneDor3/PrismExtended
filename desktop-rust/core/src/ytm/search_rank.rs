//! Port of Android's `SearchRank.kt`: ranks the results of YouTube Music's per-kind searches. Its own mixed search leans
//! on whatever is trending, so Prism asks for songs, albums, artists, playlists and videos separately and judges how well
//! each matches what was typed, and how well it fits what the listener plays ([Taste]).
//!
//! Left out: live streams, which don't play on the PC.

use crate::ytm::model::{ArtistRef, BrowseItem, Song};
use crate::ytm::parser::count;
use crate::ytm::req::SearchFilter;
use icu_normalizer::DecomposingNormalizerBorrowed as Decomposed;
use regex::Regex;
use std::collections::{HashMap, HashSet};
use std::sync::LazyLock;

/// "Top results": the single best match, then each kind of result, best-matching kind first.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct TopSearch {
    pub top: Option<BrowseItem>,
    pub sections: Vec<Section>,
}

pub type Section = (SearchFilter, Vec<BrowseItem>);

/// An artist the listener knows, with how much (0 to 1).
#[derive(Debug, Clone, PartialEq)]
pub struct KnownArtist {
    pub id: Option<String>,
    pub name: String,
    pub thumbnail: Option<String>,
    pub familiarity: f64,
}

/// An artist as [predict] compares it: its name normalised, and its initials (`None` for a single word).
struct Named {
    artist: KnownArtist,
    norm: String,
    initials: Option<String>,
}

impl Named {
    fn fits(&self, q: &str) -> bool {
        let long = q.chars().count();
        let word = || self.norm.split(' ').any(|w| w.starts_with(q));
        let initials = || self.initials.as_ref().is_some_and(|i| i.starts_with(q));
        self.norm != q
            && (self.norm.starts_with(q)
                || long >= 3 && word()
                || long >= 2 && !q.contains(' ') && initials())
    }
}

/// What the listener plays, for leaning results their way: "A Day" should find A Day to Remember for someone who plays
/// them, before an EP of that name.
#[derive(Default)]
pub struct Taste {
    /// Best known first, each name once.
    artists: Vec<Named>,
    by_name: HashMap<String, f64>,
    songs: HashMap<String, f64>,
}

impl Taste {
    /// `songs`: how well each is known, by its id.
    pub fn new(artists: Vec<KnownArtist>, songs: HashMap<String, f64>) -> Taste {
        let mut artists: Vec<Named> = artists
            .into_iter()
            .map(|artist| Named {
                norm: norm(&artist.name),
                initials: initials(&artist.name),
                artist,
            })
            .collect();
        // Among equals the one named first leads; a name is placed by its first mention, as Kotlin's groupBy does.
        let mut place: HashMap<String, usize> = HashMap::new();
        for (i, a) in artists.iter().enumerate() {
            place.entry(a.norm.clone()).or_insert(i);
        }
        artists.sort_by(|a, b| {
            let known = b.artist.familiarity.total_cmp(&a.artist.familiarity);
            known.then_with(|| place[&a.norm].cmp(&place[&b.norm]))
        });
        let mut by_name = HashMap::new();
        artists.retain(|a| {
            let new = !by_name.contains_key(&a.norm);
            if new {
                by_name.insert(a.norm.clone(), a.artist.familiarity);
            }
            new
        });
        Taste {
            artists,
            by_name,
            songs,
        }
    }

    fn artist(&self, name: &str) -> f64 {
        self.by_name.get(&norm(name)).copied().unwrap_or(0.0)
    }
}

/// How far a result the listener knows well can climb past a closer match they don't.
const TASTE_BOOST: f64 = 0.45;
/// How strongly YouTube's own "Top result" card counts: above a near match or a literal title from someone unknown; a
/// match from an artist the listener plays can still climb past it.
const CARD_PRIOR: f64 = 0.95;
/// From this many plays, a song is one people mean when they type its title.
const KNOWN_SONG: u64 = 1_000_000;
/// From this many, a hit: it outranks a card that doesn't even name it.
const HIT_SONG: u64 = 50_000_000;
/// From this many, a song outranks another artist's soundtrack, cover or tribute collection of its title.
const COLLECTION_HIT: u64 = 20_000_000;
/// From this many, it outranks another artist's album of its title that came out this year or last ("africa": a new
/// album by someone unknown, against Toto's Africa). Not an older one, however big the song.
const BIG_HIT: u64 = 100_000_000;
/// An artist only called what was typed doesn't take the top from a song far better known ("roar"). Monthly listeners
/// against all-time plays, so the song has to be played this many times the artist's audience.
const SONG_OVER_ARTIST: u64 = 30;

fn regex(pattern: &str) -> Regex {
    Regex::new(pattern).expect("a fixed pattern")
}

static NOT_WORDS: LazyLock<Regex> = LazyLock::new(|| regex(r"[^\p{L}\p{N} &]"));
static BRACKETED: LazyLock<Regex> = LazyLock::new(|| regex(r"\s*[(\[].*?[)\]]"));
static DASH_TAIL: LazyLock<Regex> = LazyLock::new(|| regex(r"\s+-\s+.*$"));
static TITLE_TAILS: LazyLock<Regex> = LazyLock::new(|| regex(r"[(\[][^)\]]*[)\]]|\s-\s.*$"));
/// "ft. Billy Ray Cyrus" at the end of a title, without brackets.
static OPEN_FEAT: LazyLock<Regex> =
    LazyLock::new(|| regex(r"(?i)\s+(?:(?:ft|feat)(?:\.|\s)|featuring\s).*$"));
static FEAT_BRACKET: LazyLock<Regex> =
    LazyLock::new(|| regex(r"(?i)[(\[]\s*(?:feat\.?|ft\.?|featuring)\s+([^)\]]+)[)\]]"));
static FEAT_SPLIT: LazyLock<Regex> = LazyLock::new(|| regex(r"(?i)\s*(?:,|&|\band\b)\s*"));
/// Words that make a version something other than the song: karaoke, covers, sped-up edits, flips…
static KNOCKOFF: LazyLock<Regex> = LazyLock::new(|| {
    regex(
        r"\b(instrumental|karaoke|cover|tribute|sped up|slowed|nightcore|8d|lofi|lo fi|piano version|made famous|flip|remix|mashup|bootleg)\b",
    )
});
/// Collections of other people's songs: a film's soundtrack, a cast recording, covers, a tribute, karaoke.
static COLLECTION: LazyLock<Regex> = LazyLock::new(|| {
    regex(
        r"\b(soundtrack|ost|music from|original cast|cast recording|tribute|covers?|karaoke|made famous|instrumental)\b",
    )
});
/// Lower case, no accents or punctuation, "&" as "and", single spaces.
pub fn norm(s: &str) -> String {
    let lower = s.to_lowercase();
    let apart = Decomposed::new_nfd().normalize(&lower);
    // What isn't a letter or a number goes without leaving a gap: "AC/DC" is "acdc". So does every combining mark.
    let words = NOT_WORDS.replace_all(&apart, "").replace('&', " and ");
    words.split_whitespace().collect::<Vec<_>>().join(" ")
}

/// "1989 (Taylor's Version)" and "Song - Remastered 2011" match "1989" and "Song".
fn core(title: &str) -> String {
    let bare = BRACKETED.replace_all(title, "");
    norm(&DASH_TAIL.replace_all(&bare, ""))
}

/// The artists that a title names in its "(feat. …)", normalised.
fn featured(title: &str) -> Vec<String> {
    FEAT_BRACKET
        .captures_iter(title)
        .flat_map(|c| {
            let names = FEAT_SPLIT.split(c.get(1).map_or("", |m| m.as_str()));
            names.map(norm).collect::<Vec<_>>()
        })
        .filter(|n| n.chars().count() >= 2)
        .collect()
}

/// "A Day To Remember" is "adtr"; `None` for a single word (its initial is no abbreviation).
fn initials(name: &str) -> Option<String> {
    let core = core(name);
    core.contains(' ')
        .then(|| core.split(' ').filter_map(|w| w.chars().next()).collect())
}

/// Whether [title]'s brackets or " - …" tail say it is a version that the query `q` (normalised) doesn't ask for.
fn is_knockoff(title: &str, q: &str) -> bool {
    let tails: Vec<String> = TITLE_TAILS
        .find_iter(title)
        .map(|m| norm(m.as_str()))
        .collect();
    let asked: HashSet<&str> = q.split(' ').collect();
    KNOCKOFF
        .find_iter(&tails.join(" "))
        .any(|m| m.as_str().split(' ').any(|w| !asked.contains(w)))
}

/// 0 to 1: how well [title] (with [extra], such as the artist) matches the query.
pub fn matches(query: &str, title: &str, extra: &str) -> f64 {
    let q = norm(query);
    if q.is_empty() {
        return 0.0;
    }
    let t = norm(title);
    if t == q {
        return 1.0;
    }
    let bare = core(title);
    // "After Hours (Instrumental)" by a cover act isn't the After Hours that was meant.
    if bare == q {
        return if is_knockoff(title, &q) { 0.7 } else { 0.97 };
    }
    let typed: Vec<&str> = q.split(' ').collect();
    let all = norm(&format!("{title} {extra}"));
    let all: HashSet<&str> = all.split(' ').collect();
    // Title and artist typed together ("do i wanna know arctic monkeys").
    if typed.iter().all(|w| all.contains(w)) && bare.split(' ').all(|w| typed.contains(&w)) {
        return 0.95;
    }
    // An abbreviation: "adtr" is A Day To Remember. Exact titles above still win (an artist really called "NF"); a song
    // by the abbreviated artist counts for something too.
    if initials(title).is_some_and(|i| i == q) {
        return 0.9;
    }
    if t.starts_with(&q) {
        return 0.75;
    }
    if typed.iter().all(|w| all.iter().any(|a| a.starts_with(w))) {
        return 0.6;
    }
    let mut parts = extra
        .split(" • ")
        .flat_map(|p| p.split(", "))
        .flat_map(|p| p.split(" & "));
    if parts.any(|p| initials(p).is_some_and(|i| i == q)) {
        return 0.55;
    }
    if t.contains(&q) { 0.45 } else { 0.2 }
}

/// "444M monthly audience", "3.55K subscribers", "월간 시청자 7250만명": the number in an artist's subtitle.
fn audience(subtitle: &str) -> u64 {
    count(
        subtitle
            .split_once(" • ")
            .map_or(subtitle, |(_, rest)| rest),
    )
}

/// 0 to 1: how much the listener plays `item`, or its artist.
fn familiarity(item: &BrowseItem, taste: &Taste) -> f64 {
    let most =
        |names: &mut dyn Iterator<Item = &str>| names.map(|n| taste.artist(n)).fold(0.0, f64::max);
    match item {
        BrowseItem::Artist { title, .. } => taste.artist(title),
        BrowseItem::Song { song, .. } => {
            let itself = taste.songs.get(&song.id).copied().unwrap_or(0.0);
            itself.max(0.6 * most(&mut song.artists.iter().map(|a| a.name.as_str())))
        }
        // "Album • A Day to Remember • 2009"
        BrowseItem::Album { subtitle, .. } => 0.7 * most(&mut subtitle.split(" • ")),
        _ => 0.0,
    }
}

/// How strongly each kind of result answers an exact match.
fn weight(item: &BrowseItem) -> f64 {
    match item {
        BrowseItem::Artist { subtitle, .. } if audience(subtitle) >= 1_000_000 => 1.0,
        BrowseItem::Artist { .. } => 0.8,
        BrowseItem::Album { subtitle, .. } if subtitle.starts_with("Single") => 0.8,
        BrowseItem::Album { .. } => 0.93,
        BrowseItem::Song { song, .. } if song.is_video => 0.72,
        BrowseItem::Song { .. } => 0.86,
        BrowseItem::Playlist { .. } => 0.62,
        BrowseItem::Podcast { .. } | BrowseItem::Mood { .. } => 0.5,
    }
}

/// How well `item`, at `position` of its kind's results, answers the query for this listener.
pub fn score(query: &str, item: &BrowseItem, position: usize, taste: &Taste) -> f64 {
    let m = matches(query, item.title(), &item.subtitle());
    let known = if m >= 0.6 {
        familiarity(item, taste)
    } else {
        0.0
    };
    // An artist the listener plays counts as a big one, whatever YouTube says of their audience.
    let w = match item {
        BrowseItem::Artist { .. } if known > 0.0 => 1.0,
        _ => weight(item),
    };
    // YouTube's own order within each kind stands in for popularity (a cover album ranks below the original).
    let base = m * w - position as f64 * 0.08;
    if known <= 0.0 {
        return base;
    }
    // What the listener plays climbs, but only when it really answers what was typed: "a day" in "A Day to Remember";
    // half a word ("halo" of "Halocene") only nudges it.
    let whole_words = || {
        let title = norm(item.title());
        let title: HashSet<&str> = title.split(' ').collect();
        norm(query).split(' ').all(|w| title.contains(w))
    };
    let fit = if m >= 0.95 || whole_words() { 1.0 } else { 0.2 };
    base + TASTE_BOOST * known * fit
}

/// Artists the listener plays whose name starts with every word typed, for when YouTube's artist search leaves them out.
fn known_artists(query: &str, taste: &Taste) -> Vec<BrowseItem> {
    let q = norm(query);
    // Too short to mean one artist ("the" starts half the library).
    if q.chars().count() < 4 {
        return Vec::new();
    }
    let begins = format!("{q} ");
    let fits =
        |a: &&Named| a.artist.familiarity >= 0.5 && (a.norm == q || a.norm.starts_with(&begins));
    let shown = |a: &Named| {
        Some(BrowseItem::Artist {
            id: a.artist.id.clone()?,
            title: a.artist.name.clone(),
            subtitle: "Artist".into(),
            thumbnail: a.artist.thumbnail.clone(),
        })
    };
    let artists = taste.artists.iter().filter(fits);
    artists.filter_map(shown).take(2).collect()
}

/// Completions from the listener's own world, while typing: recent searches and known artists that start with what is
/// typed (or whose initials it is, "adt" for A Day To Remember), best known first.
pub fn predict(query: &str, taste: &Taste, recents: &[String], limit: usize) -> Vec<String> {
    let q = norm(query);
    if q.is_empty() {
        return Vec::new();
    }
    let recents = recents.iter().map(|r| (r, norm(r)));
    let recents = recents.filter(|(_, n)| n.starts_with(&q) && *n != q);
    let artists = taste.artists.iter().filter(|a| a.fits(&q));
    let artists = artists.map(|a| (&a.artist.name, a.norm.clone()));
    let mut seen = HashSet::new();
    recents
        .chain(artists)
        .filter(|(_, n)| seen.insert(n.clone()))
        .map(|(name, _)| name.clone())
        .take(limit)
        .collect()
}

fn song_of(item: &BrowseItem) -> Option<(&Song, Option<u64>)> {
    match item {
        BrowseItem::Song { song, plays } => Some((song, *plays)),
        _ => None,
    }
}

fn plays(item: &BrowseItem) -> Option<u64> {
    song_of(item)?.1
}

pub(crate) fn main_artist(song: &Song) -> &str {
    song.artists.first().map_or("", |a| &a.name)
}

/// The first of the largest, as Kotlin's `maxBy` (Rust's gives the last).
fn first_max<T>(items: impl Iterator<Item = T>, of: impl Fn(&T) -> f64) -> Option<T> {
    items.reduce(|best, x| if of(&x) > of(&best) { x } else { best })
}

fn distinct(items: impl Iterator<Item = BrowseItem>) -> Vec<BrowseItem> {
    let mut seen = HashSet::new();
    items.filter(|i| seen.insert(i.id().to_owned())).collect()
}

fn row(rows: &[Section], kind: SearchFilter) -> &[BrowseItem] {
    rows.iter()
        .find(|(f, _)| *f == kind)
        .map_or(&[], |(_, items)| items)
}

/// Changes the row of `kind`, or adds one at the end.
fn with_row(
    rows: &mut Vec<Section>,
    kind: SearchFilter,
    change: impl FnOnce(&mut Vec<BrowseItem>),
) {
    match rows.iter_mut().find(|(f, _)| *f == kind) {
        Some((_, items)) => change(items),
        None => {
            let mut items = Vec::new();
            change(&mut items);
            rows.push((kind, items));
        }
    }
}

/// A song or video of exactly the title typed, not a karaoke or cover version of it.
fn is_exact_song(q: &str, item: &BrowseItem) -> bool {
    song_of(item).is_some_and(|(s, _)| core(&s.title) == q && !is_knockoff(&s.title, q))
}

/// A title several artists share ("upside down"): those songs most played first, each taking a place one of them held,
/// the rest of the row as YouTube had it. YouTube's own order leans on what's trending; the song most people mean is the
/// one most people play.
fn by_plays(q: &str, items: &mut [BrowseItem]) {
    let shared = |i: &usize| plays(&items[*i]).is_some() && is_exact_song(q, &items[*i]);
    let slots: Vec<usize> = (0..items.len()).filter(shared).collect();
    let mut ordered: Vec<BrowseItem> = slots.iter().map(|i| items[*i].clone()).collect();
    ordered.sort_by_key(|i| std::cmp::Reverse(plays(i)));
    for (slot, item) in slots.into_iter().zip(ordered) {
        items[slot] = item;
    }
}

/// Whether YouTube's card stands against `hit`, the most played song of exactly the title typed. A song card holds when
/// it's that song's artist, or played nearly as often; a card of another kind when it names exactly what was typed, or
/// `hit` isn't a hit.
fn card_holds(
    q: &str,
    card: &BrowseItem,
    card_plays: Option<u64>,
    hit: Option<&BrowseItem>,
    year: u32,
) -> bool {
    let Some((hit, Some(heard))) = hit.and_then(song_of) else {
        return true;
    };
    if heard < KNOWN_SONG {
        return true;
    }
    if let Some((song, _)) = song_of(card) {
        let artist = main_artist(hit);
        let same = |name: &str| norm(name) == norm(artist);
        return !artist.trim().is_empty() && song.artists.iter().any(|a| same(&a.name))
            || card_plays.unwrap_or(0).saturating_mul(3) >= heard.saturating_mul(2);
    }
    !yields_to(card, hit, heard, year) && (matches(q, card.title(), "") >= 0.97 || heard < HIT_SONG)
}

/// The year in an album's subtitle ("Album • Buddy DML • 2026") is this year or last.
fn is_new(subtitle: &str, year: u32) -> bool {
    let is_year = |p: &&str| p.len() == 4 && p.bytes().all(|b| b.is_ascii_digit());
    let mut parts = subtitle.rsplit(" • ").map(str::trim);
    let came = parts.find(is_year).and_then(|y| y.parse::<u32>().ok());
    came.is_some_and(|y| y + 1 >= year)
}

/// Another artist's album or playlist of the title that gives way to `hit`, played `heard` times: a collection of other
/// people's songs ("yesterday": the film's soundtrack, against The Beatles' Yesterday), or a new album against a big
/// song. The hit's own album stands.
fn yields_to(item: &BrowseItem, hit: &Song, heard: u64, year: u32) -> bool {
    let album = matches!(item, BrowseItem::Album { .. });
    if !album && !matches!(item, BrowseItem::Playlist { .. }) {
        return false;
    }
    let (subtitle, artist) = (item.subtitle(), main_artist(hit));
    if !norm(artist).is_empty() && subtitle.split(" • ").any(|p| norm(p) == norm(artist)) {
        return false;
    }
    let collection = || COLLECTION.is_match(&norm(&format!("{} {subtitle}", item.title())));
    heard >= BIG_HIT && album && is_new(&subtitle, year) || heard >= COLLECTION_HIT && collection()
}

/// The section YouTube's card belongs in.
fn kind_of(item: &BrowseItem) -> Option<SearchFilter> {
    Some(match item {
        BrowseItem::Artist { .. } => SearchFilter::Artists,
        BrowseItem::Album { .. } => SearchFilter::Albums,
        BrowseItem::Playlist { .. } => SearchFilter::Playlists,
        BrowseItem::Song { song, .. } if song.is_video => SearchFilter::Videos,
        BrowseItem::Song { .. } => SearchFilter::Songs,
        BrowseItem::Podcast { .. } | BrowseItem::Mood { .. } => return None,
    })
}

/// The song of a music video: the same title by one of its artists, whom the song may name only in its "(feat. …)"
/// (Starboy's "Soco" credits Wizkid there), while the video may end in an open "ft. …" (I320).
fn song_of_video<'a>(video: &Song, songs: &'a [BrowseItem]) -> Option<&'a BrowseItem> {
    let title = core(&OPEN_FEAT.replace(&video.title, ""));
    let names: Vec<String> = video.artists.iter().map(|a| norm(&a.name)).collect();
    let by = |name: &String| !name.is_empty() && names.contains(name);
    let id = |a: &ArtistRef| a.id.clone().filter(|id| !id.trim().is_empty());
    let ids: Vec<String> = video.artists.iter().filter_map(id).collect();
    let its = |s: &Song| {
        core(&s.title) == title
            && (s
                .artists
                .iter()
                .any(|a| by(&norm(&a.name)) || id(a).is_some_and(|i| ids.contains(&i)))
                || featured(&s.title).iter().any(by))
    };
    songs
        .iter()
        .find(|i| song_of(i).is_some_and(|(s, _)| its(s)))
}

/// `song` is its album's title track and the query names exactly that ("after hours").
pub fn names_its_album(query: &str, song: &Song) -> bool {
    song.album.as_ref().is_some_and(|album| {
        let title = core(&album.title);
        title == core(&song.title) && title == norm(query)
    })
}

/// `album` becomes the top result; the song that was there leads the songs instead.
pub fn with_album_on_top(mut r: TopSearch, album: BrowseItem) -> TopSearch {
    for (_, items) in &mut r.sections {
        items.retain(|i| i.id() != album.id());
    }
    if let Some(song) = r.top.replace(album).filter(|t| song_of(t).is_some()) {
        match r
            .sections
            .iter_mut()
            .find(|(f, _)| *f == SearchFilter::Songs)
        {
            Some((_, songs)) => songs.insert(0, song),
            None => r.sections.insert(0, (SearchFilter::Songs, vec![song])),
        }
    }
    r.sections.retain(|(_, items)| !items.is_empty());
    r
}

/// Ranks `rows`, one for each kind asked for. `card`: YouTube's own top result, and `page_songs` the songs on its page.
/// `year`: this one, for how new an album is.
pub fn rank(
    query: &str,
    mut rows: Vec<Section>,
    taste: &Taste,
    card: Option<BrowseItem>,
    page_songs: Vec<BrowseItem>,
    year: u32,
) -> TopSearch {
    let q = norm(query);
    // Songs of exactly the title typed that YouTube's song search left out but its unfiltered page shows join the songs,
    // at the end ([by_plays] then gives the most played the first place one of them holds).
    let songs = row(&rows, SearchFilter::Songs);
    let left_out = distinct(page_songs.into_iter().filter(|s| {
        is_exact_song(&q, s)
            && plays(s).unwrap_or(0) >= KNOWN_SONG
            && songs.iter().all(|x| x.id() != s.id())
    }));
    if !left_out.is_empty() {
        with_row(&mut rows, SearchFilter::Songs, |r| r.extend(left_out));
    }

    let songs: Vec<BrowseItem> = row(&rows, SearchFilter::Songs).to_vec();
    // A music video as the card gives way to the song itself when the song results have it: most searches are for the
    // music.
    let video = card.as_ref().and_then(song_of).map(|(s, _)| s);
    let as_song = video
        .filter(|v| v.is_video)
        .and_then(|v| song_of_video(v, &songs));
    // The most played song of exactly this title, as YouTube's song search shows them.
    let exact = songs
        .iter()
        .filter(|s| plays(s).is_some() && is_exact_song(&q, s));
    let hit = first_max(exact, |s| plays(s).unwrap_or(0) as f64);

    let trusted = as_song.or(card.as_ref()).filter(|c| {
        let in_row = songs.iter().find(|s| s.id() == c.id()).and_then(plays);
        // YouTube's card, signed out, is sometimes a knock-off: a version the query didn't ask for gets no head start.
        !is_knockoff(c.title(), &q) && card_holds(&q, c, in_row.or(plays(c)), hit, year)
    });

    // The listener's own artists lead YouTube's when they fit and are missing from them.
    let mut known = known_artists(query, taste);
    if !known.is_empty() {
        with_row(&mut rows, SearchFilter::Artists, |r| {
            known.retain(|k| {
                r.iter()
                    .all(|i| i.id() != k.id() && norm(i.title()) != norm(k.title()))
            });
            r.splice(0..0, known);
        });
    }
    // YouTube's card also leads its own kind's row: its per-kind search sometimes leaves it out, or low down.
    if let Some((c, kind)) = trusted.and_then(|c| Some((c, kind_of(c)?))) {
        with_row(&mut rows, kind, |r| {
            r.retain(|i| i.id() != c.id());
            r.insert(0, c.clone());
        });
    }
    let is_card = |i: &BrowseItem| trusted.is_some_and(|c| c.id() == i.id());

    let mut scored: Vec<(SearchFilter, Vec<(BrowseItem, f64)>)> = Vec::new();
    for (kind, items) in rows {
        let mut items = distinct(items.into_iter());
        if matches!(kind, SearchFilter::Songs | SearchFilter::Videos) {
            // The card, when it holds, stays first.
            let card = usize::from(items.first().is_some_and(is_card));
            by_plays(&q, &mut items[card..]);
        }
        items.truncate(match kind {
            SearchFilter::Albums | SearchFilter::Playlists => 8,
            _ => 6,
        });
        let items: Vec<_> = items
            .into_iter()
            .enumerate()
            .map(|(at, item)| {
                // The card sits first in its row by Prism's doing, so it's scored as YouTube's first, at least at the prior.
                let score = match is_card(&item) {
                    true => score(query, &item, 0, taste).max(CARD_PRIOR),
                    false => score(query, &item, at, taste),
                };
                (item, score)
            })
            .collect();
        if !items.is_empty() {
            scored.push((kind, items));
        }
    }

    let firsts = scored.iter().flat_map(|(_, items)| items.iter().take(3));
    let mut top = first_max(firsts, |(_, score)| *score).map(|(i, _)| i.clone());
    if let Some((hit, (song, heard))) = hit.and_then(|h| Some((h, song_of(h)?)))
        && let Some(t) = &top
        && familiarity(t, taste) <= 0.0
    {
        let heard = heard.unwrap_or(0);
        let outplayed = match t {
            BrowseItem::Artist {
                title, subtitle, ..
            } => {
                let audience = audience(subtitle);
                norm(title) == q
                    && audience > 0
                    && heard >= audience.saturating_mul(SONG_OVER_ARTIST)
            }
            _ => yields_to(t, song, heard, year),
        };
        if outplayed {
            top = Some(hit.clone());
        }
    }
    // A title track ("After Hours" by The Weeknd) gives way to the album it names.
    if let Some((song, _)) = top.as_ref().and_then(song_of)
        && core(&song.title) == q
        && !main_artist(song).trim().is_empty()
    {
        let artist = main_artist(song).to_lowercase();
        let albums = scored.iter().find(|(f, _)| *f == SearchFilter::Albums);
        let mut albums = albums.into_iter().flat_map(|(_, items)| items);
        let its = albums.find(|(a, _)| {
            matches!(a, BrowseItem::Album { subtitle, .. }
                if !subtitle.starts_with("Single") && subtitle.to_lowercase().contains(&artist))
                && core(a.title()) == q
        });
        if let Some((album, _)) = its {
            top = Some(album.clone());
        }
    }

    // With an artist on top, their songs and albums are what's wanted next.
    let artist = match &top {
        Some(BrowseItem::Artist { title, .. }) => Some(norm(title)),
        _ => None,
    };
    let by_artist = |item: &BrowseItem| {
        artist.as_ref().is_some_and(|artist| match item {
            BrowseItem::Song { song, .. } => song.artists.iter().any(|a| norm(&a.name) == *artist),
            BrowseItem::Album { subtitle, .. } => subtitle.split(" • ").any(|p| norm(p) == *artist),
            _ => false,
        })
    };
    let mut sections: Vec<(f64, Section)> = scored
        .into_iter()
        .map(|(kind, items)| {
            let related = items.iter().any(|(i, _)| by_artist(i));
            // Ranked by what's left once the top result is lifted out of its row.
            let left = items.into_iter().filter(|(i, _)| Some(i) != top.as_ref());
            let (left, scores): (Vec<_>, Vec<_>) = left.unzip();
            let mut best = scores.into_iter().reduce(f64::max).unwrap_or(0.0);
            // Songs stay near the top: they're what most searches are for.
            best = best.max(if related { 0.8 } else { 0.0 });
            best = best.max(match kind {
                SearchFilter::Songs => 0.5,
                _ => 0.0,
            });
            (best, (kind, left))
        })
        .collect();
    sections.sort_by(|(a, _), (b, _)| b.total_cmp(a));
    let sections = sections.into_iter().map(|(_, s)| s);
    TopSearch {
        sections: sections.filter(|(_, items)| !items.is_empty()).collect(),
        top,
    }
}
