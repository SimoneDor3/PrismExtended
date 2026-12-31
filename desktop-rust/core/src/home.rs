//! Home, as far as it isn't drawn: which of YouTube Music's shelves show, and what the tiles are of (`HomeScreen.kt`, and
//! `quickPicks` of `Models.kt`).
//!
//! Unlike Android, music videos and podcasts are left out of the shelves: the PC doesn't play the first yet, and has no
//! page for the second.

use crate::search::Trouble;
use crate::ytm::model::{BrowseItem, Shelf, Song};
use std::collections::HashSet;

/// `HomeSections.KIND_VIDEOS` and `KIND_PODCASTS`.
const VIDEOS: &str = "VIDEOS";
const PODCASTS: &str = "PODCASTS";
/// `RECENT_SHELVES`: the listener's own history, by its English titles.
const RECENT: [&str; 4] = [
    "listen again",
    "speed dial",
    "recently played",
    "keep listening",
];

/// What YouTube Music has on Home. With nothing in it and nothing `failed`, it is on its way.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct Home {
    pub picks: Option<Shelf>,
    /// The others, in YouTube's order.
    pub shelves: Vec<Shelf>,
    /// Why the last reading didn't come; what was here before stays.
    pub failed: Option<Trouble>,
}

impl Home {
    pub fn is_empty(&self) -> bool {
        self.picks.is_none() && self.shelves.is_empty()
    }
}

fn is_song(i: &BrowseItem) -> bool {
    matches!(i, BrowseItem::Song { .. })
}

/// More than half of the shelf is of a kind.
fn mostly(shelf: &Shelf, is: impl Fn(&BrowseItem) -> bool) -> bool {
    shelf.items.iter().filter(|i| is(i)).count() * 2 > shelf.items.len()
}

/// `quickPicks`: known by what it is, whatever the language of its title; never a shelf headed with the `owner`'s name.
pub fn quick_picks<'a>(shelves: &'a [Shelf], owner: Option<&str>) -> Option<&'a Shelf> {
    let owner = owner.map(|o| o.trim().to_lowercase());
    let owner = owner.filter(|o| !o.is_empty());
    let yours = |s: &Shelf| {
        let line = s.strapline.as_ref().map(|l| l.trim().to_lowercase());
        owner.is_some() && line == owner
    };
    let by_shape = |s: &&Shelf| {
        let recent = RECENT.contains(&s.title.to_lowercase().as_str());
        s.rows && s.starts_radios && !recent && !yours(s) && mostly(s, is_song)
    };
    let by_title = |s: &&Shelf| s.title.to_lowercase() == "quick picks";
    shelves
        .iter()
        .find(by_shape)
        .or_else(|| shelves.iter().find(by_title))
}

/// `shelfKind`: what "Leave off Home" goes by.
pub fn kind(shelf: &Shelf) -> Option<&'static str> {
    let podcast = |i: &BrowseItem| match i {
        BrowseItem::Podcast { .. } => true,
        BrowseItem::Song { song, .. } => song.is_episode,
        _ => false,
    };
    let video = |i: &BrowseItem| matches!(i, BrowseItem::Song { song, .. } if song.is_video);
    if mostly(shelf, podcast) {
        Some(PODCASTS)
    } else {
        mostly(shelf, video).then_some(VIDEOS)
    }
}

/// Quick picks and the other shelves as they show, without the kinds in `hidden` (`home_hide_kinds`).
pub fn arranged(all: &[Shelf], owner: Option<&str>, hidden: &str, hide_explicit: bool) -> Home {
    let here = |i: &BrowseItem| match i {
        BrowseItem::Song { song, .. } => !song.is_video && !(hide_explicit && song.explicit),
        BrowseItem::Podcast { .. } | BrowseItem::Mood { .. } => false,
        _ => true,
    };
    let only = |shelf: &Shelf, is: &dyn Fn(&BrowseItem) -> bool| {
        let shown = Shelf {
            items: shelf.items.iter().filter(|i| is(i)).cloned().collect(),
            ..shelf.clone()
        };
        Some(shown).filter(|s| !s.items.is_empty())
    };
    let picks = quick_picks(all, owner);
    let mut titles = HashSet::new();
    let others = all.iter().filter(|s| {
        let off = kind(s).is_some_and(|k| hidden.split(',').any(|h| h == k));
        !picks.is_some_and(|p| std::ptr::eq(p, *s))
            && !off
            && titles.insert(s.title.trim().to_lowercase())
    });
    Home {
        shelves: others.filter_map(|s| only(s, &here)).collect(),
        picks: picks.and_then(|s| only(s, &|i| is_song(i) && here(i))),
        failed: None,
    }
}

/// The songs of the "recent" tiles: of an album only the one heard last (`GreetingSection`, private
/// in Kotlin: its cases are in the tests by hand).
pub fn recent(plays: &[(String, Song)], most: usize) -> Vec<&Song> {
    let mut seen = HashSet::new();
    let of = |s: &Song| {
        let album = s.album.as_ref();
        let by = || s.artists.first().map_or("", |a| &a.name).to_lowercase();
        match album.map(|a| (&a.id, a.title.trim())) {
            Some((Some(id), _)) => id.clone(),
            Some((None, title)) if !title.is_empty() => {
                format!("t:{}|{}", title.to_lowercase(), by())
            }
            _ => s.id.clone(),
        }
    };
    let songs = plays.iter().map(|(_, s)| s);
    // The PC has no podcasts yet, and the phone may have played some.
    let songs = songs.filter(|s| !s.is_episode);
    songs.filter(|s| seen.insert(of(s))).take(most).collect()
}

/// The album of the song heard last, by id and title (`ContextLine`, private too).
pub fn to_continue(plays: &[(String, Song)]) -> Option<(&str, &str)> {
    plays.iter().find_map(|(_, s)| {
        let album = s.album.as_ref()?;
        let title = Some(album.title.as_str()).filter(|t| !t.trim().is_empty())?;
        Some((album.id.as_deref()?, title))
    })
}
