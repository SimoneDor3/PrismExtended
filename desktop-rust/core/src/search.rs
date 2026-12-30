//! What Search asks and remembers, off the UI's thread: suggestions while typing, results, and what the listener searched
//! and opened. The parts of Android's `SearchScreen.kt` and `SearchLanding.kt` that aren't drawn.
//!
//! Unlike Android, results are asked for only once a search is made, not at each pause in the typing: one search is six
//! requests, and nothing shows them before that.

use crate::db::{Db, DbError};
use crate::net;
use crate::sync::merge::{Typed, decode, pref, put_pref};
use crate::taste::{known, your_artists};
use crate::ytm::YtError;
use crate::ytm::model::{BrowseItem, Page, Suggestions};
use crate::ytm::music::Music;
use crate::ytm::req::SearchFilter;
use crate::ytm::search_rank::{Taste, TopSearch, norm, predict};
use std::collections::HashSet;
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::{Duration, Instant};
use tokio::sync::mpsc::{UnboundedReceiver, UnboundedSender, unbounded_channel};
use tokio::task::JoinHandle;

/// The `prefs` store Search keeps to this PC, with Android's names (`getSharedPreferences("search")`).
pub const STORE: &str = "search";
const SEARCHES: &str = "q";
const OPENED: &str = "opened";
/// How many searches (`RecentSearches.KEEP`) and opened things (`SearchMemory.MAX`) are kept.
pub const KEEP_SEARCHES: usize = 30;
pub const KEEP_OPENED: usize = 12;
/// The longest search kept or asked, in characters.
pub const LONGEST: usize = 200;
/// How long the typing pauses before it is sent.
const PAUSE: Duration = Duration::from_millis(140);
/// The longest a search takes, its second ask with the account included.
const LIMIT: Duration = Duration::from_secs(25);
const TASTE_KEPT: Duration = Duration::from_secs(5 * 60);

#[derive(Debug, Clone, PartialEq)]
pub enum Ask {
    /// The page came up: what it shows before anything is typed may have changed.
    Shown,
    /// The box holds this now.
    Typed(String),
    /// `number` comes back with the results, so that a page knows which search they are of.
    Find {
        number: u64,
        query: String,
        filter: SearchFilter,
    },
    /// The next page of search `number`.
    More {
        number: u64,
    },
    /// This was opened from Search.
    Opened(BrowseItem),
    /// Something suggested for these words was played: they count as a recent search.
    Used(String),
    /// Takes away one recent search, or every one.
    Forget(String),
    ForgetAll,
    /// Takes away something opened, by its id.
    ForgetOpened(String),
}

/// What Search has now.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct State {
    /// Newest first.
    pub searches: Vec<String>,
    pub opened: Vec<BrowseItem>,
    pub artists: Vec<BrowseItem>,
    pub suggestions: Suggested,
    pub results: Option<Results>,
}

/// The completions of `query`, the listener's own first, and the items beside them.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct Suggested {
    pub query: String,
    pub texts: Vec<String>,
    pub items: Vec<BrowseItem>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct Results {
    pub number: u64,
    pub found: Found,
    /// What asks for the page after a [Found::List]; `None` at its end.
    pub next: Option<String>,
    pub paging: Paging,
}

#[derive(Debug, Clone, PartialEq)]
pub enum Found {
    Failed(Trouble),
    Top(TopSearch),
    /// One kind's results, a page at a time.
    List(Vec<BrowseItem>),
}

impl Found {
    /// It loaded, and there is nothing in it.
    pub fn is_empty(&self) -> bool {
        match self {
            Found::Failed(_) => false,
            Found::Top(top) => top.top.is_none() && top.sections.is_empty(),
            Found::List(all) => all.is_empty(),
        }
    }
}

/// How the page after a list's last stands.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum Paging {
    #[default]
    Idle,
    Coming,
    Failed,
}

