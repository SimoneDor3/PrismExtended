//! Port of Android's `YouTubeMusic.kt`, the calls a screen makes: a request, and what it gives. Search (S2.7a), with
//! `SearchAccount.kt`, and the album, playlist and artist pages (S2.8a), and the account's library (S2.9) and
//! the changes to it (S2.10a), and Home (S2.11).
//!
//! Left out: the pages of uploaded albums and artists (`uploadAlbum`, `uploadArtist`).

use crate::stream::is_video_id;
use crate::ytm::YtError;
use crate::ytm::client::InnerTube;
use crate::ytm::json;
use crate::ytm::model::{
    ArtistPage, BrowseItem, CollectionPage, Page, PlaylistChunk, Shelf, Song, Suggestions, TopPage,
    UploadRows,
};
use crate::ytm::parser;
use crate::ytm::playlist_edits::{self, Outcome};
use crate::ytm::read;
use crate::ytm::req::{self, Request, SearchFilter};
use crate::ytm::search_rank::{
    Taste, TopSearch, main_artist, names_its_album, norm, rank, with_album_on_top,
};
use serde::Serialize;
use serde_json::Value;
use std::collections::{HashMap, HashSet, VecDeque};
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

/// Songs, and each row's video id and slot.
type OwnedRows = (Vec<Song>, Vec<(String, String)>);

/// Songs to one request that changes a playlist.
const EDIT_CHUNK: usize = 50;
/// The songs of an owned playlist read whole; YouTube takes 5,000.
const PLAYLIST_LIMIT: usize = 10_000;

/// What adding songs to a playlist did.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct PlaylistAdd {
    pub added: usize,
    pub already_there: usize,
    /// How many didn't go in, with those that aren't YouTube's.
    pub refused: usize,
    /// Of the `refused`, those that YouTube never said no to: the connection dropped, it was busy, or its answer didn't
    /// say and the playlist couldn't be read. Another try may well work.
    pub unsure: Vec<String>,
}

pub struct Music {
    api: InnerTube,
    /// Searches go with the account from now on ([Music::ask]).
    search_with_account: AtomicBool,
}

