//! Library and the album, artist and playlist pages, off the UI's thread: what they load, and what the listener changes on
//! them. The parts of Android's `LibraryScreen.kt`, `CollectionScreen.kt` and `ArtistScreen.kt` that aren't drawn, and
//! `LibraryRepository.sync`.
//!
//! Unlike Android, an album or a playlist has no copy kept for when there is no network: only an artist's page does, as
//! `design/artist.md` has it.

use crate::db::{Db, DbError};
use crate::library::{self, Library, is_own, pin_key};
use crate::my_library::{self, Account, Folder, Tab, Yours};
use crate::net;
use crate::player::queue;
use crate::search::{Clock, Paging, Source, Trouble, hides_explicit, trouble};
use crate::sync::merge::Typed;
use crate::ytm::YtError;
use crate::ytm::model::{
    ArtistPage, BrowseItem, CollectionKind, CollectionPage, PlaylistChunk, Shelf, Song,
};
use crate::ytm::model::{newest_first, popular_tracks};
use crate::ytm::music::Music;
use std::collections::HashSet;
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::{Duration, Instant};
use tokio::sync::mpsc::{UnboundedReceiver, UnboundedSender, unbounded_channel};

/// The longest one answer of YouTube takes.
const LIMIT: Duration = Duration::from_secs(25);
/// The pages that stay loaded, for going back to.
const KEPT: usize = 12;
/// `LiveCollection`: the most songs of a playlist, how often a page is asked for, and the pause before the second time.
const MOST_SONGS: usize = 5_000;
const TRIES: usize = 2;
const PAUSE: Duration = Duration::from_millis(400);
/// A whole list of the account's, with all its pages.
const LIST_LIMIT: Duration = Duration::from_secs(120);
/// Library reads the account again when it is shown after this long (`AccountPull`).
const FRESH: Duration = Duration::from_secs(5 * 60);
/// `likedSongs`' limit.
const MOST_LIKED: usize = 5_000;
/// `ArtistScreen.TOP_SONGS`, and the most of `MoreBy`.
const TOP_SONGS: usize = 20;
const MORE_BY: usize = 14;

/// What has a page.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub enum Place {
    Album(String),
    /// YouTube Music's, or one of Prism's own (`library::is_own`).
    Playlist(String),
    Artist(String),
    /// A folder of playlists.
    Folder(String),
    /// The songs the listener uploaded to YouTube Music.
    Uploads,
    /// The whole grid behind a row of an artist's page.
    Shelf {
        id: String,
        params: Option<String>,
        title: String,
    },
}

impl Place {
    /// The page of `item`, when it has one: a mix is played, not opened.
    pub fn of(item: &BrowseItem) -> Option<Place> {
        match item {
            BrowseItem::Album { id, .. } => Some(Place::Album(id.clone())),
            BrowseItem::Playlist {
                id, is_mix: false, ..
            } => Some(Place::Playlist(id.clone())),
            BrowseItem::Artist { id, .. } => Some(Place::Artist(id.clone())),
            _ => None,
        }
    }

    /// "album", "playlist", "artist"…
    pub fn kind(&self) -> &'static str {
        match self {
            Place::Album(_) => "album",
            Place::Playlist(_) => "playlist",
            Place::Artist(_) => "artist",
            Place::Folder(_) => "folder",
            Place::Uploads => "uploads",
            Place::Shelf { .. } => "list",
        }
    }

    pub fn id(&self) -> &str {
        match self {
            Place::Album(id) | Place::Playlist(id) | Place::Artist(id) | Place::Folder(id) => id,
            Place::Shelf { id, .. } => id,
            Place::Uploads => "",
        }
    }

    /// Its section's key on Home (`OwnSections.pinOf`).
    pub fn pin(&self) -> String {
        pin_key(self.kind(), self.id())
    }
}

#[derive(Debug, Clone, PartialEq)]
pub enum Ask {
    /// Loads a page, unless it is here; one that failed or is an older copy is loaded again.
    Open(Place),
    /// The rest of a long playlist again, after a page of it failed.
    More(Place),
    /// Songs from YouTube Music's own radio or shuffle. `number` comes back with them.
    Radio {
        number: u64,
        from: Radio,
        source: queue::Source,
    },
    /// Into this PC's library, or out of it.
    Save(Place, bool),
    Star(Place, bool),
    Pin(Place, bool),
    /// To one of Prism's own playlists, by its id.
    AddTo(String, Vec<Song>),
    /// The same, to a new one of this name.
    AddToNew(String, Vec<Song>),
    /// Library shows: it is read, and the account's part too when that is not from just now.
    Shown,
    /// Reads the account's library again.
    Sync,
    /// Reads the account's history.
    History,
    /// The songs of these, one after another, as [Ask::Radio] gives its own.
    Gather {
        number: u64,
        from: Vec<Place>,
        source: queue::Source,
        how: How,
    },
    /// One of Library's settings, by its store and Android's key.
    Keep(&'static str, String, Typed),
    /// The listener's own order of all their playlists.
    Arrange(Vec<String>),
    /// To the top of its tab in Library, by its id or [Folder::pin].
    PinHere(String, bool),
    Hide(String, bool),
    NewList(String),
    /// A folder of this name with a playlist in it.
    NewFolder(String, String),
    /// A playlist into a folder, or out of every one.
    MoveTo(String, Option<String>),
    TakeApart(String),
}

/// What songs that were asked for are for.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum How {
    #[default]
    Play,
    Shuffle,
    PlayNext,
    Queue,
}

