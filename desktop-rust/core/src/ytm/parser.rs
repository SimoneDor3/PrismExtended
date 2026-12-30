//! Port of Android's `Parser.kt`, without the uploaded albums and artists, with
//! `parseDuration` (`Models.kt:401`) and `SearchRank.count` (`SearchRank.kt:169`). Renderer objects in, models out;
//! nothing panics, and what cannot be read gives `None`.

use crate::ytm::json::{self, find_all, find_first, str_at};
use crate::ytm::model::{AlbumRef, ArtistRef, BrowseItem, Episode, Shelf, Song, UploadRows};
use regex::Regex;
use serde_json::{Map, Value};
use std::collections::{BTreeMap, HashMap, HashSet};
use std::sync::LazyLock;

type Obj = Map<String, Value>;

const ARTIST: &str = "MUSIC_PAGE_TYPE_ARTIST";
const CHANNEL: &str = "MUSIC_PAGE_TYPE_USER_CHANNEL";
const ALBUM: &str = "MUSIC_PAGE_TYPE_ALBUM";
const PLAYLIST: &str = "MUSIC_PAGE_TYPE_PLAYLIST";
/// Artists in the signed-in library: browse id "MPLA" + the channel id.
const LIBRARY_ARTIST: &str = "MUSIC_PAGE_TYPE_LIBRARY_ARTIST";
/// A podcast show: browse id "MPSP" + its playlist id.
const PODCAST: &str = "MUSIC_PAGE_TYPE_PODCAST_SHOW_DETAIL_PAGE";
const EPISODE_VIDEO: &str = "MUSIC_VIDEO_TYPE_PODCAST_EPISODE";
/// Music the listener uploaded to YouTube Music themselves.
const UPLOAD: &str = "MUSIC_VIDEO_TYPE_PRIVATELY_OWNED_TRACK";

const TYPE_LABELS: [&str; 11] = [
    "Song", "Video", "Album", "Single", "EP", "Artist", "Playlist", "Episode", "Podcast",
    "Profile", "Station",
];

// Java's `\d` and `\s` are ASCII only; Rust's are Unicode, so they are spelled out.
static DURATION: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"^[0-9]{1,2}(:[0-9]{2}){1,2}$").unwrap());
static PLAYS: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"(?i)^([0-9.,]+)[ \t\n\x0B\f\r]*([KMB])?[ \t\n\x0B\f\r]+plays?$").unwrap()
});
static LOCAL_YEAR: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"^([0-9]{4})[ \t\n\x0B\f\r]*[년年]$").unwrap());
static NAME_SPLIT: LazyLock<Regex> = LazyLock::new(|| Regex::new(r", | & ").unwrap());
static AUDIENCE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"([0-9][0-9., ]*[0-9]|[0-9])[ \t\n\x0B\f\r]*([\p{L}\p{M}.]*)").unwrap()
});
static DECIMAL: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"[.,]([0-9]{1,2})$").unwrap());
static WORD_LENGTH: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"[0-9]+[ \t\n\x0B\f\r]*(hr|min|sec)").unwrap());
static LENGTH_PARTS: LazyLock<[Regex; 3]> = LazyLock::new(|| {
    ["hr", "min", "sec"].map(|u| Regex::new(&format!(r"([0-9]+)[ \t\n\x0B\f\r]*{u}")).unwrap())
});

/// Checked in order by prefix: longer words before the shorter ones they start with ("mil" before "mi").
const AUDIENCE_UNITS: &[(&str, f64)] = &[
    ("mrd", 1e9),
    ("bn", 1e9),
    ("億", 1e8),
    ("亿", 1e8),
    ("억", 1e8),
    ("crore", 1e7),
    ("क", 1e7),
    ("lakh", 1e5),
    ("लाख", 1e5),
    ("mil", 1e3),
    ("mio", 1e6),
    ("mln", 1e6),
    ("млн", 1e6),
    ("mn", 1e6),
    ("mi", 1e6),
    ("jt", 1e6),
    ("tr", 1e6),
    ("ล้าน", 1e6),
    ("مليون", 1e6),
    ("ألف", 1e3),
    ("萬", 1e4),
    ("万", 1e4),
    ("만", 1e4),
    ("тыс", 1e3),
    ("тис", 1e3),
    ("tys", 1e3),
    ("tsd", 1e3),
    ("rb", 1e3),
    ("k", 1e3),
    ("m", 1e6),
    ("b", 1e9),
];

