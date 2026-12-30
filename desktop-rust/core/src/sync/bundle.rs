//! A "Bring your Prism" bundle, a port of the phone's `Backup.readBring` and the bundle's types: a zip of the backup's
//! manifest (marked as a bundle), the listening (`bring/history.json`), saved preferences (`bring/prefs.json`), Prism's
//! library file as it is (`files/library/prism.json`) and a Look code (`bring/look.txt`).

use crate::link::peer::cut;
use serde::{Deserialize, Deserializer, Serialize};
use serde_json::{Map, Value};
use std::io::{Cursor, Read};

pub const MANIFEST: &str = "prism-backup.json";
pub const HISTORY: &str = "bring/history.json";
pub const PREFS: &str = "bring/prefs.json";
pub const LIBRARY: &str = "files/library/prism.json";
pub const LOOK: &str = "bring/look.txt";
/// The newest backup format this reads.
pub const FORMAT: i32 = 2;
/// All a bundle may unpack to.
pub const UNPACKED_MAX: u64 = 128 * 1024 * 1024;
/// The Look code's most, in UTF-16 units.
pub const LOOK_MAX: usize = 64_000;

/// A field that must be there but may be `null` (kotlinx: a nullable field without a default).
fn nullable<'de, D: Deserializer<'de>, T: Deserialize<'de>>(d: D) -> Result<Option<T>, D::Error> {
    Option::<T>::deserialize(d)
}

fn one() -> i32 {
    1
}

/// What's written first in every backup (`BackupManifest`).
#[derive(Debug, Clone, PartialEq, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Manifest {
    #[serde(default = "one")]
    pub format: i32,
    #[serde(default)]
    pub app: String,
    #[serde(default)]
    pub version_code: i32,
    #[serde(default)]
    pub version_name: String,
    #[serde(default)]
    pub created_at: i64,
    #[serde(default)]
    pub with_downloads: bool,
    #[serde(default)]
    pub downloads: Vec<LibSong>,
    #[serde(default)]
    pub parts: Option<Vec<String>>,
    #[serde(default)]
    pub bring: bool,
}

/// A song as the phone keeps it (liked or played).
#[derive(Debug, Clone, Default, PartialEq, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct BringSong {
    pub id: String,
    pub title: String,
    pub artist_name: String,
    #[serde(default)]
    pub artist_id: Option<String>,
    #[serde(default)]
    pub album_title: Option<String>,
    #[serde(default)]
    pub album_id: Option<String>,
    #[serde(default)]
    pub duration_sec: i32,
    #[serde(default)]
    pub thumbnail: Option<String>,
    #[serde(default)]
    pub is_video: bool,
    #[serde(default)]
    pub liked: bool,
    #[serde(default)]
    pub liked_at: i64,
    #[serde(default)]
    pub last_played: i64,
    #[serde(default)]
    pub primary_artist: String,
    #[serde(default)]
    pub artists_json: Option<String>,
}

/// One play.
#[derive(Debug, Clone, PartialEq, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct BringPlay {
    pub song_id: String,
    pub timestamp: i64,
    pub played_ms: i64,
    #[serde(default)]
    pub source: Option<String>,
    #[serde(default)]
    pub excluded: bool,
}

/// A genre the phone looked up.
#[derive(Debug, Clone, PartialEq, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct BringGenre {
    pub key: String,
    #[serde(deserialize_with = "nullable")]
    pub genre: Option<String>,
    pub fetched_at: i64,
}

/// The phone's listening: songs liked or played, every play, the genres looked up.
#[derive(Debug, Clone, PartialEq, Default, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct BringHistory {
    #[serde(default)]
    pub songs: Vec<BringSong>,
    #[serde(default)]
    pub plays: Vec<BringPlay>,
    #[serde(default)]
    pub genres: Vec<BringGenre>,
}

#[derive(Debug, Clone, PartialEq, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ArtistRef {
    pub name: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub id: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AlbumRef {
    pub title: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub id: Option<String>,
}

/// A song of the library file (the phone's `Song`).
#[derive(Debug, Clone, PartialEq, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct LibSong {
    pub id: String,
    pub title: String,
    #[serde(default)]
    pub artists: Vec<ArtistRef>,
    #[serde(default)]
    pub album: Option<AlbumRef>,
    #[serde(default)]
    pub duration_sec: i32,
    #[serde(default)]
    pub thumbnail: Option<String>,
    #[serde(default)]
    pub is_video: bool,
    #[serde(default)]
    pub explicit: bool,
    #[serde(default)]
    pub is_live: bool,
    #[serde(default)]
    pub is_episode: bool,
    #[serde(default)]
    pub podcast_id: Option<String>,
    #[serde(default)]
    pub is_upload: bool,
}

/// A playlist made in Prism.
#[derive(Debug, Clone, PartialEq, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PrismList {
    pub id: String,
    pub title: String,
    #[serde(default)]
    pub description: String,
    #[serde(default)]
    pub songs: Vec<LibSong>,
    pub created_at: i64,
    pub updated_at: i64,
    /// A smart playlist's rules, kept as JSON.
    #[serde(default)]
    pub smart: Option<Value>,
}

#[derive(Debug, Clone, PartialEq, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SavedAlbum {
    pub id: String,
    pub title: String,
    pub subtitle: String,
    #[serde(default)]
    pub thumbnail: Option<String>,
    #[serde(default)]
    pub playlist_id: Option<String>,
    pub saved_at: i64,
}