/// What `next` is asked for.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct Radio {
    pub list: String,
    pub video: Option<String>,
    pub params: Option<String>,
}

#[derive(Debug, Clone, Default, PartialEq)]
pub struct State {
    pub library: Library,
    /// What the Library page shows.
    pub yours: Arc<Yours>,
    /// The tabs whose lists are being read from the account, and those that couldn't be.
    pub reading: Vec<Tab>,
    pub unread: Vec<(Tab, Trouble)>,
    /// The account's history by day, once it was asked for.
    pub history: Option<Result<History, Trouble>>,
    /// The one opened last at the end.
    pub pages: Vec<(Place, Page)>,
    /// The last radio that was asked for, once its answer is here.
    pub radio: Option<Started>,
    /// What came of the last change, for the listener; its number grows.
    pub word: (u64, String),
}

impl State {
    pub fn page(&self, place: &Place) -> Option<&Page> {
        self.pages.iter().find(|(p, _)| p == place).map(|(_, p)| p)
    }
}

/// The songs of each part, under YouTube's own heading.
pub type History = Arc<Vec<(String, Vec<Song>)>>;

#[derive(Debug, Clone, PartialEq)]
pub struct Started {
    pub number: u64,
    pub how: How,
    pub songs: Result<Vec<Song>, Trouble>,
    pub source: queue::Source,
}

#[derive(Debug, Clone, PartialEq)]
pub enum Page {
    Coming,
    Failed(Trouble),
    /// YouTube Music, or this PC, doesn't have it any more.
    Gone,
    Collection(Arc<Collection>),
    Artist(Arc<Artist>),
    /// A folder's playlists, or the grid behind a row.
    Items(Arc<Items>),
}

