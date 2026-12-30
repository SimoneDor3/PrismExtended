//! The album, artist and playlist pages, off the UI's thread: what they load, and what the listener changes on them. The
//! parts of Android's `CollectionScreen.kt` and `ArtistScreen.kt` that aren't drawn.
//!
//! Unlike Android, an album or a playlist has no copy kept for when there is no network: only an artist's page does, as
//! `design/artist.md` has it.

use crate::db::{Db, DbError};
use crate::library::{self, Library, is_own, pin_key};
use crate::net;
use crate::player::queue;
use crate::search::{Clock, Paging, Source, Trouble, hides_explicit, trouble};
use crate::ytm::YtError;
use crate::ytm::model::{ArtistPage, BrowseItem, CollectionKind, CollectionPage, Shelf, Song};
use crate::ytm::model::{newest_first, popular_tracks};
use crate::ytm::music::Music;
use std::collections::HashSet;
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::Duration;
use tokio::sync::mpsc::{UnboundedReceiver, UnboundedSender, unbounded_channel};

/// The longest one answer of YouTube takes.
const LIMIT: Duration = Duration::from_secs(25);
/// The pages that stay loaded, for going back to.
const KEPT: usize = 12;
/// `LiveCollection`: the most songs of a playlist, how often a page is asked for, and the pause before the second time.
const MOST_SONGS: usize = 5_000;
const TRIES: usize = 2;
const PAUSE: Duration = Duration::from_millis(400);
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

    /// "album", "playlist" or "artist".
    pub fn kind(&self) -> &'static str {
        match self {
            Place::Album(_) => "album",
            Place::Playlist(_) => "playlist",
            Place::Artist(_) => "artist",
        }
    }

    pub fn id(&self) -> &str {
        match self {
            Place::Album(id) | Place::Playlist(id) | Place::Artist(id) => id,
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

#[derive(Debug, Clone, PartialEq)]
pub struct Started {
    pub number: u64,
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
    /// Called after every change of the state.
    changed: Box<dyn Fn() + Send + Sync>,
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
        }
    }
}

async fn within<T>(asked: impl Future<Output = Result<T, YtError>>) -> Result<T, YtError> {
    let answer = tokio::time::timeout(LIMIT, asked).await;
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
            songs,
            source,
        });
    });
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
        (Place::Playlist(_), _, Some(token)) => rest(me, place, token).await,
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
    while let Some(t) = token.take().filter(|t| seen.insert(t.clone())) {
        let mut chunk = within(music.playlist_page(&t)).await;
        for _ in 1..TRIES {
            if chunk.is_err() {
                tokio::time::sleep(PAUSE).await;
                chunk = within(music.playlist_page(&t)).await;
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

    /// Writes to the library, shows it, and says `done`, or that it failed.
    fn write(&self, done: &str, write: impl FnOnce(&mut Db, i64) -> Result<bool, DbError>) {
        let now = (self.clock)() as i64;
        let written = write(&mut lock(&self.db), now);
        let done = match written {
            Ok(true) => done,
            Ok(false) => "That couldn't be saved.",
            Err(e) => {
                eprintln!("Prism: the library could not be changed: {e}");
                "That couldn't be saved."
            }
        };
        self.read_library();
        self.say(done.into());
    }

    fn save(&self, place: &Place, on: bool) {
        if let Some(Page::Collection(c)) = self.state().page(place) {
            let done = match on {
                true => "Saved to your library",
                false => "Removed from your library",
            };
            self.write(done, |db, now| {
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
            self.write(&done, |db, now| library::star(db, &a.page, on, now));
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
        self.write(done, |db, now| {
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
