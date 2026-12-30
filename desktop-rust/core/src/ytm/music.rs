//! Port of Android's `YouTubeMusic.kt`, the calls a screen makes: a request, and what it gives. Search so far (S2.7a),
//! with `SearchAccount.kt`; the pages and the library come with their slices.

use crate::ytm::YtError;
use crate::ytm::client::InnerTube;
use crate::ytm::model::{BrowseItem, Page, Suggestions, TopPage};
use crate::ytm::read;
use crate::ytm::req::{self, Request, SearchFilter};
use crate::ytm::search_rank::{Taste, TopSearch, rank};
use serde_json::Value;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

pub struct Music {
    api: InnerTube,
    /// Searches go with the account from now on ([Music::ask]).
    search_with_account: AtomicBool,
}

impl Music {
    pub fn new(api: InnerTube) -> Music {
        Music {
            api,
            search_with_account: AtomicBool::new(false),
        }
    }

    /// Results of one kind, or the page of them that `continuation` names.
    pub async fn search(
        &self,
        query: &str,
        filter: SearchFilter,
        continuation: Option<&str>,
    ) -> Result<Page<BrowseItem>, YtError> {
        let request = match continuation {
            Some(token) => req::continuation(req::SEARCH, token),
            None => req::search(query, filter),
        };
        // YouTube Music leaves these empty without Premium in some countries.
        let again = matches!(
            filter,
            SearchFilter::Songs | SearchFilter::Videos | SearchFilter::Top
        ) && continuation.is_none()
            && !query.trim().is_empty();
        self.ask(&request, again, read::search, |p| p.items.is_empty())
            .await
    }

    /// Songs, albums, artists, playlists and videos at once, ranked by how well they match and how well they fit the
    /// listener's `taste`. An error only when nothing was found and a search failed.
    pub async fn search_top(&self, query: &str, taste: &Taste) -> Result<TopSearch, YtError> {
        const KINDS: [SearchFilter; 5] = [
            SearchFilter::Songs,
            SearchFilter::Albums,
            SearchFilter::Artists,
            SearchFilter::Playlists,
            SearchFilter::Videos,
        ];
        let of = |kind| self.search(query, kind, None);
        let [songs, albums, artists, playlists, videos] = KINDS;
        let (top, songs, albums, artists, playlists, videos) = tokio::join!(
            self.youtube_top(query),
            of(songs),
            of(albums),
            of(artists),
            of(playlists),
            of(videos),
        );
        let mut rows = Vec::new();
        let mut failed = None;
        for (kind, found) in KINDS
            .into_iter()
            .zip([songs, albums, artists, playlists, videos])
        {
            match found {
                Ok(page) => rows.push((kind, page.items)),
                Err(e) => failed = failed.or(Some(e)),
            }
        }
        if rows.iter().all(|(_, items)| items.is_empty()) {
            return failed.map_or_else(|| Ok(TopSearch::default()), Err);
        }
        // Without YouTube's card the rows are still ranked.
        let (card, songs) = top.map_or((None, Vec::new()), |t| (t.card, t.songs));
        Ok(rank(query, rows, taste, card, songs, this_year()))
    }

    /// The card at the top of YouTube Music's unfiltered search, which reads abbreviations and typos well, and the songs
    /// on the same page.
    async fn youtube_top(&self, query: &str) -> Result<TopPage, YtError> {
        let request = req::search(query, SearchFilter::Top);
        let empty = |t: &TopPage| t.card.is_none() && t.songs.is_empty();
        self.ask(&request, !query.trim().is_empty(), read::search_top, empty)
            .await
    }

    /// The completions while typing, and the items beside them. Always without the account: YouTube would keep every
    /// keystroke in its history.
    pub async fn suggestions(&self, query: &str) -> Result<Suggestions, YtError> {
        let res = self.api.post_anonymous(&req::suggestions(query)).await?;
        Ok(read::suggestions(&res))
    }

    /// A search without the account, which would keep it in its history. Signed in, one that finds nothing is asked
    /// once more with it (`again`); if that finds something, the searches after it go with the account.
    async fn ask<T>(
        &self,
        request: &Request,
        again: bool,
        read: impl Fn(&Value) -> T,
        empty: impl Fn(&T) -> bool,
    ) -> Result<T, YtError> {
        if self.api.signed_in() && self.search_with_account.load(Ordering::Relaxed) {
            return Ok(read(&self.api.post(request).await?));
        }
        let found = read(&self.api.post_anonymous(request).await?);
        if !(again && self.api.signed_in() && empty(&found)) {
            return Ok(found);
        }
        match self.api.post(request).await.map(|res| read(&res)) {
            Ok(more) if !empty(&more) => {
                self.search_with_account.store(true, Ordering::Relaxed);
                Ok(more)
            }
            _ => Ok(found),
        }
    }
}

/// By the average year, so within a day of the calendar's.
fn this_year() -> u32 {
    let since = SystemTime::now().duration_since(UNIX_EPOCH);
    1970 + since.map_or(0, |d| d.as_secs() / 31_556_952) as u32
}