#[derive(Debug, Clone, PartialEq)]
pub struct Items {
    pub title: String,
    pub items: Vec<BrowseItem>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct Collection {
    /// Its songs grow while `paging` is [Paging::Coming].
    pub page: CollectionPage,
    pub paging: Paging,
    /// An album's most played tracks.
    pub popular: HashSet<String>,
    /// "More by …": the albums and singles of an album's artist.
    pub more: Vec<BrowseItem>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct Artist {
    pub page: ArtistPage,
    pub top: Vec<Song>,
    /// The whole list behind "See all", once it is here: what Play plays. Until then `paging` is [Paging::Coming].
    pub all: Vec<Song>,
    pub paging: Paging,
    /// The rows under the top songs, in Android's order.
    pub shelves: Vec<Shelf>,
    /// Why this is the page as last seen, when it is.
    pub kept: Option<Trouble>,
}

struct Shared {
    db: Arc<Mutex<Db>>,
    music: Source,
    clock: Clock,
    state: Mutex<Arc<State>>,
    account: Mutex<Reader>,
    /// Called after every change of the state.
    changed: Box<dyn Fn() + Send + Sync>,
}

/// Whose lists are here: the account's, as last read.
#[derive(Default)]
struct Reader {
    of: Option<Arc<Music>>,
    lists: Account,
    /// When reading them last began.
    at: Option<Instant>,
}

/// The pages' worker. Dropping it ends what it is doing.
pub struct Pages {
    asks: UnboundedSender<Ask>,
    shared: Arc<Shared>,
}

impl Pages {
    pub fn start(
        db: Arc<Mutex<Db>>,
        music: Source,
        clock: Clock,
        changed: impl Fn() + Send + Sync + 'static,
    ) -> std::io::Result<Pages> {
        let shared = Arc::new(Shared {
            db,
            music,
            clock,
            state: Mutex::default(),
            account: Mutex::default(),
            changed: Box::new(changed),
        });
        let (asks, inbox) = unbounded_channel();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()?;
        let worker = shared.clone();
        std::thread::Builder::new()
            .name("pages".into())
            .spawn(move || rt.block_on(run(&worker, inbox)))?;
        Ok(Pages { asks, shared })
    }

    /// Returns at once; what comes of it is in [Pages::state].
    pub fn ask(&self, ask: Ask) {
        // It is there as long as `self` is.
        let _ = self.asks.send(ask);
    }

    pub fn state(&self) -> Arc<State> {
        lock(&self.shared.state).clone()
    }
}

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(PoisonError::into_inner)
}

async fn run(shared: &Arc<Shared>, mut inbox: UnboundedReceiver<Ask>) {
    shared.read_library();
    let mut radio: Option<tokio::task::JoinHandle<()>> = None;
    while let Some(ask) = inbox.recv().await {
        let me = shared.clone();
        match ask {
            Ask::Open(place) => {
                shared.read_library();
                if shared.begin(&place) {
                    tokio::spawn(load(me, place));
                }
            }
            Ask::More(place) => {
                if let Some(token) = shared.resume(&place) {
                    tokio::spawn(rest(me, place, token));
                }
            }
            Ask::Gather {
                number,
                from,
                source,
                how,
            } => {
                radio.take().inspect(tokio::task::JoinHandle::abort);
                radio = Some(tokio::spawn(gather(me, number, from, source, how)));
            }
            Ask::Radio {
                number,
                from,
                source,
            } => {
                radio.take().inspect(tokio::task::JoinHandle::abort);
                radio = Some(tokio::spawn(start_radio(me, number, from, source)));
            }
            Ask::Save(place, on) => shared.save(&place, on),
            Ask::Star(place, on) => shared.star(&place, on),
            Ask::Pin(place, on) => shared.pin(&place, on),
            Ask::AddTo(list, songs) => shared.add(&songs, |_, _| Ok(list)),
            Ask::AddToNew(name, songs) => {
                shared.add(&songs, |db, now| library::new_list(db, &name, now));
            }
            Ask::Shown => {
                shared.read_yours();
                if let Some(music) = shared.begin_sync(false) {
                    tokio::spawn(sync(me, music));
                }
            }
            Ask::Sync => {
                if let Some(music) = shared.begin_sync(true) {
                    tokio::spawn(sync(me, music));
                }
            }
            Ask::History => {
                shared.change(|s| s.history = None);
                tokio::spawn(read_history(me));
            }
            Ask::Keep(store, key, value) => shared.arrange(None, |db, now| {
                my_library::keep(db, store, &key, &value, now).map(|()| true)
            }),
            Ask::Arrange(ids) => shared.arrange(None, |db, now| {
                my_library::arrange(db, &ids, now).map(|()| true)
            }),
            Ask::PinHere(id, on) => {
                let done = match on {
                    true => "Pinned to the top of Library",
                    false => "Unpinned",
                };
                shared.arrange(Some(done), |db, now| {
                    my_library::pin(db, &id, on, now).map(|()| true)
                });
            }
            Ask::Hide(id, on) => {
                let done = match on {
                    true => "Hidden from Library",
                    false => "Back in Library",
                };
                shared.arrange(Some(done), |db, now| {
                    my_library::hide(db, &id, on, now).map(|()| true)
                });
            }
            Ask::NewList(name) => shared.arrange(Some("Playlist made"), |db, now| {
                library::new_list(db, &name, now).map(|_| true)
            }),
            Ask::NewFolder(name, list) => shared
                .arrange(Some("Moved to a new folder"), |db, now| {
                    my_library::new_folder(db, &name, &list, now).map(|()| true)
                }),
            Ask::MoveTo(list, folder) => {
                let done = match folder {
                    Some(_) => "Moved",
                    None => "Taken out of its folder",
                };
                shared.arrange(Some(done), |db, now| {
                    my_library::move_to(db, &list, folder.as_deref(), now)
                });
            }
            Ask::TakeApart(folder) => {
                shared.arrange(Some("Its playlists are back in Library"), |db, now| {
                    my_library::take_apart(db, &folder, now).map(|()| true)
                });
            }
        }
    }
}

async fn within<T>(asked: impl Future<Output = Result<T, YtError>>) -> Result<T, YtError> {
    at_most(LIMIT, asked).await
}

async fn at_most<T>(
    limit: Duration,
    asked: impl Future<Output = Result<T, YtError>>,
) -> Result<T, YtError> {
    let answer = tokio::time::timeout(limit, asked).await;
    answer.unwrap_or(Err(YtError::Network))
}

async fn start_radio(me: Arc<Shared>, number: u64, from: Radio, source: queue::Source) {
    let music = (me.music)();
    let asked = music.radio(from.video.as_deref(), &from.list, from.params.as_deref());
    let songs = within(asked).await.map_err(|e| {
        eprintln!("Prism: a radio didn't start: {e}");
        trouble(&e)
    });
    me.change(|s| {
        s.radio = Some(Started {
            number,
            how: How::Play,
            songs,
            source,
        });
    });
}

/// `folderSongs`: every song once. What doesn't load is left out, unless nothing does.
async fn gather(me: Arc<Shared>, number: u64, from: Vec<Place>, source: queue::Source, how: How) {
    let music = (me.music)();
    let mut songs: Vec<Song> = Vec::new();
    let mut why = None;
    for place in from {
        let page = match &place {
            Place::Playlist(id) if is_own(id) => {
                let page = me.read("a playlist", |db| library::own_page(db, id));
                Ok(page.map_or(Vec::new(), |p| p.songs))
            }
            Place::Album(id) => within(music.album(id)).await.map(|p| p.songs),
            Place::Playlist(id) => at_most(LIST_LIMIT, music.playlist_all(id, MOST_SONGS))
                .await
                .map(|(p, _)| p.songs),
            _ => Ok(Vec::new()),
        };
        match page {
            Ok(page) => songs.extend(page),
            Err(e) => {
                eprintln!("Prism: some songs of a list didn't load: {e}");
                why = Some(trouble(&e));
            }
        }
    }
    let hide = me.hides_explicit();
    let mut ids = HashSet::new();
    songs.retain(|s| !(hide && s.explicit) && ids.insert(s.id.clone()));
    let songs = match why {
        Some(why) if songs.is_empty() => Err(why),
        _ => Ok(songs),
    };
    me.change(|s| {
        s.radio = Some(Started {
            number,
            how,
            songs,
            source,
        });
    });
}

// ---------------------------------------------------------------- the account's library

/// Reads every list of the account at once (`LibraryRepository.sync`); each shows as soon as it is here, and one that
/// doesn't come stays as it was.
async fn sync(me: Arc<Shared>, music: Arc<Music>) {
    let whole = LIST_LIMIT;
    let playlists = async {
        let read = at_most(whole, music.library_playlists()).await;
        me.came(&music, Tab::Playlists, read, |a, all| a.playlists = all);
    };
    let albums = async {
        let read = at_most(whole, music.library_albums()).await;
        me.came(&music, Tab::Albums, read, |a, all| a.albums = all);
    };
    let artists = async {
        let read = at_most(whole, music.library_artists()).await;
        me.came(&music, Tab::Artists, read, |a, all| a.artists = all);
    };
    let liked = async {
        let read = at_most(whole, music.liked_songs(MOST_LIKED)).await;
        me.came(&music, Tab::Songs, read, |a, read| {
            let before = std::mem::replace(&mut a.liked, read.songs);
            if !read.complete {
                // Only the start of them came: what was here after it is still liked, as far as is known.
                let ids: HashSet<String> = a.liked.iter().map(|s| s.id.clone()).collect();
                let rest = before.into_iter().filter(|s| !ids.contains(&s.id));
                a.liked.extend(rest);
            }
        });
    };
    let uploads = async {
        match within(music.uploaded_songs_page(None)).await {
            Ok(page) => me.edit_account(&music, |a| a.uploads = !page.items.is_empty()),
            Err(e) => eprintln!("Prism: the uploads could not be read: {e}"),
        }
    };
    tokio::join!(playlists, albums, artists, liked, uploads);
    me.keep_account(&music);
}

async fn read_history(me: Arc<Shared>) {
    let music = (me.music)();
    let read = within(music.history()).await.map_err(|e| {
        eprintln!("Prism: the account's history didn't load: {e}");
        trouble(&e)
    });
    if me.is_current(&music) {
        me.change(|s| s.history = Some(read.map(Arc::new)));
    }
}

fn folder_page(yours: &Yours, id: &str) -> Page {
    let page = |f: &Folder| Items {
        title: f.name.clone(),
        items: yours.lists_in(f),
    };
    let page = yours.folder(id).map(page);
    page.map_or(Page::Gone, |p| Page::Items(Arc::new(p)))
}

// ---------------------------------------------------------------- loading

async fn load(me: Arc<Shared>, place: Place) {
    let music = (me.music)();
    let loaded = match &place {
        Place::Artist(id) => return load_artist(&me, &music, &place, id).await,
        Place::Playlist(id) if is_own(id) => {
            let page = me.read("a playlist", |db| library::own_page(db, id));
            return me.put(&place, page.map_or(Page::Gone, |p| me.collection(p)));
        }
        Place::Folder(id) => {
            me.read_yours();
            return me.put(&place, folder_page(&me.state().yours, id));
        }
        Place::Shelf { id, params, title } => {
            let grid = at_most(LIST_LIMIT, music.grid(id, params.as_deref())).await;
            let page = grid.map(|items| Items {
                title: title.clone(),
                items,
            });
            let page = page.map(|p| Page::Items(Arc::new(p)));
            return me.put(&place, page.unwrap_or_else(|e| failed(&e)));
        }
        Place::Uploads => {
            let page = within(music.uploaded_songs_page(None)).await;
            page.map(|p| CollectionPage {
                next: p.next,
                ..library::songs_page("", "Uploads".into(), "YouTube Music", p.items)
            })
        }
        Place::Playlist(id) => within(music.playlist(id)).await,
        Place::Album(id) => within(music.album(id)).await,
    };
    let page = match loaded {
        Ok(page) => page,
        Err(e) => return me.put(&place, failed(&e)),
    };
    // An album always has songs: without any it is no longer there.
    if page.kind == CollectionKind::Album && page.songs.is_empty() {
        return me.put(&place, Page::Gone);
    }
    let by = page.artists.iter().find_map(|a| a.id.clone());
    let next = page.next.clone();
    me.put(&place, me.collection(page));
    match (&place, by, next) {
        (Place::Album(id), Some(by), _) => {
            // Without an answer the row stays away, as on Android.
            if let Ok(artist) = within(music.artist(&by)).await {
                let more = more_by(artist, id);
                me.edit(&place, |c| c.more = more);
            }
        }
        (Place::Playlist(_) | Place::Uploads, _, Some(token)) => rest(me, place, token).await,
        _ => {}
    }
}

fn failed(e: &YtError) -> Page {
    // The reason holds nothing of the account ([YtError]).
    eprintln!("Prism: a page didn't load: {e}");
    match e {
        YtError::Http { status: 404, .. } => Page::Gone,
        e => Page::Failed(trouble(e)),
    }
}

/// `MoreBy`.
fn more_by(artist: ArtistPage, album: &str) -> Vec<BrowseItem> {
    let mut seen = HashSet::from([album.to_owned()]);
    let title = |s: &Shelf| s.title.to_lowercase();
    let shelves = artist.shelves.into_iter();
    shelves
        .filter(|s| title(s) == "albums" || title(s).contains("single"))
        .flat_map(|s| s.items)
        .filter(|i| matches!(i, BrowseItem::Album { .. }) && seen.insert(i.id().to_owned()))
        .take(MORE_BY)
        .collect()
}

/// The pages of a long playlist after its first (`LiveCollection`).
async fn rest(me: Arc<Shared>, place: Place, token: String) {
    let music = (me.music)();
    let hide = me.hides_explicit();
    let mut token = Some(token);
    let mut seen = HashSet::new();
    let mut empty = 0;
    let page = async |token: &str| match place {
        Place::Uploads => {
            let page = within(music.uploaded_songs_page(Some(token))).await?;
            Ok(PlaylistChunk {
                songs: page.items,
                next: page.next,
                set_video_ids: Default::default(),
            })
        }
        _ => within(music.playlist_page(token)).await,
    };
    while let Some(t) = token.take().filter(|t| seen.insert(t.clone())) {
        let mut chunk = page(&t).await;
        for _ in 1..TRIES {
            if chunk.is_err() {
                tokio::time::sleep(PAUSE).await;
                chunk = page(&t).await;
            }
        }
        let Ok(chunk) = chunk else {
            return me.edit(&place, |c| c.paging = Paging::Failed);
        };
        empty = if chunk.songs.is_empty() { empty + 1 } else { 0 };
        let mut count = MOST_SONGS;
        me.edit(&place, |c| {
            let mut ids: HashSet<String> = c.page.songs.iter().map(|s| s.id.clone()).collect();
            let fresh = chunk.songs.into_iter();
            let fresh = fresh.filter(|s| !(hide && s.explicit) && ids.insert(s.id.clone()));
            c.page.songs.extend(fresh);
            c.page.set_video_ids.extend(chunk.set_video_ids);
            c.page.next = chunk.next.clone();
            count = c.page.songs.len();
        });
        if count < MOST_SONGS && empty < 3 {
            token = chunk.next;
        }
    }
    me.edit(&place, |c| {
        c.page.next = None;
        c.paging = Paging::Idle;
    });
}

async fn load_artist(me: &Arc<Shared>, music: &Music, place: &Place, id: &str) {
    let kept = |why| {
        let page = me.read("an artist's page", |db| library::kept_artist(db, id));
        page.map(|p| artist(p, me.hides_explicit(), Some(why)))
    };
    if !net::online()
        && let Some(page) = kept(Trouble::Offline)
    {
        return me.put(place, Page::Artist(Arc::new(page)));
    }
    let page = match within(music.artist(id)).await {
        Ok(page) => page,
        Err(e) => {
            let mut page = failed(&e);
            if let Page::Failed(why) = page
                && let Some(kept) = kept(why)
            {
                page = Page::Artist(Arc::new(kept));
            }
            return me.put(place, page);
        }
    };
    let hide = me.hides_explicit();
    let mut shown = artist(page, hide, None);
    // The page itself has five top songs; the list behind "See all" has the rest.
    let all = top_shelf(&shown.page.shelves).and_then(|s| s.more_browse_id.clone());
    let all = all.filter(|id| id.starts_with("VL"));
    if all.is_some() {
        shown.paging = Paging::Coming;
    }
    me.put(place, Page::Artist(Arc::new(shown.clone())));
    if let Some(all) = all {
        let list = within(music.playlist(&all)).await;
        let mut songs = list.map_or(Vec::new(), |l| l.songs);
        songs.retain(|s| !s.is_video);
        let mut whole = songs.clone();
        whole.retain(|s| !(hide && s.explicit));
        songs.truncate(TOP_SONGS);
        if songs.len() > shown.top.len() {
            if let Some(shelf) = top_shelf_mut(&mut shown.page.shelves) {
                let item = |song: &Song| BrowseItem::Song {
                    song: song.clone(),
                    plays: None,
                };
                shelf.items = songs.iter().map(item).collect();
            }
            shown = artist(shown.page, hide, None);
        }
        shown.paging = Paging::Idle;
        // As on Android, a list shorter than what the page has is not the whole one.
        if whole.len() >= shown.top.len() {
            shown.all = whole;
        }
        me.put(place, Page::Artist(Arc::new(shown.clone())));
    }
    let now = (me.clock)() as i64;
    if let Err(e) = library::keep_artist(&lock(&me.db), &shown.page, now) {
        eprintln!("Prism: an artist's page could not be kept: {e}");
    }
}

fn is_top(s: &Shelf) -> bool {
    let song = |i: &BrowseItem| matches!(i, BrowseItem::Song { song, .. } if !song.is_video);
    !s.items.is_empty() && s.items.iter().all(song) && s.title.to_lowercase().contains("song")
}

fn top_shelf(shelves: &[Shelf]) -> Option<&Shelf> {
    shelves.iter().find(|s| is_top(s))
}

fn top_shelf_mut(shelves: &mut [Shelf]) -> Option<&mut Shelf> {
    shelves.iter_mut().find(|s| is_top(s))
}

/// The page's rows in Android's order (`ArtistSections`, and the list of `ArtistContent`), without the music videos and
/// live performances, which don't play on the PC.
fn artist(page: ArtistPage, hide: bool, kept: Option<Trouble>) -> Artist {
    let mut rest = page.shelves.clone();
    let mut take = |is: &dyn Fn(&Shelf, &str) -> bool| {
        let at = rest.iter().position(|s| is(s, &s.title.to_lowercase()))?;
        Some(rest.remove(at))
    };
    let newest = |s: Shelf| Shelf {
        items: newest_first(s.items),
        ..s
    };
    let top = take(&|s, _| is_top(s));
    let albums = take(&|_, t| t == "albums").map(newest);
    let singles = take(&|_, t| t.contains("single") || t == "eps").map(newest);
    let _videos = take(&|_, t| t == "videos" || t.contains("music video"));
    let _live = take(&|_, t| t.contains("live"));
    let featured = take(&|_, t| t.contains("featured on") || t.contains("appears on"));
    let playlists = take(&|_, t| t.starts_with("playlists"));
    let similar = take(&|s, t| {
        let artist = |i: &BrowseItem| matches!(i, BrowseItem::Artist { .. });
        s.items.iter().all(artist) && ["like", "similar", "related"].iter().any(|w| t.contains(w))
    });
    let songs = top.into_iter().flat_map(|s| s.items);
    let songs = songs.filter_map(|i| match i {
        BrowseItem::Song { song, .. } if !(hide && song.explicit) => Some(song),
        _ => None,
    });
    Artist {
        top: songs.collect(),
        all: Vec::new(),
        paging: Paging::Idle,
        shelves: [albums, singles, featured, playlists]
            .into_iter()
            .flatten()
            .chain(rest)
            .chain(similar)
            .filter(|s| !s.items.is_empty())
            .collect(),
        kept,
        page,
    }
}

impl Shared {
    fn state(&self) -> Arc<State> {
        lock(&self.state).clone()
    }