/// YouTube Music's own words for its type labels in 20 languages, lowercased, to the English Prism reads.
static LOCAL_TYPE_WORDS: LazyLock<HashMap<String, &'static str>> = LazyLock::new(|| {
    let table: [(&str, &[&str]); 9] = [
        (
            "Song",
            &[
                "노래",
                "Canción",
                "Música",
                "Titre",
                "Titel",
                "Brano",
                "曲",
                "歌曲",
                "أغنية",
                "Композиция",
                "Şarkı",
                "Lagu",
                "गाना",
                "Bài hát",
                "เพลง",
                "Nummer",
                "Utwór",
                "Пісня",
                "Låt",
            ],
        ),
        (
            "Video",
            &[
                "동영상",
                "Vídeo",
                "Vidéo",
                "動画",
                "视频",
                "影片",
                "فيديو",
                "Видео",
                "वीडियो",
                "วิดีโอ",
                "Film",
                "Відео",
            ],
        ),
        (
            "Album",
            &[
                "앨범",
                "Álbum",
                "アルバム",
                "专辑",
                "專輯",
                "ألبوم",
                "Альбом",
                "Albüm",
                "एल्‍बम",
                "एल्बम",
                "Đĩa nhạc",
                "อัลบั้ม",
            ],
        ),
        (
            "Single",
            &[
                "싱글",
                "シングル",
                "单曲",
                "單曲",
                "أغنية منفردة",
                "Сингл",
                "सिंगल",
                "Đĩa đơn",
                "ซิงเกิล",
                "Singolo",
                "Singiel",
                "Singel",
            ],
        ),
        (
            "Artist",
            &[
                "아티스트",
                "Artista",
                "Artiste",
                "Künstler",
                "アーティスト",
                "音乐人",
                "藝人",
                "فنان",
                "Исполнитель",
                "Sanatçı",
                "Artis",
                "कलाकार",
                "Nghệ sĩ",
                "ศิลปิน",
                "Artiest",
                "Wykonawca",
                "Виконавець",
            ],
        ),
        (
            "Playlist",
            &[
                "재생목록",
                "Lista de reproducción",
                "プレイリスト",
                "播放列表",
                "播放清單",
                "قائمة تشغيل",
                "Плейлист",
                "Oynatma listesi",
                "प्लेलिस्ट",
                "Danh sách phát",
                "เพลย์ลิสต์",
                "Playlista",
                "Список відтворення",
                "Spellista",
            ],
        ),
        (
            "Episode",
            &[
                "에피소드",
                "Episodio",
                "Episódio",
                "Épisode",
                "Folge",
                "Puntata",
                "エピソード",
                "分集",
                "單集",
                "حلقة",
                "Выпуск",
                "Bölüm",
                "एपिसोड",
                "Tập podcast",
                "ตอน",
                "Aflevering",
                "Odcinek",
                "Серія",
                "Avsnitt",
            ],
        ),
        (
            "Podcast",
            &[
                "팟캐스트",
                "Pódcast",
                "ポッドキャスト",
                "播客",
                "بودكاست",
                "Подкаст",
                "पॉडकास्ट",
                "พอดแคสต์",
                "Podd",
            ],
        ),
        (
            "Profile",
            &[
                "프로필",
                "Perfil",
                "Profil",
                "Profilo",
                "プロフィール",
                "个人资料",
                "個人資料",
                "ملف شخصي",
                "Профиль",
                "प्रोफ़ाइल",
                "Hồ sơ",
                "โปรไฟล์",
                "Profiel",
                "Профіль",
            ],
        ),
    ];
    let mut m = HashMap::new();
    for (english, words) in table {
        for w in words {
            m.insert(w.to_lowercase(), english);
        }
    }
    m
});

// ---------------------------------------------------------------- small helpers on an object

/// The value under `keys`, starting at the object `m`.
fn get<'a>(m: &'a Obj, keys: &[&str]) -> Option<&'a Value> {
    let (first, rest) = keys.split_first()?;
    json::at(m.get(*first), rest)
}

/// As Kotlin's `m.obj(keys)`: the value under `keys`, only if it is an object.
fn obj_at<'a>(m: &'a Obj, keys: &[&str]) -> Option<&'a Value> {
    get(m, keys).filter(|v| v.is_object())
}

fn s(m: &Obj, keys: &[&str]) -> Option<String> {
    let (first, rest) = keys.split_first()?;
    str_at(m.get(*first), rest)
}

fn arr<'a>(m: &'a Obj, keys: &[&str]) -> Option<&'a Vec<Value>> {
    get(m, keys)?.as_array()
}

fn joined(runs: &[&Obj]) -> String {
    runs.iter()
        .map(|r| s(r, &["text"]).unwrap_or_default())
        .collect()
}

fn is_blank(t: &str) -> bool {
    t.trim().is_empty()
}

fn has_digit(t: &str) -> bool {
    t.chars().any(char::is_numeric)
}

fn page_type(nav: Option<&Value>) -> Option<String> {
    str_at(
        nav,
        &[
            "browseEndpoint",
            "browseEndpointContextSupportedConfigs",
            "browseEndpointContextMusicConfig",
            "pageType",
        ],
    )
}

fn video_type(endpoint: Option<&Value>) -> Option<String> {
    str_at(
        endpoint,
        &[
            "watchEndpointMusicSupportedConfigs",
            "watchEndpointMusicConfig",
            "musicVideoType",
        ],
    )
}

fn run_page_type(run: &Obj) -> Option<String> {
    page_type(run.get("navigationEndpoint"))
}

fn browse_id_of(run: &Obj) -> Option<String> {
    s(run, &["navigationEndpoint", "browseEndpoint", "browseId"])
}

fn is_separator(t: &str) -> bool {
    let t = t.trim();
    t.is_empty() || t == "•" || t == "&" || t == ","
}

fn is_explicit(r: &Obj) -> bool {
    has_explicit_badge(arr(r, &["badges"]))
}

pub fn has_explicit_badge(badges: Option<&Vec<Value>>) -> bool {
    badges.is_some_and(|b| {
        b.iter().any(|x| {
            str_at(Some(x), &["musicInlineBadgeRenderer", "icon", "iconType"]).as_deref()
                == Some("MUSIC_EXPLICIT_BADGE")
        })
    })
}