/// What tells one play from another (`cpn`).
fn nonce() -> String {
    const OF: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    let mut b = [0; 16];
    getrandom::getrandom(&mut b).expect("the system's random numbers");
    b.iter().map(|b| OF[usize::from(b % 64)] as char).collect()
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

    /// Home's first page, or the one that `token` names, and the token of the next (`home`).
    pub async fn home(&self, token: Option<&str>) -> Result<(Vec<Shelf>, Option<String>), YtError> {
        let page = match token {
            Some(token) => self.api.continue_browse(token).await?,
            None => self.api.browse("FEmusic_home", None).await?,
        };
        // A further page has a stale "contents" too.
        let next = ["continuationContents", "contents"]
            .iter()
            .find_map(|key| page.get(*key).filter(|v| v.is_object()));
        Ok((parser::shelves(&page), parser::continuation(next)))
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

    /// Puts a play in the account's history (`playerExtras`, then `registerPlayback`): asks YouTube where to tell it of
    /// one of this song, and tells it. An error: YouTube didn't take it.
    pub async fn register_play(
        &self,
        video_id: &str,
        signature_timestamp: Option<u32>,
    ) -> Result<(), YtError> {
        if !self.signed_in() {
            return Err(YtError::NotSignedIn);
        }
        let request = req::player(video_id, signature_timestamp);
        let res = self.api.post(&request).await?;
        let text = |path: &[&str]| json::str_at(Some(&res), path);
        let Some(url) = text(&["playbackTracking", "videostatsPlaybackUrl", "baseUrl"]) else {
            let why = text(&["playabilityStatus", "reason"]);
            return Err(why.map_or(YtError::Refused(None), YtError::refused));
        };
        self.api.ping(&url, &nonce()).await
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

    /// A change to the account's library. Signed out nothing is sent.
    async fn write(&self, request: &Request) -> Result<Value, YtError> {
        self.need_account()?;
        self.api.post(request).await
    }

    fn need_account(&self) -> Result<(), YtError> {
        match self.api.signed_in() {
            true => Ok(()),
            false => Err(YtError::NotSignedIn),
        }
    }

    /// [Music::write] for a song: a file's on this PC, say, is not YouTube's to like.
    async fn rate(&self, video_id: &str, request: Request) -> Result<(), YtError> {
        if !is_video_id(video_id) {
            return Err(YtError::Refused(None));
        }
        self.write(&request).await.map(drop)
    }

    /// A change to a playlist, but for songs to add. Android takes a refusal that comes as an answer for done.
    async fn edit(&self, request: &Request) -> Result<(), YtError> {
        match playlist_edits::read(&self.write(request).await?, 0) {
            Outcome::Refused(why) => Err(YtError::refused(why)),
            _ => Ok(()),
        }
    }

    pub async fn like(&self, video_id: &str, liked: bool) -> Result<(), YtError> {
        self.rate(video_id, req::like(video_id, liked)).await
    }

    pub async fn dislike(&self, video_id: &str, disliked: bool) -> Result<(), YtError> {
        self.rate(video_id, req::dislike(video_id, disliked)).await
    }

    /// Adds songs to an owned playlist, [EDIT_CHUNK] to a request; ones already in it are skipped. Only what YouTube says
    /// went in counts as added, and an answer that doesn't say is checked against the playlist. A request refused whole
    /// (one song it won't take spoils it) is asked again song by song. An error when nothing went in and nothing was
    /// there already.
    pub async fn add_to_playlist(
        &self,
        playlist_id: &str,
        video_ids: &[String],
    ) -> Result<PlaylistAdd, YtError> {
        let ids = req::video_ids_for(video_ids);
        let mut done = PlaylistAdd {
            refused: video_ids.iter().collect::<HashSet<_>>().len() - ids.len(),
            ..PlaylistAdd::default()
        };
        let (mut failed, mut said_no) = (None, None);
        let mut unclear = Vec::new();
        let mut to_send: VecDeque<&[String]> = ids.chunks(EDIT_CHUNK).collect();
        while let Some(chunk) = to_send.pop_front() {
            let outcome = match self.write(&req::add_songs(playlist_id, chunk)).await {
                Ok(res) => playlist_edits::read(&res, chunk.len()),
                Err(YtError::Json) => Outcome::Unclear,
                Err(YtError::Http { status: 400, .. }) if chunk.len() > 1 => {
                    chunk.chunks(1).rev().for_each(|id| to_send.push_front(id));
                    continue;
                }
                Err(e) => {
                    if matches!(
                        e,
                        YtError::Network
                            | YtError::Http {
                                status: 429 | 500..,
                                ..
                            }
                    ) {
                        done.unsure.extend_from_slice(chunk);
                    }
                    done.refused += chunk.len();
                    failed = Some(e);
                    continue;
                }
            };
            match outcome {
                Outcome::Done(added) => {
                    done.added += added;
                    done.already_there += chunk.len() - added;
                }
                Outcome::Refused(why) => {
                    done.refused += chunk.len();
                    said_no.get_or_insert(YtError::refused(why));
                }
                Outcome::Unclear => unclear.extend_from_slice(chunk),
            }
        }
        if !unclear.is_empty() {
            match self.owned_rows(playlist_id).await {
                Ok((songs, slots)) => {
                    let in_it: HashSet<&String> = songs
                        .iter()
                        .map(|s| &s.id)
                        .chain(slots.iter().map(|(id, _)| id))
                        .collect();
                    let added = unclear.iter().filter(|id| in_it.contains(id)).count();
                    done.added += added;
                    done.refused += unclear.len() - added;
                }
                Err(e) => {
                    done.refused += unclear.len();
                    done.unsure.append(&mut unclear);
                    failed = failed.or(Some(e));
                }
            }
        }
        if done.added == 0 && done.already_there == 0 {
            return Err(failed.or(said_no).unwrap_or(YtError::Refused(None)));
        }
        Ok(done)
    }

    /// Takes a song out of an owned playlist; `slot` says which copy. A slot that is out of date (the playlist changed
    /// since its page was read) is refused: then it's done if the song is no longer there. Unlike Android a copy in
    /// another slot is left alone: it may be the one the listener keeps.
    pub async fn remove_from_playlist(
        &self,
        playlist_id: &str,
        video_id: &str,
        slot: Option<&str>,
    ) -> Result<(), YtError> {
        let slot = slot.filter(|s| !s.trim().is_empty());
        let request = req::remove_from_playlist(playlist_id, &[(video_id, slot)]);
        let refused = match (self.edit(&request).await, slot) {
            (Err(e @ YtError::Http { status: 400, .. }), Some(_)) => e,
            (other, _) => return other,
        };
        let Ok((songs, slots)) = self.owned_rows(playlist_id).await else {
            return Err(refused);
        };
        let there = slots.iter().any(|(id, _)| id == video_id)
            || songs.iter().any(|song| song.id == video_id);
        if there { Err(refused) } else { Ok(()) }
    }

    /// Takes many songs out of an owned playlist, each a video id and its slot. An error leaves those of the requests
    /// before it out.
    pub async fn remove_all_from_playlist(
        &self,
        playlist_id: &str,
        items: &[(String, String)],
    ) -> Result<(), YtError> {
        for chunk in items.chunks(EDIT_CHUNK) {
            let of = chunk.iter().map(|(id, slot)| (id.as_str(), Some(&**slot)));
            let request = req::remove_from_playlist(playlist_id, &of.collect::<Vec<_>>());
            self.edit(&request).await?;
        }
        Ok(())
    }

    /// Moves the song in `slot` just before the one in `before`, or to the end. Slots stay the same.
    pub async fn move_playlist_item(
        &self,
        playlist_id: &str,
        slot: &str,
        before: Option<&str>,
    ) -> Result<(), YtError> {
        self.edit(&req::move_item(playlist_id, slot, before)).await
    }

    /// Makes a playlist, and gives its id, when YouTube says it.
    pub async fn create_playlist(
        &self,
        title: &str,
        video_ids: &[String],
        description: &str,
        privacy: &str,
    ) -> Result<Option<String>, YtError> {
        let request = req::create_playlist(title, video_ids, description, privacy);
        let res = self.write(&request).await?;
        Ok(json::str_at(Some(&res), &["playlistId"]))
    }

    /// Changes what is given of an owned playlist's name, description and privacy.
    pub async fn edit_playlist(
        &self,
        playlist_id: &str,
        title: Option<&str>,
        description: Option<&str>,
        privacy: Option<&str>,
    ) -> Result<(), YtError> {
        if title.or(description).or(privacy).is_none() {
            return Ok(());
        }
        let request = req::edit_playlist(playlist_id, title, description, privacy);
        self.edit(&request).await
    }

    pub async fn delete_playlist(&self, playlist_id: &str) -> Result<(), YtError> {
        let request = req::delete_playlist(playlist_id);
        self.write(&request).await.map(drop)
    }

    /// Saves an album or someone else's playlist to the library, or takes it out. An album's page id ("MPREb_…") is
    /// turned into the playlist that the page's own button saves: YouTube refuses the id itself.
    pub async fn set_saved(&self, id: &str, saved: bool) -> Result<(), YtError> {
        self.need_account()?;
        let mut id = id.to_owned();
        if id.starts_with("MPRE") {
            let page = self.album(&id).await?;
            let list = page.library_id.or(page.playlist_id);
            id = list.ok_or(YtError::Refused(None))?;
        }
        self.write(&req::set_saved(&id, saved)).await.map(drop)
    }

    pub async fn subscribe(&self, channel_id: &str, subscribed: bool) -> Result<(), YtError> {
        let request = req::subscribe(channel_id, subscribed);
        self.write(&request).await.map(drop)
    }

    /// Every row of a playlist of the account's, each with its own slot, so that one of two copies of a song can be taken
    /// out or moved (`ownedPlaylistWhole`). An error when it can't be read to its end.
    pub async fn owned_playlist(&self, id: &str) -> Result<Vec<(Song, Option<String>)>, YtError> {
        let (songs, rows) = self.owned_rows(id).await?;
        let mut slots: HashMap<String, VecDeque<String>> = HashMap::new();
        for (id, slot) in rows {
            slots.entry(id).or_default().push_back(slot);
        }
        let with_slot = |song: Song| {
            let slot = slots.get_mut(&song.id).and_then(VecDeque::pop_front);
            (song, slot)
        };
        Ok(songs.into_iter().map(with_slot).collect())
    }

    /// The songs of a playlist of the account's and each row's video id and slot. Unlike
    /// `ownedPlaylistWhole` it reads Episodes for later too, as `playlistSlots` does.
    async fn owned_rows(&self, id: &str) -> Result<OwnedRows, YtError> {
        let id = req::bare(id);
        let res = self.of_account(&format!("VL{id}")).await?;
        let page = read::playlist(&res, id, self.api.signed_in());
        if !page.owned && id != "SE" {
            return Err(YtError::Refused(None));
        }
        let mut slots = read::slots(read::playlist_shelf(&res));
        let (mut songs, mut token) = (page.songs, page.next);
        let mut seen = HashSet::new();
        while let Some(t) = token {
            let more = self.api.continue_browse(&t).await?;
            let page = read::playlist_page(&more);
            slots.extend(read::slots(Some(&more)));
            // Pages that go round, or an empty one before the end: what is missing isn't known.
            let stuck = !seen.insert(t) || page.songs.is_empty() || songs.len() >= PLAYLIST_LIMIT;
            if stuck && page.next.is_some() {
                return Err(YtError::Refused(None));
            }
            songs.extend(page.songs);
            token = page.next;
        }
        Ok((songs, slots))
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