    fn change(&self, change: impl FnOnce(&mut State)) {
        {
            let mut state = lock(&self.state);
            let mut new = State::clone(&state);
            change(&mut new);
            if new == **state {
                return;
            }
            *state = Arc::new(new);
        }
        (self.changed)();
    }

    /// What this PC has; an unreadable part is left out, and said.
    fn read<T: Default>(&self, what: &str, read: impl FnOnce(&Db) -> Result<T, DbError>) -> T {
        read(&lock(&self.db)).unwrap_or_else(|e| {
            eprintln!("Prism: {what} could not be read: {e}");
            T::default()
        })
    }

    fn read_library(&self) {
        let library = self.read("the library", library::read);
        self.change(|s| s.library = library);
    }

    fn hides_explicit(&self) -> bool {
        self.read("a setting", hides_explicit)
    }

    /// Whether `music` is still that of whoever is signed in.
    fn is_current(&self, music: &Arc<Music>) -> bool {
        Arc::ptr_eq(music, &(self.music)())
    }

    /// Reads what Library shows, with the account's lists as last read, and the folder pages that are open.
    fn read_yours(&self) {
        let music = (self.music)();
        let hide = self.hides_explicit();
        let mut other = false;
        let yours = {
            let mut account = lock(&self.account);
            if !account
                .of
                .as_ref()
                .is_some_and(|of| Arc::ptr_eq(of, &music))
            {
                other = account.of.is_some();
                *account = Reader {
                    lists: match music.signed_in() {
                        true => self.read("the account's library", my_library::account),
                        false => Account::default(),
                    },
                    of: Some(music.clone()),
                    at: None,
                };
            }
            let lists = music.signed_in().then_some(&account.lists);
            let now = (self.clock)() as i64;
            let db = lock(&self.db);
            my_library::read(&db, lists, hide, now)
        };
        let yours = match yours {
            Ok(yours) => Arc::new(yours),
            // What shows stays.
            Err(e) => return eprintln!("Prism: Library could not be read: {e}"),
        };
        self.change(|s| {
            if other {
                s.history = None;
                s.reading.clear();
                s.unread.clear();
            }
            for (place, page) in &mut s.pages {
                if let (Place::Folder(id), Page::Items(_)) = (&*place, &*page) {
                    *page = folder_page(&yours, id);
                }
            }
            if s.yours != yours {
                s.yours = yours;
            }
        });
    }