/// An episode with its show (linked in its subtitle) as the one artist.
fn episode_song(
    id: String,
    title: String,
    show: Option<&Obj>,
    thumbnail: Option<String>,
) -> BrowseItem {
    let mut song = Song::new(id, title);
    song.artists = show
        .and_then(|r| s(r, &["text"]))
        .map(|name| ArtistRef { name, id: None })
        .into_iter()
        .collect();
    song.thumbnail = thumbnail;
    song.is_episode = true;
    song.podcast_id = show.and_then(browse_id_of);
    BrowseItem::Song { song, plays: None }
}

fn strip<'a>(id: &'a str, prefix: &str) -> &'a str {
    id.strip_prefix(prefix).unwrap_or(id)
}

// ---------------------------------------------------------------- text

/// A subtitle ("노래 • 아이유 • 2026년") with its type label and year in English ("Song • 아이유 • 2026"). Only the first
/// segment is matched as a type.
pub fn canonical(subtitle: &str) -> String {
    if subtitle.is_empty() {
        return String::new();
    }
    let mut parts: Vec<String> = subtitle.split(" • ").map(str::to_owned).collect();
    if let Some(english) = LOCAL_TYPE_WORDS.get(&parts[0].trim().to_lowercase()) {
        parts[0] = (*english).to_owned();
    }
    let last = parts.len() - 1;
    if let Some(c) = LOCAL_YEAR.captures(parts[last].trim()) {
        parts[last] = c[1].to_owned();
    }
    parts.join(" • ")
}

/// "54M plays" gives 54,000,000; `None` if `text` is not a play count.
pub fn parse_plays(text: &str) -> Option<u64> {
    let m = PLAYS.captures(text.trim())?;
    let n: f64 = m[1].replace(',', "").parse().ok()?;
    let mult = match m.get(2).map(|u| u.as_str().to_ascii_uppercase()).as_deref() {
        Some("K") => 1e3,
        Some("M") => 1e6,
        Some("B") => 1e9,
        _ => 1.0,
    };
    Some((n * mult) as u64)
}

/// The first number in `text` with its size word ("189M plays", "7963만회 재생", "79 Mio. Wiedergaben",
/// "443.157 Aufrufe"); 0 when there is none.
pub fn count(text: &str) -> u64 {
    let Some(m) = AUDIENCE.captures(text) else {
        return 0;
    };
    let raw = &m[1];
    let bare = |s: &str| s.replace(['.', ',', ' '], "");
    // "72,5" and "7.25" are decimals, "789 000" and "1,234" thousands.
    let number = DECIMAL
        .captures(raw)
        .and_then(|d| {
            let whole = &raw[..raw.len() - d[0].len()];
            format!("{}.{}", bare(whole), &d[1]).parse::<f64>().ok()
        })
        .or_else(|| bare(raw).parse::<f64>().ok());
    let Some(number) = number else {
        return 0;
    };
    let unit = m[2].to_lowercase();
    let unit = unit.trim_end_matches('.');
    let mult = AUDIENCE_UNITS
        .iter()
        .find(|(k, _)| unit.starts_with(k))
        .map_or(1.0, |(_, v)| *v);
    (number * mult) as u64
}

/// A view count in a subtitle: the first segment with a number after the `skip` leading ones, not the length.
fn count_after_artist(subtitle: &str, skip: usize) -> Option<u64> {
    subtitle
        .split(" • ")
        .skip(skip)
        .map(str::trim)
        .find(|t| has_digit(t) && !DURATION.is_match(t))
        .map(count)
        .filter(|n| *n > 0)
}

/// "3:10", "1:02:03", or an episode's "2 hr 54 min", in seconds; 0 when it is none of them.
pub fn parse_duration(text: Option<&str>) -> u32 {
    let Some(text) = text.filter(|t| !is_blank(t)) else {
        return 0;
    };
    if !text.contains(':') && WORD_LENGTH.is_match(text) {
        let part = |re: &Regex| -> u32 {
            re.captures(text)
                .and_then(|c| c[1].parse().ok())
                .unwrap_or(0)
        };
        let [h, m, s] = &*LENGTH_PARTS;
        return part(h)
            .saturating_mul(3600)
            .saturating_add(part(m).saturating_mul(60))
            .saturating_add(part(s));
    }
    let total = text
        .trim()
        .split(':')
        .filter_map(|p| p.parse::<i64>().ok())
        .fold(0i64, |acc, p| acc.saturating_mul(60).saturating_add(p));
    total.clamp(0, i64::from(u32::MAX)) as u32
}

/// A video: anything but YouTube's own songs ("ATV") and the listener's uploads.
pub fn is_video_type(vt: Option<&str>) -> bool {
    matches!(vt, Some(v) if v != "MUSIC_VIDEO_TYPE_ATV" && v != UPLOAD)
}