#[derive(Debug, Clone, PartialEq, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SavedPlaylist {
    pub id: String,
    pub title: String,
    pub subtitle: String,
    #[serde(default)]
    pub thumbnail: Option<String>,
    pub saved_at: i64,
}

#[derive(Debug, Clone, PartialEq, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PlaylistFolder {
    pub id: String,
    pub name: String,
    #[serde(default)]
    pub playlists: Vec<String>,
    pub created_at: i64,
}

/// Prism's library file (`PrismLibraryFile`).
#[derive(Debug, Clone, PartialEq, Default, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct LibraryFile {
    #[serde(default)]
    pub lists: Vec<PrismList>,
    #[serde(default)]
    pub albums: Vec<SavedAlbum>,
    #[serde(default)]
    pub playlists: Vec<SavedPlaylist>,
    #[serde(default)]
    pub folders: Vec<PlaylistFolder>,
}

/// One store of `bring/prefs.json`: keys in document order, values as typed text.
#[derive(Debug, Clone, PartialEq)]
pub struct PrefStore {
    pub name: String,
    pub values: Vec<(String, String)>,
}

/// Everything a bundle carries.
#[derive(Debug, Clone, PartialEq)]
pub struct BringContent {
    pub history: BringHistory,
    pub prefs: Vec<PrefStore>,
    /// The library file's raw text.
    pub library: Option<String>,
    pub look: Option<String>,
}

/// Why a bundle was not read. Never holds the bundle's own text.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum BundleError {
    NotZip,
    TooBig,
    NoManifest,
    NotABring,
    TooNew { format: i32 },
    BadEntry { name: &'static str },
}

impl std::fmt::Display for BundleError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            BundleError::NotZip => f.write_str("not a zip, or an entry does not read"),
            BundleError::TooBig => write!(f, "unpacks to more than {UNPACKED_MAX} bytes"),
            BundleError::NoManifest => f.write_str("no manifest"),
            BundleError::NotABring => f.write_str("not a Bring bundle"),
            BundleError::TooNew { format } => write!(f, "format {format} is newer than {FORMAT}"),
            BundleError::BadEntry { name } => write!(f, "{name} does not decode"),
        }
    }
}

impl std::error::Error for BundleError {}

fn prefs_of(text: &str) -> Option<Vec<PrefStore>> {
    let stores: Map<String, Value> = serde_json::from_str(text).ok()?;
    stores
        .into_iter()
        .map(|(name, values)| {
            let Value::Object(values) = values else {
                return None;
            };
            let values = values
                .into_iter()
                .map(|(k, v)| match v {
                    Value::String(v) => Some((k, v)),
                    _ => None,
                })
                .collect::<Option<Vec<_>>>()?;
            Some(PrefStore { name, values })
        })
        .collect()
}

/// The bundle in [bytes], or why it is not one.
pub fn read_bring(bytes: &[u8]) -> Result<BringContent, BundleError> {
    let mut zip = zip::ZipArchive::new(Cursor::new(bytes)).map_err(|_| BundleError::NotZip)?;
    let mut manifest: Option<Manifest> = None;
    let mut history: Option<BringHistory> = None;
    let mut prefs: Option<Vec<PrefStore>> = None;
    let mut library: Option<String> = None;
    let mut look: Option<String> = None;
    let mut total: u64 = 0;
    for i in 0..zip.len() {
        let mut entry = zip.by_index(i).map_err(|_| BundleError::NotZip)?;
        if entry.is_dir() {
            continue;
        }
        let Some(&name) = [MANIFEST, HISTORY, PREFS, LIBRARY, LOOK]
            .iter()
            .find(|n| **n == entry.name())
        else {
            continue;
        };
        let mut buf = Vec::new();
        let left = UNPACKED_MAX - total;
        (&mut entry)
            .take(left + 1)
            .read_to_end(&mut buf)
            .map_err(|_| BundleError::NotZip)?;
        total += buf.len() as u64;
        if total > UNPACKED_MAX {
            return Err(BundleError::TooBig);
        }
        let text = String::from_utf8_lossy(&buf).into_owned();
        let bad = BundleError::BadEntry { name };
        match name {
            MANIFEST => manifest = Some(serde_json::from_str(&text).map_err(|_| bad)?),
            // An array would read as the struct too; the history is an object or it is bad.
            HISTORY
                if !text
                    .trim_start_matches([' ', '\t', '\n', '\r'])
                    .starts_with('{') =>
            {
                return Err(bad);
            }
            HISTORY => history = Some(serde_json::from_str(&text).map_err(|_| bad)?),
            PREFS => prefs = Some(prefs_of(&text).ok_or(bad)?),
            LIBRARY => library = Some(text),
            _ => look = Some(cut(&text, LOOK_MAX).to_string()),
        }
    }
    let m = manifest.ok_or(BundleError::NoManifest)?;
    if m.app.trim().is_empty() || !m.bring {
        return Err(BundleError::NotABring);
    }
    if m.format > FORMAT {
        return Err(BundleError::TooNew { format: m.format });
    }
    Ok(BringContent {
        history: history.unwrap_or_default(),
        prefs: prefs.unwrap_or_default(),
        library,
        look,
    })
}