    /// The account to read the library of, when it is time to, or the listener says so.
    fn begin_sync(&self, now: bool) -> Option<Arc<Music>> {
        let mut account = lock(&self.account);
        let music = account.of.clone().filter(|m| m.signed_in())?;
        let fresh = account.at.is_some_and(|at| at.elapsed() < FRESH);
        if fresh && !now || !self.state().reading.is_empty() {
            return None;
        }
        account.at = Some(Instant::now());
        drop(account);
        self.change(|s| {
            s.reading = vec![Tab::Playlists, Tab::Songs, Tab::Albums, Tab::Artists];
            s.unread.clear();
        });
        Some(music)
    }

    /// One of the account's lists came, or didn't.
    fn came<T>(
        &self,
        music: &Arc<Music>,
        tab: Tab,
        read: Result<T, YtError>,
        put: impl FnOnce(&mut Account, T),
    ) {
        if !self.is_current(music) {
            return;
        }
        let why = match read {
            Ok(list) => {
                self.edit_account(music, |a| put(a, list));
                None
            }
            Err(e) => {
                eprintln!("Prism: the account's {} didn't load: {e}", tab.label());
                Some(trouble(&e))
            }
        };
        self.change(|s| {
            s.reading.retain(|t| *t != tab);
            s.unread.extend(why.map(|why| (tab, why)));
        });
    }