/// The linked artists and channels; else the first segment of the subtitle that is a name, split on ", " and " & ".
pub fn artists_from_runs(runs: &[&Obj]) -> Vec<ArtistRef> {
    let linked: Vec<ArtistRef> = runs
        .iter()
        .filter(|r| matches!(run_page_type(r).as_deref(), Some(ARTIST | CHANNEL)))
        .map(|r| ArtistRef {
            name: s(r, &["text"]).unwrap_or_default(),
            id: browse_id_of(r),
        })
        .collect();
    if !linked.is_empty() {
        return linked;
    }
    let subtitle = canonical(&joined(runs));
    let name = subtitle.split(" • ").map(str::trim).find(|t| {
        !is_blank(t)
            && !TYPE_LABELS.contains(t)
            && !DURATION.is_match(t)
            && !t.contains(" views")
            && !PLAYS.is_match(t)
    });
    match name {
        Some(n) => NAME_SPLIT
            .split(n)
            .map(|a| ArtistRef {
                name: a.to_owned(),
                id: None,
            })
            .collect(),
        None => Vec::new(),
    }
}

pub fn album_from_runs(runs: &[&Obj]) -> Option<AlbumRef> {
    runs.iter()
        .find(|r| run_page_type(r).as_deref() == Some(ALBUM))
        .map(|r| AlbumRef {
            title: s(r, &["text"]).unwrap_or_default(),
            id: browse_id_of(r),
        })
}

// ---------------------------------------------------------------- rows

/// A row of the player's queue (`playlistPanelVideoRenderer`).
pub fn panel_video(r: &Obj) -> Option<Song> {
    let byline = json::runs(obj_at(r, &["longBylineText"]));
    let vt = video_type(obj_at(r, &["navigationEndpoint", "watchEndpoint"]));
    Some(Song {
        artists: artists_from_runs(&byline),
        album: album_from_runs(&byline),
        duration_sec: parse_duration(json::text(obj_at(r, &["lengthText"])).as_deref()),
        thumbnail: json::best_thumbnail(obj_at(r, &["thumbnail"])),
        is_video: is_video_type(vt.as_deref()),
        is_upload: vt.as_deref() == Some(UPLOAD),
        ..Song::new(s(r, &["videoId"])?, json::text(obj_at(r, &["title"]))?)
    })
}

/// A list row (`musicResponsiveListItemRenderer`): a song, video or episode, or an album, artist, playlist or show.
pub fn responsive(r: &Obj) -> Option<BrowseItem> {
    let cols: Vec<Vec<&Obj>> = arr(r, &["flexColumns"])?
        .iter()
        .map(|c| {
            json::runs(
                json::at(
                    Some(c),
                    &["musicResponsiveListItemFlexColumnRenderer", "text"],
                )
                .filter(|v| v.is_object()),
            )
        })
        .collect();
    let title = cols.first().map(|c| joined(c)).filter(|t| !is_blank(t))?;
    let thumb = json::best_thumbnail(obj_at(r, &["thumbnail"]));
    let watch = obj_at(r, &OVERLAY_WATCH).or_else(|| {
        cols[0]
            .first()
            .and_then(|run| obj_at(run, &["navigationEndpoint", "watchEndpoint"]))
    });
    let video_id = s(r, &["playlistItemData", "videoId"]).or_else(|| str_at(watch, &["videoId"]));
    let rest: Vec<&Obj> = cols.iter().skip(1).flatten().copied().collect();
    let browse = obj_at(r, &["navigationEndpoint"]);
    let vt = video_type(watch);

    // A podcast episode (search's Episodes): "Sep 30 • The Show", the show linked. One with no show is a song's video.
    let show = rest
        .iter()
        .copied()
        .find(|run| run_page_type(run).as_deref() == Some(PODCAST));
    if let Some(id) = &video_id
        && vt.as_deref() == Some(EPISODE_VIDEO)
        && show.is_some()
    {
        return Some(episode_song(id.clone(), title, show, thumb));
    }
    if let Some(id) = video_id
        && page_type(browse).is_none()
    {
        let duration = arr(r, &["fixedColumns"])
            .and_then(|f| f.first())
            .and_then(|c| {
                json::text(
                    json::at(
                        Some(c),
                        &["musicResponsiveListItemFixedColumnRenderer", "text"],
                    )
                    .filter(|v| v.is_object()),
                )
            })
            .or_else(|| {
                rest.iter()
                    .map(|run| s(run, &["text"]).unwrap_or_default())
                    .rfind(|t| DURATION.is_match(t.trim()))
            });
        let is_video = is_video_type(vt.as_deref());
        // A song row's own column ("189M plays"), else a video's views after the artist in its subtitle.
        let plays = match cols
            .iter()
            .skip(2)
            .map(|c| joined(c))
            .find(|t| has_digit(t))
        {
            Some(t) => Some(count(&t)),
            None if is_video => {
                count_after_artist(&cols.get(1).map(|c| joined(c)).unwrap_or_default(), 1)
            }
            None => None,
        };
        let mut song = Song::new(id, title);
        song.artists = artists_from_runs(cols.get(1).map(Vec::as_slice).unwrap_or_default());
        song.album = album_from_runs(&rest);
        song.duration_sec = parse_duration(duration.as_deref());
        song.thumbnail = thumb;
        song.is_video = is_video;
        song.is_upload = vt.as_deref() == Some(UPLOAD);
        song.explicit = is_explicit(r);
        song.unavailable = is_unavailable(r);
        return Some(BrowseItem::Song {
            song,
            plays: plays.filter(|n| *n > 0),
        });
    }
    let browse_id = str_at(browse, &["browseEndpoint", "browseId"])?;
    let subtitle = canonical(&joined(&rest));
    match page_type(browse).as_deref() {
        Some(ALBUM) => Some(BrowseItem::Album {
            id: browse_id,
            title,
            subtitle,
            thumbnail: thumb,
            playlist_id: None,
        }),
        Some(ARTIST | CHANNEL) => Some(artist(browse_id, title, subtitle, thumb)),
        Some(LIBRARY_ARTIST) => Some(artist(
            strip(&browse_id, "MPLA").to_owned(),
            title,
            subtitle,
            thumb,
        )),
        Some(PLAYLIST) => Some(playlist(
            strip(&browse_id, "VL").to_owned(),
            title,
            subtitle,
            thumb,
            is_owned(r),
        )),
        Some(PODCAST) => Some(BrowseItem::Podcast {
            id: browse_id,
            title,
            subtitle,
            thumbnail: thumb,
        }),
        _ => None,
    }
}

