//! Port of Android's `YouTubeMusic.kt`, the calls a screen makes: a request, and what it gives. Search (S2.7a), with
//! `SearchAccount.kt`, and the album, playlist and artist pages (S2.8a), and the account's library (S2.9).
//!
//! Left out: the pages of uploaded albums and artists (`uploadAlbum`, `uploadArtist`).

use crate::ytm::YtError;
use crate::ytm::client::InnerTube;
use crate::ytm::model::{
    ArtistPage, BrowseItem, CollectionPage, Page, PlaylistChunk, Song, Suggestions, TopPage,
    UploadRows,
};
use crate::ytm::read;
use crate::ytm::req::{self, Request, SearchFilter};
use crate::ytm::search_rank::{
    Taste, TopSearch, main_artist, names_its_album, norm, rank, with_album_on_top,
};
use serde::Serialize;
use serde_json::Value;
use std::collections::HashSet;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

/// `libraryItems`: they come 25 at a time.
const LIBRARY_PAGES: usize = 20;

/// The account's liked songs. Not `complete`: only the start of them, not to be taken for everything that is liked.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct LikedRead {
    pub songs: Vec<Song>,
    pub complete: bool,
}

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
        let ranked = rank(query, rows, taste, card, songs, this_year());
        Ok(match self.album_named(query, &ranked).await {
            Some(album) => with_album_on_top(ranked, album),
            None => ranked,
        })
    }

    /// The album of a title track on top, which YouTube's album search leaves out at times ("after hours" sometimes has
    /// no After Hours by The Weeknd).
    async fn album_named(&self, query: &str, ranked: &TopSearch) -> Option<BrowseItem> {
        let Some(BrowseItem::Song { song, .. }) = &ranked.top else {
            return None;
        };
        if !names_its_album(query, song) {
            return None;
        }
        let id = song.album.as_ref()?.id.as_deref()?;
        let page = self.album(id).await.ok()?;
        if page.release_kind() != Some("Album") {
            return None;
        }
        let artist = page.artists.first().map_or(main_artist(song), |a| &a.name);
        let mut subtitle = format!("Album • {artist}");
        if let Some(year) = page.year() {
            subtitle += &format!(" • {year}");
        }
        Some(BrowseItem::Album {
            id: id.to_owned(),
            subtitle,
            title: page.title,
            thumbnail: page.thumbnail,
            playlist_id: page.playlist_id,
        })
    }

    pub async fn album(&self, id: &str) -> Result<CollectionPage, YtError> {
        let res = self.api.browse(id, None).await?;
        // Without its playlist the page stays as YouTube lists it, videos in the place of songs.
        let own = match read::playlist_of_videos(&res) {
            Some(list) => self.playlist(&list).await.map_or(Vec::new(), |p| p.songs),
            None => Vec::new(),
        };
        Ok(read::album(&res, id, &own, self.api.signed_in()))
    }

    /// A playlist's page, with its first songs; [Music::playlist_page] gives the rest.
    pub async fn playlist(&self, id: &str) -> Result<CollectionPage, YtError> {
        self.open_playlist(id).await.map(|(page, _)| page)
    }

    /// A playlist's page, and whether it lacks songs that its `next` doesn't lead to (a queue's).
    async fn open_playlist(&self, id: &str) -> Result<(CollectionPage, bool), YtError> {
        let id = id.strip_prefix("VL").unwrap_or(id);
        let read = |res: &Value| read::playlist(res, id, self.api.signed_in());
        let res = self.api.browse(&format!("VL{id}"), None).await;
        if !is_queue(id) {
            return Ok((read(&res?), false));
        }
        let page = read(&res.unwrap_or(Value::Null));
        if !page.songs.is_empty() {
            return Ok((page, false));
        }
        self.queue_as_playlist(page).await
    }

    /// The songs of a list that [is_queue], and its name; and whether there are more: a radio never ends, and a queue
    /// can be cut short. Unlike Android, one that doesn't load is an error.
    async fn queue_as_playlist(
        &self,
        page: CollectionPage,
    ) -> Result<(CollectionPage, bool), YtError> {
        const MOST: usize = 500;
        let queue = self.api.next_or_why(None, Some(&page.id), None, None);
        let (first, failed) = queue.await?;
        if let Some(e) = failed {
            return Err(e);
        }
        let mut ids = HashSet::new();
        let mut songs = first.songs;
        songs.retain(|s| ids.insert(s.id.clone()));
        let mut token = first.next;
        let mut seen = HashSet::new();
        while let Some(t) = &token
            && !first.endless
            && songs.len() < MOST
            && seen.insert(t.clone())
            && let Ok(more) = self.api.next(None, None, None, Some(t)).await
        {
            let before = songs.len();
            songs.extend(more.songs.into_iter().filter(|s| ids.insert(s.id.clone())));
            if songs.len() == before {
                break;
            }
            token = more.next;
        }
        let page = CollectionPage {
            title: first.title.unwrap_or(page.title),
            thumbnail: page
                .thumbnail
                .or_else(|| songs.first().and_then(|s| s.thumbnail.clone())),
            songs,
            next: None,
            ..page
        };
        Ok((page, first.endless || token.is_some()))
    }

    /// The page of a playlist that `token` names.
    pub async fn playlist_page(&self, token: &str) -> Result<PlaylistChunk, YtError> {
        Ok(read::playlist_page(&self.api.continue_browse(token).await?))
    }

    /// A playlist with every song, each once, until there are `limit` (a last page may pass it); and whether that is all
    /// of it: not when a page fails, comes round again or has nothing new.
    pub async fn playlist_all(
        &self,
        id: &str,
        limit: usize,
    ) -> Result<(CollectionPage, bool), YtError> {
        let (mut page, cut) = self.open_playlist(id).await?;
        let mut ids = HashSet::new();
        // The limit counts a song that is there twice, as Android's does.
        let mut count = page.songs.len();
        page.songs.retain(|s| ids.insert(s.id.clone()));
        let mut token = page.next.take();
        let mut seen = HashSet::new();
        while let Some(t) = &token
            && count < limit
            && seen.insert(t.clone())
            && let Ok(more) = self.playlist_page(t).await
        {
            let before = page.songs.len();
            let fresh = more.songs.into_iter();
            page.songs
                .extend(fresh.filter(|s| ids.insert(s.id.clone())));
            if page.songs.len() == before {
                break;
            }
            count += page.songs.len() - before;
            token = more.next;
        }
        Ok((page, token.is_none() && !cut))
    }

    pub fn signed_in(&self) -> bool {
        self.api.signed_in()
    }

    /// A list of the account's library, or a grid behind "See all", with its further pages (`libraryItems`): up to
    /// [LIBRARY_PAGES], or to one that fails.
    pub async fn grid(&self, id: &str, params: Option<&str>) -> Result<Vec<BrowseItem>, YtError> {
        let first = match id.starts_with("FEmusic_") {
            true => self.of_account(id).await?,
            false => self.api.browse(id, params).await?,
        };
        let mut page = read::library_page(&first);
        let mut items = std::mem::take(&mut page.items);
        for _ in 1..LIBRARY_PAGES {
            let Some(token) = &page.next else { break };
            let Ok(more) = self.api.continue_browse(token).await else {
                break;
            };
            page = read::library_page(&more);
            items.append(&mut page.items);
        }
        let mut seen = HashSet::new();
        items.retain(|i| seen.insert(i.id().to_owned()));
        Ok(items)
    }

    /// A page of the account's own. Android asks for one that is a 404 again without the account; what comes then is
    /// nobody's library, and would pass for an empty one.
    async fn of_account(&self, id: &str) -> Result<Value, YtError> {
        self.api.post(&req::browse(id, None)).await
    }

    pub async fn library_playlists(&self) -> Result<Vec<BrowseItem>, YtError> {
        self.grid("FEmusic_liked_playlists", None).await
    }

    pub async fn library_albums(&self) -> Result<Vec<BrowseItem>, YtError> {
        let mut all = self.grid("FEmusic_liked_albums", None).await?;
        all.retain(|i| matches!(i, BrowseItem::Album { .. }));
        Ok(all)
    }

    /// The artists of songs in the library, then those the account subscribes to. Android takes a list that fails for an
    /// empty one; here both failing is an error, so that the artists seen last stay.
    pub async fn library_artists(&self) -> Result<Vec<BrowseItem>, YtError> {
        let tracks = self
            .grid("FEmusic_library_corpus_track_artists", None)
            .await;
        let mut all = match (
            tracks,
            self.grid("FEmusic_library_corpus_artists", None).await,
        ) {
            (Err(e), Err(_)) => return Err(e),
            (tracks, subscribed) => {
                let mut all = tracks.unwrap_or_default();
                all.extend(subscribed.unwrap_or_default());
                all
            }
        };
        let mut seen = HashSet::new();
        all.retain(|i| matches!(i, BrowseItem::Artist { .. }) && seen.insert(i.id().to_owned()));
        Ok(all)
    }

    pub async fn liked_songs(&self, limit: usize) -> Result<LikedRead, YtError> {
        let (page, complete) = self.playlist_all("LM", limit).await?;
        Ok(LikedRead {
            songs: page.songs,
            complete,
        })
    }

    /// The account's history, as YouTube groups it (`historySections`).
    pub async fn history(&self) -> Result<Vec<(String, Vec<Song>)>, YtError> {
        Ok(read::history(&self.of_account("FEmusic_history").await?))
    }

    /// A page of the songs the listener uploaded; `token` from the page before.
    pub async fn uploaded_songs_page(&self, token: Option<&str>) -> Result<UploadRows, YtError> {
        let page = match token {
            Some(token) => self.api.continue_browse(token).await?,
            None => {
                let id = "FEmusic_library_privately_owned_tracks";
                self.of_account(id).await?
            }
        };
        Ok(read::uploads(&page))
    }

    /// The songs of a radio, a mix or an artist's shuffle, music videos as their songs (`AppContainer.radio`).
    pub async fn radio(
        &self,
        video_id: Option<&str>,
        playlist_id: &str,
        params: Option<&str>,
    ) -> Result<Vec<Song>, YtError> {
        let asked = self
            .api
            .next_or_why(video_id, Some(playlist_id), params, None);
        match asked.await? {
            (_, Some(e)) => Err(e),
            (page, None) => Ok(page.songs_only()),
        }
    }

    pub async fn artist(&self, id: &str) -> Result<ArtistPage, YtError> {
        Ok(read::artist(&self.api.browse(id, None).await?, id))
    }

    /// The page of an artist that a song names without a link. Only exactly that name counts.
    pub async fn artist_id_by_name(&self, name: &str) -> Result<Option<String>, YtError> {
        let want = norm(name);
        if want.is_empty() {
            return Ok(None);
        }
        let found = self.search(name, SearchFilter::Artists, None).await?;
        Ok(found.items.into_iter().find_map(|i| match i {
            BrowseItem::Artist { id, title, .. } if norm(&title) == want => Some(id),
            _ => None,
        }))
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

/// Temporary queues ("TLGG…") and radios and mixes ("RD…", but for the featured "RDCLAK…" and "New episodes", "RDPN"):
/// their page comes empty, and `next` has their songs.
fn is_queue(id: &str) -> bool {
    id.starts_with("TL") || id.starts_with("RD") && !id.starts_with("RDCLAK") && id != "RDPN"
}

/// By the average year, so within a day of the calendar's.
fn this_year() -> u32 {
    let since = SystemTime::now().duration_since(UNIX_EPOCH);
    1970 + since.map_or(0, |d| d.as_secs() / 31_556_952) as u32
}
