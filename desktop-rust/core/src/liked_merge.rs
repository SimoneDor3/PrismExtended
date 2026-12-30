//! A song liked twice, once as the song and once as its music video, shows once in the liked lists, as the song
//! (`LikedMerge.kt`). Only the lists change: the video stays liked.
//!
//! shortcut: YouTube's own pairs of a song and its video aren't known here, so only titles and artists tell them, add
//! them when the player keeps a song's video.

use crate::ytm::model::Song;
use regex::{Captures, Regex};
use std::collections::{HashMap, HashSet};
use std::sync::LazyLock;

/// `YouTubeMusic.VIDEO_WORDS`.
const VIDEO_WORDS: &[&str] = &[
    "official",
    "music",
    "lyric",
    "lyrics",
    "video",
    "audio",
    "hd",
    "4k",
    "visualizer",
    "visualiser",
    "mv",
    "clip",
    "oficial",
    "officiel",
    "officielle",
    "offiziell",
    "offizielles",
    "ufficiale",
    "videoclip",
    "vidéo",
    "vídeo",
    "musikvideo",
];

fn regex(pattern: &str) -> Regex {
    Regex::new(pattern).expect("a valid pattern")
}

static BRACKETS: LazyLock<Regex> = LazyLock::new(|| regex(r"\(.*?\)|\[.*?\]"));
static FEAT: LazyLock<Regex> = LazyLock::new(|| regex(r"^(feat|ft|featuring|with)\b"));
static REMASTER: LazyLock<Regex> = LazyLock::new(|| regex(r"\bremaster"));
static DASH_REMASTER: LazyLock<Regex> = LazyLock::new(|| regex(r"\s-\s[^-]*remaster[^-]*$"));
static FEAT_TAIL: LazyLock<Regex> = LazyLock::new(|| regex(r"\s(feat|ft|featuring)\.?\s.*$"));
static WORDS: LazyLock<Regex> =
    LazyLock::new(|| regex(&format!(r"\b({})\b", VIDEO_WORDS.join("|"))));
static TOPIC: LazyLock<Regex> = LazyLock::new(|| regex(r"(?i)\s+-\s+topic\s*$"));

/// `liked` without the videos whose song is also there, in the same order.
pub fn merge(liked: Vec<Song>) -> Vec<Song> {
    let mut by_title: HashMap<String, HashSet<String>> = HashMap::new();
    if liked.iter().any(|s| s.is_video) {
        for song in liked.iter().filter(|s| !s.is_video) {
            let artists = by_title.entry(title_key(&song.title)).or_default();
            artists.extend(artist_keys(song));
        }
    }
    let twice = |video: &Song| {
        let after_dash = video.title.split_once(" - ").map_or("", |(_, title)| title);
        let mut keys = [video.title.as_str(), after_dash]
            .into_iter()
            .map(title_key);
        let theirs = artist_keys(video);
        keys.any(|key| {
            let by = by_title.get(&key).filter(|_| !key.is_empty());
            by.is_some_and(|by| theirs.iter().any(|a| by.contains(a)))
        })
    };
    liked
        .into_iter()
        .filter(|s| !s.is_video || !twice(s))
        .collect()
}

/// A title as a song and its video share it: brackets that only describe the video, credit a guest or say it is a
/// remaster go, others stay ("(Live at …)" is another recording), and only letters and digits count.
fn title_key(title: &str) -> String {
    let title = title.to_lowercase();
    let bare = BRACKETS.replace_all(&title, |m: &Captures| {
        let inside = m[0].trim_matches(['(', ')', '[', ']', ' ']);
        let mut words = inside.split_whitespace();
        let goes = FEAT.is_match(inside)
            || REMASTER.is_match(inside)
            || !inside.is_empty() && words.all(|w| VIDEO_WORDS.contains(&w));
        if goes {
            " ".to_owned()
        } else {
            m[0].to_owned()
        }
    });
    let bare = DASH_REMASTER.replace(&bare, " ");
    let bare = FEAT_TAIL.replace(&bare, " ");
    letters(&WORDS.replace_all(&bare, " "))
}

fn letters(text: &str) -> String {
    text.chars().filter(|c| c.is_alphanumeric()).collect()
}

/// Each artist a song names, whole; "VEVO" and " - Topic" at the end of a channel's name go.
fn artist_keys(song: &Song) -> HashSet<String> {
    let names = song.artists.iter().flat_map(|a| a.name.split([',', '&']));
    let keys = names.map(|name| {
        let key = letters(&TOPIC.replace(name, "").to_lowercase());
        key.strip_suffix("vevo").unwrap_or(&key).to_owned()
    });
    keys.filter(|k| !k.is_empty()).collect()
}