fn artist(id: String, title: String, subtitle: String, thumbnail: Option<String>) -> BrowseItem {
    BrowseItem::Artist {
        id,
        title,
        subtitle,
        thumbnail,
    }
}

/// A greyed-out row, or one whose play button is disabled (`Parser.kt`, `unavailable`).
fn is_unavailable(r: &Obj) -> bool {
    s(r, &["musicItemRendererDisplayPolicy"]).as_deref()
        == Some("MUSIC_ITEM_RENDERER_DISPLAY_POLICY_GREY_OUT")
        || s(
            r,
            &[
                "overlay",
                "musicItemThumbnailOverlayRenderer",
                "content",
                "musicPlayButtonRenderer",
                "disabled",
            ],
        )
        .as_deref()
            == Some("true")
}

/// The account's own playlists carry edit or delete in their menu; saved ones don't (`Parser.kt`, `isOwnedPlaylist`).
fn is_owned(r: &Obj) -> bool {
    r.get("menu").filter(|m| m.is_object()).is_some_and(|m| {
        ["deletePlaylistEndpoint", "playlistEditorEndpoint"]
            .iter()
            .any(|k| find_first(m, k).is_some())
    })
}

fn playlist(
    id: String,
    title: String,
    subtitle: String,
    thumbnail: Option<String>,
    owned: bool,
) -> BrowseItem {
    BrowseItem::Playlist {
        id,
        title,
        subtitle,
        thumbnail,
        is_mix: false,
        seed_video_id: None,
        params: None,
        owned,
    }
}

/// The "Top result" card of the unfiltered search (`musicCardShelfRenderer`): an artist, album, playlist or song.
pub fn card(r: &Obj) -> Option<BrowseItem> {
    let title_value = obj_at(r, &["title"]);
    let title_run = *json::runs(title_value).first()?;
    let title = json::text(title_value).filter(|t| !is_blank(t))?;
    let subtitle_runs = json::runs(obj_at(r, &["subtitle"]));
    let subtitle = canonical(&joined(&subtitle_runs));
    let thumb = json::best_thumbnail(obj_at(r, &["thumbnail"]));
    let nav = obj_at(title_run, &["navigationEndpoint"]).or_else(|| obj_at(r, &["onTap"]));
    if let Some(watch) = json::at(nav, &["watchEndpoint"]).filter(|v| v.is_object()) {
        let id = str_at(Some(watch), &["videoId"])?;
        let vt = video_type(Some(watch));
        if vt.as_deref() == Some(EPISODE_VIDEO) {
            return None;
        }
        let is_video = is_video_type(vt.as_deref());
        let mut song = Song::new(id, title);
        song.artists = artists_from_runs(&subtitle_runs);
        song.album = album_from_runs(&subtitle_runs);
        let length = subtitle_runs
            .iter()
            .map(|run| s(run, &["text"]).unwrap_or_default())
            .rfind(|t| DURATION.is_match(t.trim()));
        song.duration_sec = parse_duration(length.as_deref());
        song.thumbnail = thumb;
        song.is_video = is_video;
        song.is_upload = vt.as_deref() == Some(UPLOAD);
        // A video card's views ("Video • Black Gryph0n & Baasik • 52M views • 2:44"); a song card says none.
        let plays = if is_video {
            count_after_artist(&subtitle, 2)
        } else {
            None
        };
        return Some(BrowseItem::Song { song, plays });
    }
    let browse_id = str_at(nav, &["browseEndpoint", "browseId"])?;
    match page_type(nav).as_deref() {
        Some(ALBUM) => Some(BrowseItem::Album {
            id: browse_id,
            title,
            subtitle,
            thumbnail: thumb,
            playlist_id: None,
        }),
        Some(ARTIST | CHANNEL) => Some(artist(browse_id, title, subtitle, thumb)),
        Some(PLAYLIST) => Some(playlist(
            strip(&browse_id, "VL").to_owned(),
            title,
            subtitle,
            thumb,
            is_owned(r),
        )),
        _ => None,
    }
}