    fn edit_account(&self, music: &Arc<Music>, edit: impl FnOnce(&mut Account)) {
        {
            let mut account = lock(&self.account);
            // Not into another account's.
            if !account.of.as_ref().is_some_and(|of| Arc::ptr_eq(of, music)) {
                return;
            }
            edit(&mut account.lists);
        }
        self.read_yours();
    }

    fn keep_account(&self, music: &Arc<Music>) {
        let lists = {
            let account = lock(&self.account);
            let same = account.of.as_ref().is_some_and(|of| Arc::ptr_eq(of, music));
            same.then(|| account.lists.clone())
        };
        let Some(lists) = lists.filter(|_| self.is_current(music)) else {
            return;
        };
        let now = (self.clock)() as i64;
        let mut kept = my_library::keep_account(&lock(&self.db), &lists, now);
        // Signed out meanwhile: nothing of that account stays. The one signed in since reads its own again.
        if !self.is_current(music) {
            kept = my_library::forget_account(&lock(&self.db));
        }
        if let Err(e) = kept {
            eprintln!("Prism: the account's library could not be kept: {e}");
        }
    }

    /// Writes what the listener arranges, shows it, and says `done`, or that it failed.
    fn arrange(
        &self,
        done: Option<&str>,
        write: impl FnOnce(&mut Db, i64) -> Result<bool, DbError>,
    ) {
        let now = (self.clock)() as i64;
        let written = write(&mut lock(&self.db), now);
        let saved = matches!(written, Ok(true));
        if let Err(e) = written {
            eprintln!("Prism: the library could not be changed: {e}");
        }
        self.read_library();
        self.read_yours();
        match done {
            _ if !saved => self.say("That couldn't be saved.".into()),
            Some(done) => self.say(done.into()),
            None => {}
        }
    }