/// Why a search or a page didn't load, as far as the listener can do something about it.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Trouble {
    Offline,
    /// YouTube turns this network's requests away for a while.
    Refused,
    Other,
}

impl Trouble {
    /// What the listener can know about it.
    pub fn reason(self) -> Option<&'static str> {
        match self {
            Trouble::Offline => Some("There is no network connection."),
            Trouble::Refused => {
                Some("YouTube Music is turning away requests from this network for now.")
            }
            Trouble::Other => None,
        }
    }
}

pub(crate) fn trouble(e: &YtError) -> Trouble {
    match e {
        _ if !net::online() => Trouble::Offline,
        YtError::Http {
            status: 403 | 429, ..
        } => Trouble::Refused,
        _ => Trouble::Other,
    }
}

/// YouTube Music for whoever is signed in now.
pub type Source = Arc<dyn Fn() -> Arc<Music> + Send + Sync>;
pub type Clock = Arc<dyn Fn() -> u64 + Send + Sync>;

struct Shared {
    db: Arc<Mutex<Db>>,
    music: Source,
    clock: Clock,
    state: Mutex<Arc<State>>,
    taste: Mutex<Option<(Instant, Arc<Taste>)>>,
    /// Called after every change of the state.
    changed: Box<dyn Fn() + Send + Sync>,
}

/// Search's worker. Dropping it ends what it is doing.
pub struct Search {
    asks: UnboundedSender<Ask>,
    shared: Arc<Shared>,
}

impl Search {
    pub fn start(
        db: Arc<Mutex<Db>>,
        music: Source,
        clock: Clock,
        changed: impl Fn() + Send + Sync + 'static,
    ) -> std::io::Result<Search> {
        let shared = Arc::new(Shared {
            db,
            music,
            clock,
            state: Mutex::default(),
            taste: Mutex::default(),
            changed: Box::new(changed),
        });
        let (asks, inbox) = unbounded_channel();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()?;
        let worker = shared.clone();
        std::thread::Builder::new()
            .name("search".into())
            .spawn(move || {
                rt.block_on(run(&worker, inbox));
                // Not after a taste still being worked out.
                rt.shutdown_background();
            })?;
        Ok(Search { asks, shared })
    }

    /// Returns at once; what comes of it is in [Search::state].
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
    shared.load();
    let mut typing: Option<JoinHandle<()>> = None;
    let mut finding: Option<JoinHandle<()>> = None;
    let mut going = None;
    while let Some(ask) = inbox.recv().await {
        let me = shared.clone();
        match ask {
            Ask::Shown => shared.load(),
            Ask::Typed(query) => {
                typing.take().inspect(JoinHandle::abort);
                if query.trim().is_empty() {
                    shared.change(|s| s.suggestions = Suggested::default());
                } else {
                    typing = Some(tokio::spawn(suggest(me, short(&query))));
                }
            }
            Ask::Find {
                number,
                query,
                filter,
            } => {
                typing.take().inspect(JoinHandle::abort);
                finding.take().inspect(JoinHandle::abort);
                let query = short(query.trim());
                shared.keep_search(&query);
                going = Some((number, query.clone(), filter));
                finding = Some(tokio::spawn(find(me, number, query, filter)));
            }
            Ask::More { number } => {
                let same = going.as_ref().filter(|(n, ..)| *n == number);
                if let Some((_, query, filter)) = same
                    && let Some(token) = shared.next_page(number)
                {
                    finding = Some(tokio::spawn(more(me, query.clone(), *filter, token)));
                }
            }
            Ask::Opened(item) => shared.keep_opened(item),
            Ask::Used(query) => shared.keep_search(&short(&query)),
            Ask::Forget(query) => {
                shared.change(|s| s.searches.retain(|q| *q != query));
                shared.save_searches();
            }
            Ask::ForgetAll => {
                shared.change(|s| s.searches.clear());
                shared.save_searches();
            }
            Ask::ForgetOpened(id) => {
                shared.change(|s| s.opened.retain(|o| o.id() != id));
                shared.save_opened();
            }
        }
    }
}