/// A card in a grid (`musicTwoRowItemRenderer`): a station, a song, or an album, artist, playlist or show.
pub fn two_row(r: &Obj) -> Option<BrowseItem> {
    let title = json::text(obj_at(r, &["title"]))?;
    let subtitle_runs = json::runs(obj_at(r, &["subtitle"]));
    let subtitle = canonical(&joined(&subtitle_runs));
    let thumb = json::best_thumbnail(obj_at(r, &["thumbnailRenderer"]));
    let nav = obj_at(r, &["navigationEndpoint"]);
    if let Some(w) = json::at(nav, &["watchEndpoint"]).filter(|v| v.is_object()) {
        let id = str_at(Some(w), &["videoId"]);
        let pid = str_at(Some(w), &["playlistId"]);
        // A station is a radio seeded by a song; song cards carry their own radio ("RDAMVM" + the song) or album.
        let kind = subtitle.split(" • ").next().unwrap_or_default().trim();
        let says = |word: &str| kind.eq_ignore_ascii_case(word);
        let song_card = id.is_some() && (says("Song") || says("Video"));
        if let Some(pid) = &pid {
            let station = !song_card
                && (id.is_none()
                    || says("Station")
                    || says("Mix")
                    || (pid.starts_with("RD") && !pid.starts_with("RDAMVM")));
            if station {
                return Some(BrowseItem::Playlist {
                    id: pid.clone(),
                    title,
                    subtitle,
                    thumbnail: thumb,
                    is_mix: true,
                    seed_video_id: id,
                    params: str_at(Some(w), &["params"]),
                    owned: false,
                });
            }
        }
        let id = id?;
        let vt = video_type(Some(w));
        let show = subtitle_runs
            .iter()
            .copied()
            .find(|run| run_page_type(run).as_deref() == Some(PODCAST));
        if vt.as_deref() == Some(EPISODE_VIDEO) && show.is_some() {
            return Some(episode_song(id, title, show, thumb));
        }
        let mut song = Song::new(id, title);
        song.artists = artists_from_runs(&subtitle_runs);
        song.album = album_from_runs(&subtitle_runs);
        song.thumbnail = thumb;
        song.is_video = is_video_type(vt.as_deref());
        song.is_upload = vt.as_deref() == Some(UPLOAD);
        return Some(BrowseItem::Song { song, plays: None });
    }
    if let Some(w) = json::at(nav, &["watchPlaylistEndpoint"]).filter(|v| v.is_object()) {
        let pid = str_at(Some(w), &["playlistId"])?;
        return Some(BrowseItem::Playlist {
            id: pid,
            title,
            subtitle,
            thumbnail: thumb,
            is_mix: true,
            seed_video_id: None,
            params: str_at(Some(w), &["params"]),
            owned: false,
        });
    }
    let browse_id = str_at(nav, &["browseEndpoint", "browseId"])?;
    match page_type(nav).as_deref() {
        Some(ALBUM) => Some(BrowseItem::Album {
            id: browse_id,
            title,
            subtitle,
            thumbnail: thumb,
            playlist_id: s(
                r,
                &[
                    "thumbnailOverlay",
                    "musicItemThumbnailOverlayRenderer",
                    "content",
                    "musicPlayButtonRenderer",
                    "playNavigationEndpoint",
                    "watchPlaylistEndpoint",
                    "playlistId",
                ],
            ),
        }),
        Some(ARTIST | CHANNEL) => Some(artist(browse_id, title, subtitle, thumb)),
        Some(LIBRARY_ARTIST) => Some(artist(
            strip(&browse_id, "MPLA").to_owned(),
            title,
            subtitle,
            thumb,
        )),
        Some(PODCAST) => Some(BrowseItem::Podcast {
            id: browse_id,
            title,
            subtitle,
            thumbnail: thumb,
        }),
        _ if ["VL", "RD", "PL"].iter().any(|p| browse_id.starts_with(p)) => Some(playlist(
            strip(&browse_id, "VL").to_owned(),
            title,
            subtitle,
            thumb,
            is_owned(r),
        )),
        _ => None,
    }
}

/// Any of the things a shelf holds.
fn item(wrapper: &Value) -> Option<BrowseItem> {
    let of = |key: &str| json::obj(Some(wrapper), &[key]);
    let as_song = |song| BrowseItem::Song { song, plays: None };
    if let Some(r) = of("musicResponsiveListItemRenderer") {
        responsive(r)
    } else if let Some(r) = of("musicTwoRowItemRenderer") {
        two_row(r)
    } else if let Some(r) = of("musicNavigationButtonRenderer") {
        mood(r)
    } else if let Some(r) = of("musicMultiRowListItemRenderer") {
        episode(r).map(|e| as_song(e.song))
    } else {
        panel_video(of("playlistPanelVideoRenderer")?).map(as_song)
    }
}

fn mood(r: &Obj) -> Option<BrowseItem> {
    Some(BrowseItem::Mood {
        title: json::text(obj_at(r, &["buttonText"]))?,
        id: s(r, &["clickCommand", "browseEndpoint", "browseId"])?,
        params: s(r, &["clickCommand", "browseEndpoint", "params"]),
        color: s(r, &["solid", "leftStripeColor"])
            .and_then(|c| c.parse().ok())
            .unwrap_or(0xFF7C5CFF),
    })
}

/// What a row's or card's play button plays.
const OVERLAY_WATCH: [&str; 6] = [
    "overlay",
    "musicItemThumbnailOverlayRenderer",
    "content",
    "musicPlayButtonRenderer",
    "playNavigationEndpoint",
    "watchEndpoint",
];