    /// Whether `place` is to be loaded, which shows from now on.
    fn begin(&self, place: &Place) -> bool {
        let mut load = false;
        self.change(|s| {
            let at = s.pages.iter().position(|(p, _)| p == place);
            let had = at.map(|i| s.pages.remove(i).1);
            // One of Prism's own may have changed; it stays while it is read again.
            let own = matches!(place, Place::Playlist(id) if is_own(id));
            let page = match had {
                Some(Page::Collection(c)) => {
                    load = own;
                    Page::Collection(c)
                }
                Some(Page::Artist(a)) if a.kept.is_none() => Page::Artist(a),
                Some(Page::Items(i)) => Page::Items(i),
                Some(Page::Coming) => Page::Coming,
                _ => {
                    load = true;
                    Page::Coming
                }
            };
            s.pages.push((place.clone(), page));
            if s.pages.len() > KEPT {
                s.pages.remove(0);
            }
        });
        load
    }

    fn put(&self, place: &Place, page: Page) {
        self.change(|s| {
            // Not one that gave way meanwhile.
            if let Some((_, p)) = s.pages.iter_mut().find(|(p, _)| p == place) {
                *p = page;
            }
        });
    }

    fn edit(&self, place: &Place, edit: impl FnOnce(&mut Collection)) {
        self.change(|s| {
            let page = s.pages.iter_mut().find(|(p, _)| p == place);
            if let Some((_, Page::Collection(c))) = page {
                edit(Arc::make_mut(c));
            }
        });
    }