fn short(query: &str) -> String {
    query.chars().take(LONGEST).collect()
}

/// The listener's own artists and searches at once, then YouTube's completions once the typing pauses.
async fn suggest(me: Arc<Shared>, query: String) {
    let taste = me.taste().await;
    let mine = predict(&query, &taste, &me.state().searches, 2);
    let q = norm(&query);
    me.change(|s| {
        // The last answer stays where it still fits, so that the list doesn't empty at each letter.
        let last = std::mem::take(&mut s.suggestions.texts);
        let last = last.into_iter().filter(|t| norm(t).starts_with(&q));
        s.suggestions.texts = once_each(&query, mine.iter().cloned().chain(last));
        let before = norm(&s.suggestions.query);
        if !(q.starts_with(&before) || before.starts_with(&q)) {
            s.suggestions.items.clear();
        }
        s.suggestions.query = query.clone();
    });
    tokio::time::sleep(PAUSE).await;
    let music = (me.music)();
    let asked = tokio::time::timeout(LIMIT, music.suggestions(&query)).await;
    // Without an answer the listener's own stay: what can be done is still to search.
    let Suggestions { texts, items } = match asked {
        Ok(Ok(s)) => s,
        _ => Suggestions {
            texts: Vec::new(),
            items: Vec::new(),
        },
    };
    let hide = me.hides_explicit();
    // What the PC can't play is not offered as the likely thing to open.
    let greyed = |i: &BrowseItem| matches!(i, BrowseItem::Song { song, .. } if song.unavailable);
    let items = items.into_iter().filter(|i| !is_video(i) && !greyed(i));
    let items: Vec<BrowseItem> = shown(items, hide).take(3).collect();
    let mut texts = once_each(&query, mine.into_iter().chain(texts));
    texts.truncate(if items.is_empty() { 4 } else { 3 });
    me.change(|s| {
        s.suggestions = Suggested {
            query,
            texts,
            items,
        };
    });
}

/// Each completion once, and not what is typed already: Enter searches for that.
fn once_each(query: &str, texts: impl Iterator<Item = String>) -> Vec<String> {
    let mut seen = HashSet::from([norm(query)]);
    texts.filter(|t| seen.insert(norm(t))).collect()
}

/// A music video, not a podcast's episode.
pub fn is_video(item: &BrowseItem) -> bool {
    matches!(item, BrowseItem::Song { song, .. } if song.is_video && !song.is_episode)
}

/// `ExplicitFilter.items`.
fn shown(items: impl Iterator<Item = BrowseItem>, hide: bool) -> impl Iterator<Item = BrowseItem> {
    items.filter(move |i| !(hide && is_explicit(i)))
}

fn is_explicit(item: &BrowseItem) -> bool {
    matches!(item, BrowseItem::Song { song, .. } if song.explicit)
}

/// `ExplicitFilter.top`: an explicit song isn't the top card either; the best of what is left is.
fn shown_top(found: TopSearch, hide: bool) -> TopSearch {
    if !hide {
        return found;
    }
    let sections: Vec<_> = found
        .sections
        .into_iter()
        .map(|(kind, items)| (kind, shown(items.into_iter(), hide).collect::<Vec<_>>()))
        .filter(|(_, items)| !items.is_empty())
        .collect();
    let first = || {
        sections
            .first()
            .and_then(|(_, items)| items.first())
            .cloned()
    };
    TopSearch {
        top: found.top.filter(|t| !is_explicit(t)).or_else(first),
        sections,
    }
}