/// The id an episode's row plays (`musicMultiRowListItemRenderer`).
pub fn episode_id(r: &Obj) -> Option<String> {
    let watch = obj_at(r, &["onTap", "watchEndpoint"]).or_else(|| obj_at(r, &OVERLAY_WATCH));
    str_at(watch, &["videoId"])
}

/// A podcast episode's row (`musicMultiRowListItemRenderer`): the title, the show it's from, "663K views • 1d ago", its
/// length ("2 hr 54 min") and description.
pub fn episode(r: &Obj) -> Option<Episode> {
    let title = json::text(obj_at(r, &["title"]))?;
    let show = json::runs(obj_at(r, &["secondTitle"]))
        .into_iter()
        .find(|run| run_page_type(run).as_deref() == Some(PODCAST));
    let progress = obj_at(r, &["playbackProgress", "musicPlaybackProgressRenderer"]);
    let part = |key: &str| json::at(progress, &[key]).filter(|v| v.is_object());
    let length = json::runs(part("durationText"))
        .last()
        .and_then(|run| s(run, &["text"]));
    let percent: f64 = str_at(progress, &["playbackProgressPercentage"])
        .and_then(|p| p.parse().ok())
        .unwrap_or(0.0);
    let subtitle = json::runs(obj_at(r, &["subtitle"]));
    Some(Episode {
        song: Song {
            artists: show
                .and_then(|run| s(run, &["text"]))
                .map(|name| ArtistRef { name, id: None })
                .into_iter()
                .collect(),
            duration_sec: parse_duration(length.as_deref()),
            thumbnail: json::best_thumbnail(obj_at(r, &["thumbnail"])),
            is_episode: true,
            podcast_id: show.and_then(browse_id_of),
            ..Song::new(episode_id(r)?, title)
        },
        // The date, without the view count.
        date: subtitle
            .iter()
            .map(|run| s(run, &["text"]).unwrap_or_default())
            .rfind(|t| !is_separator(t) && !t.to_lowercase().contains("view")),
        description: Some(joined(&json::runs(obj_at(r, &["description"]))))
            .filter(|t| !is_blank(t)),
        progress: percent / 100.0,
        played: part("playedText").is_some() && percent >= 99.0,
    })
}

/// Every carousel, list and grid of a page that has something in it.
pub fn shelves(root: &Value) -> Vec<Shelf> {
    let sections: Vec<&Value> = ["sectionListRenderer", "sectionListContinuation"]
        .iter()
        .flat_map(|key| find_all(root, key))
        .filter_map(|list| arr(list, &["contents"]))
        .flatten()
        .collect();
    let nodes = if sections.is_empty() {
        vec![root]
    } else {
        sections
    };
    let mut out = Vec::new();
    for node in nodes {
        let of = |key: &str| json::obj(Some(node), &[key]);
        out.extend(of("musicCarouselShelfRenderer").and_then(carousel));
        out.extend(of("musicShelfRenderer").map(list));
        out.extend(of("gridRenderer").map(|g| {
            Shelf {
                title: json::text(obj_at(g, &["header", "gridHeaderRenderer", "title"]))
                    .unwrap_or_default(),
                grid: true,
                ..shelf_of(arr(g, &["items"]))
            }
        }));
    }
    out.retain(|s| !s.items.is_empty());
    out
}

fn shelf_of(contents: Option<&Vec<Value>>) -> Shelf {
    Shelf {
        title: String::new(),
        strapline: None,
        items: contents.into_iter().flatten().filter_map(item).collect(),
        more_browse_id: None,
        more_params: None,
        grid: false,
        rows: false,
        stacked: false,
        starts_radios: false,
    }
}

/// Where a shelf's title leads.
fn title_link(title: Option<&Value>) -> Option<String> {
    json::runs(title).first().and_then(|run| browse_id_of(run))
}

fn carousel(r: &Obj) -> Option<Shelf> {
    let header = obj_at(r, &["header", "musicCarouselShelfBasicHeaderRenderer"]);
    let part = |key: &str| json::at(header, &[key]).filter(|v| v.is_object());
    let more = json::at(
        part("moreContentButton"),
        &["buttonRenderer", "navigationEndpoint", "browseEndpoint"],
    );
    let contents = arr(r, &["contents"]);
    Some(Shelf {
        title: json::text(part("title"))?,
        strapline: json::text(part("strapline")),
        more_browse_id: str_at(more, &["browseId"]).or_else(|| title_link(part("title"))),
        more_params: str_at(more, &["params"]),
        rows: json::obj(
            contents.and_then(|c| c.first()),
            &["musicResponsiveListItemRenderer"],
        )
        .is_some(),
        stacked: s(r, &["numItemsPerColumn"])
            .and_then(|n| n.parse::<i32>().ok())
            .is_some_and(|n| n > 1),
        starts_radios: starts_radios(contents),
        ..shelf_of(contents)
    })
}

fn list(r: &Obj) -> Shelf {
    let title = obj_at(r, &["title"]);
    let more = |key: &str| s(r, &["bottomEndpoint", "browseEndpoint", key]);
    Shelf {
        title: json::text(title).unwrap_or_default(),
        more_browse_id: more("browseId").or_else(|| title_link(title)),
        more_params: more("params"),
        ..shelf_of(arr(r, &["contents"]))
    }
}