    fn collection(&self, mut page: CollectionPage) -> Page {
        let hide = self.hides_explicit();
        let mut ids = HashSet::new();
        page.songs
            .retain(|s| !(hide && s.explicit) && ids.insert(s.id.clone()));
        Page::Collection(Arc::new(Collection {
            paging: match page.next {
                Some(_) => Paging::Coming,
                None => Paging::Idle,
            },
            popular: popular_tracks(&page.track_plays),
            more: Vec::new(),
            page,
        }))
    }

    /// The token to go on from, once a page of `place` failed.
    fn resume(&self, place: &Place) -> Option<String> {
        let mut token = None;
        self.edit(place, |c| {
            if c.paging == Paging::Failed {
                c.paging = Paging::Coming;
                token = c.page.next.clone();
            }
        });
        token
    }

    // ------------------------------------------------------------ what the listener changes

    fn say(&self, word: String) {
        self.change(|s| s.word = (s.word.0 + 1, word));
    }

    fn save(&self, place: &Place, on: bool) {
        if let Some(Page::Collection(c)) = self.state().page(place) {
            let done = match on {
                true => "Saved to your library",
                false => "Removed from your library",
            };
            self.arrange(Some(done), |db, now| {
                library::save(db, &c.page, on, now).map(|()| true)
            });
        }
    }

    fn star(&self, place: &Place, on: bool) {
        if let Some(Page::Artist(a)) = self.state().page(place) {
            let done = match on {
                true => format!("Following {}", a.page.name),
                false => format!("No longer following {}", a.page.name),
            };
            self.arrange(Some(&done), |db, now| library::star(db, &a.page, on, now));
        }
    }

    fn pin(&self, place: &Place, on: bool) {
        let state = self.state();
        let (title, art) = match state.page(place) {
            Some(Page::Collection(c)) => (&c.page.title, &c.page.thumbnail),
            Some(Page::Artist(a)) => (&a.page.name, &a.page.thumbnail),
            _ => return,
        };
        let done = match on {
            true => "Pinned to the top of Home",
            false => "Taken off Home",
        };
        self.arrange(Some(done), |db, now| {
            library::pin(db, &place.pin(), title, art.as_deref(), on, now).map(|()| true)
        });
    }

    /// Adds `songs` to the playlist that `list` gives.
    fn add(&self, songs: &[Song], list: impl FnOnce(&mut Db, i64) -> Result<String, DbError>) {
        let now = (self.clock)() as i64;
        let added = {
            let mut db = lock(&self.db);
            list(&mut db, now).and_then(|id| {
                let added = library::add_songs(&mut db, &id, songs, now)?;
                Ok((id, added))
            })
        };
        self.read_library();
        self.read_yours();
        if let Ok((id, Some(1..))) = &added {
            // Its page, if it is one of those kept.
            let page = self.read("a playlist", |db| library::own_page(db, id));
            if let Some(Page::Collection(new)) = page.map(|p| self.collection(p)) {
                self.edit(&Place::Playlist(id.clone()), |c| *c = (*new).clone());
            }
        }
        let state = self.state();
        let name = |id: &str| {
            let list = state.library.lists.iter().find(|l| l.id == id);
            list.map_or("the playlist", |l| l.title.as_str()).to_owned()
        };
        self.say(match added {
            Ok((id, Some(0))) => format!("Already in {}", name(&id)),
            Ok((id, Some(1))) => format!("Added to {}", name(&id)),
            Ok((id, Some(n))) => format!("Added {n} songs to {}", name(&id)),
            Ok((_, None)) => "That playlist is no longer here.".into(),
            Err(e) => {
                eprintln!("Prism: songs could not be added to a playlist: {e}");
                "That couldn't be saved.".into()
            }
        });
    }
}