async fn find(me: Arc<Shared>, number: u64, query: String, filter: SearchFilter) {
    let music = (me.music)();
    let asked = async {
        if filter == SearchFilter::Top {
            let taste = me.taste().await;
            let found = music.search_top(&query, &taste).await?;
            Ok((Found::Top(shown_top(found, me.hides_explicit())), None))
        } else {
            let hide = me.hides_explicit();
            let (items, next) = grown(&music, &query, filter, None, Vec::new(), hide).await?;
            Ok((Found::List(items), next))
        }
    };
    let found = tokio::time::timeout(LIMIT, asked).await;
    let (found, next) = match found.unwrap_or(Err(YtError::Network)) {
        Ok(found) => found,
        Err(e) => {
            // The reason holds no search and nothing of the account ([YtError]).
            eprintln!("Prism: a search didn't load: {e}");
            (Found::Failed(trouble(&e)), None)
        }
    };
    me.change(|s| {
        s.results = Some(Results {
            number,
            found,
            next,
            paging: Paging::Idle,
        });
    });
}

async fn more(me: Arc<Shared>, query: String, filter: SearchFilter, token: String) {
    let music = (me.music)();
    let had = match &me.state().results {
        Some(Results {
            found: Found::List(all),
            ..
        }) => all.clone(),
        _ => return,
    };
    let hide = me.hides_explicit();
    let asked = grown(&music, &query, filter, Some(token), had, hide);
    let page = tokio::time::timeout(LIMIT, asked).await;
    me.change(|s| {
        let Some(r) = &mut s.results else { return };
        match page {
            Ok(Ok((all, next))) => {
                r.found = Found::List(all);
                r.next = next;
                r.paging = Paging::Idle;
            }
            _ => r.paging = Paging::Failed,
        }
    });
}

/// `had` and the page of `token`, with what asks for the one after it. A page whose songs are all hidden is followed by
/// the next; one with nothing new ends the list, or it would be asked for without end.
async fn grown(
    music: &Music,
    query: &str,
    filter: SearchFilter,
    mut token: Option<String>,
    had: Vec<BrowseItem>,
    hide: bool,
) -> Result<(Vec<BrowseItem>, Option<String>), YtError> {
    let from = had.len();
    let mut all = had;
    // shortcut: a list ends after this many hidden pages in a row, raise it if someone's search stops short.
    for _ in 0..5 {
        let Page { items, next } = music.search(query, filter, token.as_deref()).await?;
        let hidden = hide && items.iter().any(is_explicit);
        all = added(all, items, hide);
        if all.len() > from {
            return Ok((all, next));
        }
        if !hidden || next.is_none() {
            break;
        }
        token = next;
    }
    Ok((all, None))
}