/// Song rows whose play buttons mostly start that song's radio ("RDAMVM" + its id): how YouTube Music's Quick picks
/// play, whatever the language of their title. Other shelves of song rows play the song alone.
fn starts_radios(contents: Option<&Vec<Value>>) -> bool {
    let rows = contents.into_iter().flatten();
    let rows: Vec<&Obj> = rows
        .filter_map(|x| json::obj(Some(x), &["musicResponsiveListItemRenderer"]))
        .collect();
    let radio = |r: &&&Obj| {
        let watch = obj_at(r, &OVERLAY_WATCH);
        let id = str_at(watch, &["videoId"]);
        id.is_some_and(|id| str_at(watch, &["playlistId"]) == Some(format!("RDAMVM{id}")))
    };
    rows.iter().filter(radio).count() * 2 > rows.len()
}

/// A list row's play count, where it has one (album tracks and top songs).
pub fn play_count(r: &Obj) -> Option<u64> {
    let columns = arr(r, &["flexColumns"])?.len();
    (1..columns).find_map(|i| parse_plays(&joined(&flex_column(r, i))))
}

/// The next page's token: `nextContinuationData`, else `nextRadioContinuationData`, else `continuationCommand`.
pub fn continuation(root: Option<&Value>) -> Option<String> {
    let first = |key: &str| root.and_then(|r| find_first(r, key));
    str_at(first("nextContinuationData"), &["continuation"])
        .or_else(|| str_at(first("nextRadioContinuationData"), &["continuation"]))
        .or_else(|| str_at(first("continuationCommand"), &["token"]))
}

// ---------------------------------------------------------------- the listener's uploads

fn flex_column(r: &Obj, i: usize) -> Vec<&Obj> {
    let col = arr(r, &["flexColumns"]).and_then(|c| c.get(i));
    json::runs(
        json::at(col, &["musicResponsiveListItemFlexColumnRenderer", "text"])
            .filter(|v| v.is_object()),
    )
}

/// An uploaded song's row. Its id comes from the row's "Add to queue", else the usual places. A row with no menu is
/// not a song (the "Shuffle all" that can head the list).
fn upload_song(r: &Obj) -> Option<Song> {
    let menu = arr(r, &["menu", "menuRenderer", "items"])?;
    let id = menu
        .iter()
        .find_map(|it| {
            str_at(
                Some(it),
                &[
                    "menuServiceItemRenderer",
                    "serviceEndpoint",
                    "queueAddEndpoint",
                    "queueTarget",
                    "videoId",
                ],
            )
        })
        .or_else(|| s(r, &["playlistItemData", "videoId"]))
        .or_else(|| {
            s(
                r,
                &[
                    "overlay",
                    "musicItemThumbnailOverlayRenderer",
                    "content",
                    "musicPlayButtonRenderer",
                    "playNavigationEndpoint",
                    "watchEndpoint",
                    "videoId",
                ],
            )
        })?;
    let title = Some(joined(&flex_column(r, 0))).filter(|t| !is_blank(t))?;
    let mut song = Song::new(id, title);
    song.artists = flex_column(r, 1)
        .into_iter()
        .filter_map(|run| {
            let name = s(run, &["text"])
                .map(|t| t.trim().to_owned())
                .unwrap_or_default();
            (!is_separator(&name)).then(|| ArtistRef {
                name,
                id: browse_id_of(run),
            })
        })
        .collect();
    song.album = flex_column(r, 2).first().and_then(|run| {
        let title = s(run, &["text"]).filter(|t| !is_blank(t))?;
        Some(AlbumRef {
            title,
            id: browse_id_of(run),
        })
    });
    let fixed = arr(r, &["fixedColumns"]).and_then(|f| f.first());
    song.duration_sec = parse_duration(
        json::text(
            json::at(
                fixed,
                &["musicResponsiveListItemFixedColumnRenderer", "text"],
            )
            .filter(|v| v.is_object()),
        )
        .as_deref(),
    );
    song.thumbnail = json::best_thumbnail(obj_at(r, &["thumbnail"]));
    song.explicit = is_explicit(r);
    song.is_upload = true;
    Some(song)
}

/// What an uploaded song is deleted by: the entity id in its row's "Delete" confirm.
fn upload_entity_id(r: &Obj) -> Option<String> {
    arr(r, &["menu", "menuRenderer", "items"])?
        .iter()
        .find_map(|it| {
            str_at(
                find_first(it, "musicDeletePrivatelyOwnedEntityCommand"),
                &["entityId"],
            )
        })
}

/// One page of uploaded songs, distinct by id (the first kept), with every row counted.
pub fn upload_song_rows(root: &Value) -> UploadRows {
    let rows = find_all(root, "musicResponsiveListItemRenderer");
    let mut entities = BTreeMap::new();
    let mut seen = HashSet::new();
    let mut items = Vec::new();
    for r in &rows {
        let Some(song) = upload_song(r) else { continue };
        if let Some(e) = upload_entity_id(r) {
            entities.insert(song.id.clone(), e);
        }
        if seen.insert(song.id.clone()) {
            items.push(song);
        }
    }
    UploadRows {
        items,
        rows: rows.len(),
        next: continuation(Some(root)),
        entities,
    }
}