/// `had` with what is new of `items`.
fn added(mut had: Vec<BrowseItem>, items: Vec<BrowseItem>, hide: bool) -> Vec<BrowseItem> {
    let mut seen: HashSet<String> = had.iter().map(|i| i.id().to_owned()).collect();
    had.extend(shown(items.into_iter(), hide).filter(|i| seen.insert(i.id().to_owned())));
    had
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

    /// The token of the page after `number`'s last, which is on its way from now on; `None` when it is already, or
    /// there is none.
    fn next_page(&self, number: u64) -> Option<String> {
        let mut token = None;
        self.change(|s| {
            let same = s.results.as_mut().filter(|r| r.number == number);
            if let Some(r) = same.filter(|r| r.paging != Paging::Coming && r.next.is_some()) {
                r.paging = Paging::Coming;
                token = r.next.clone();
            }
        });
        token
    }

    /// What the listener's own data gives; an unreadable part is left out, and said.
    fn read<T: Default>(&self, what: &str, read: impl FnOnce(&Db) -> Result<T, DbError>) -> T {
        read(&lock(&self.db)).unwrap_or_else(|e| {
            eprintln!("Prism: {what} could not be read: {e}");
            T::default()
        })
    }

    /// The page before anything is typed.
    fn load(&self) {
        let searches = self.read("the recent searches", |db| kept_text(db, SEARCHES));
        let opened = self.read("what was opened", |db| kept_text(db, OPENED));
        let opened = match opened.is_empty() {
            true => Vec::new(),
            false => serde_json::from_str(&opened).unwrap_or_else(|_| {
                // Not the reason, which may quote it.
                eprintln!("Prism: what was opened could not be read");
                Vec::new()
            }),
        };
        let artists = self.read("the artists", your_artists);
        self.change(|s| {
            let lines = searches.lines().filter(|q| !q.trim().is_empty());
            s.searches = lines.map(str::to_owned).collect();
            s.opened = opened;
            s.artists = artists;
        });
    }

    /// Kept for a few minutes, as Android does. Read on another thread: with thousands of songs it takes a moment. Quick
    /// typing leaves several of these waiting; the first one's answer serves them all.
    async fn taste(self: &Arc<Self>) -> Arc<Taste> {
        let me = self.clone();
        let made = tokio::task::spawn_blocking(move || {
            let mut kept = lock(&me.taste);
            if let Some((_, taste)) = kept.as_ref().filter(|t| t.0.elapsed() < TASTE_KEPT) {
                return taste.clone();
            }
            let now = (me.clock)() as i64;
            let (artists, songs) = me.read("what the listener plays", |db| known(db, now));
            let taste = Arc::new(Taste::new(artists, songs));
            *kept = Some((Instant::now(), taste.clone()));
            taste
        });
        made.await.unwrap_or_default()
    }

    /// A setting from the phone, by Android's key.
    fn setting(&self, key: &str) -> Option<Typed> {
        self.read(key, |db| pref(db, "settings", key))
            .and_then(|v| decode(&v))
    }

    fn hides_explicit(&self) -> bool {
        self.read("a setting", hides_explicit)
    }

    /// `HistoryPause.paused`: nothing searched or opened is kept meanwhile.
    fn paused(&self) -> bool {
        matches!(self.setting("history_paused_until"),
            Some(Typed::Long(until)) if until > (self.clock)() as i64)
    }

    fn keep_search(&self, query: &str) {
        // One search a line.
        let query = query.split_whitespace().collect::<Vec<_>>().join(" ");
        if query.is_empty() || self.paused() {
            return;
        }
        self.change(|s| {
            s.searches.retain(|q| *q != query);
            s.searches.insert(0, query);
            s.searches.truncate(KEEP_SEARCHES);
        });
        self.save_searches();
    }

    /// `OpenedItem.of` keeps no mix, podcast or mood.
    fn keep_opened(&self, item: BrowseItem) {
        let passing = matches!(
            item,
            BrowseItem::Playlist { is_mix: true, .. }
                | BrowseItem::Podcast { .. }
                | BrowseItem::Mood { .. }
        );
        if passing || self.paused() {
            return;
        }
        self.change(|s| {
            s.opened.retain(|o| o.id() != item.id());
            s.opened.insert(0, item);
            s.opened.truncate(KEEP_OPENED);
        });
        self.save_opened();
    }

    fn save_searches(&self) {
        self.save(SEARCHES, &self.state().searches.join("\n"));
    }

    fn save_opened(&self) {
        match serde_json::to_string(&self.state().opened) {
            Ok(all) => self.save(OPENED, &all),
            Err(e) => eprintln!("Prism: what was opened could not be saved: {e}"),
        }
    }

    fn save(&self, key: &str, text: &str) {
        let now = (self.clock)() as i64;
        let saved = put_pref(lock(&self.db).conn(), STORE, key, &format!("s:{text}"), now);
        if let Err(e) = saved {
            // It is there until the page is opened again.
            eprintln!("Prism: a recent search could not be saved: {e}");
        }
    }
}

/// The listener's "Hide them" for explicit songs.
pub(crate) fn hides_explicit(db: &Db) -> Result<bool, DbError> {
    let kept = pref(db, "settings", "explicit_content")?;
    Ok(kept.as_deref().and_then(decode) == Some(Typed::Str("HIDE".into())))
}

fn kept_text(db: &Db, key: &str) -> Result<String, DbError> {
    Ok(match pref(db, STORE, key)?.as_deref().and_then(decode) {
        Some(Typed::Str(text)) => text,
        _ => String::new(),
    })
}
