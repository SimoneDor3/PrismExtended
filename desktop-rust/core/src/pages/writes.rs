//! What the listener changes in their account: likes, playlists, what is saved and who is followed
//! (`LibraryRepository.kt`, `CollectionScreen.kt`, `PlaylistPicker.kt`). A change shows at once, is sent after the ones
//! before it, and is undone here when YouTube Music doesn't take it.

use super::{Collection, LIST_LIMIT, MOST_SONGS, Page, Place, Shared, at_most, lock, within};
use crate::library::{self, is_own, list_name, plain};
use crate::like_waiting::WaitingLike;
use crate::my_library::Account;
use crate::search::{Paging, trouble};
use crate::stream::is_video_id;
use crate::ytm::YtError;
use crate::ytm::model::{BrowseItem, CollectionPage, Song};
use crate::ytm::music::Music;
use std::collections::HashSet;
use std::pin::Pin;
use std::sync::Arc;
use tokio::sync::mpsc::{UnboundedReceiver, UnboundedSender};

/// Songs that a playlist is made with; the others are added to it (`PlaylistPicker.kt`).
const FIRST_SONGS: usize = 50;
/// YouTube's own limits.
pub const LONGEST_NAME: usize = 150;
pub const LONGEST_ABOUT: usize = 5_000;

type Job = Pin<Box<dyn Future<Output = ()> + Send>>;
pub(super) type Jobs = UnboundedReceiver<Job>;

/// The changes still to be sent, and what to read again after the last of them.
pub(super) struct Writes {
    jobs: UnboundedSender<Job>,
    pending: usize,
    /// How many there were.
    count: u64,
    pages: HashSet<Place>,
    lists: bool,
}

impl Writes {
    pub(super) fn new() -> (Writes, Jobs) {
        let (jobs, inbox) = tokio::sync::mpsc::unbounded_channel();
        let writes = Writes {
            jobs,
            pending: 0,
            count: 0,
            pages: HashSet::new(),
            lists: false,
        };
        (writes, inbox)
    }

    /// The number of the last change, when none is on its way.
    fn quiet(&self) -> Option<u64> {
        (self.pending == 0).then_some(self.count)
    }
}

/// Sends the changes one after another, so that YouTube Music gets them in the listener's order.
// shortcut: they live in memory, so all but likes are lost when Prism closes first; keep them once offline edits are asked for.
pub(super) async fn run(me: Arc<Shared>, mut jobs: Jobs) {
    while let Some(job) = jobs.recv().await {
        job.await;
        let (pages, lists) = {
            let mut w = lock(&me.writes);
            w.pending -= 1;
            if w.pending > 0 {
                continue;
            }
            (std::mem::take(&mut w.pages), std::mem::take(&mut w.lists))
        };
        for place in pages {
            tokio::spawn(read_page(me.clone(), place));
        }
        if lists {
            tokio::spawn(read_lists(me.clone()));
        }
    }
}

/// Reads an open playlist again, whole, and shows it unless the listener changed something meanwhile.
async fn read_page(me: Arc<Shared>, place: Place) {
    let Place::Playlist(id) = &place else {
        return;
    };
    loop {
        let count = {
            let mut w = lock(&me.writes);
            let Some(count) = w.quiet() else {
                w.pages.insert(place);
                return;
            };
            count
        };
        let music = (me.music)();
        // Without an answer the page stays as the listener left it.
        let Ok(page) = within(music.playlist(id)).await else {
            return;
        };
        let mut new = me.collected(page);
        let mut seen = HashSet::new();
        while let Some(token) = new.page.next.take()
            && new.page.songs.len() < MOST_SONGS
            && seen.insert(token.clone())
        {
            match within(music.playlist_page(&token)).await {
                Ok(chunk) if !chunk.songs.is_empty() => me.join(&mut new, chunk),
                Ok(_) => {}
                Err(_) => return,
            }
        }
        new.paging = Paging::Idle;
        if !me.is_current(&music) {
            return;
        }
        if lock(&me.writes).quiet() == Some(count) {
            return me.edit(&place, |c| *c = new);
        }
    }
}

async fn read_lists(me: Arc<Shared>) {
    let music = (me.music)();
    if let Ok(all) = at_most(LIST_LIMIT, music.library_playlists()).await {
        let now = me.now();
        me.edit_account(&music, |a| a.playlists_came(all, now));
        me.keep_account(&music);
    }
}

/// Why a change didn't go through, as a sentence to follow another; empty when there is nothing to say.
fn because(e: &YtError) -> String {
    match e {
        YtError::NotSignedIn => " You are signed out.".into(),
        YtError::Refused(Some(why)) => format!(" {why}"),
        e => trouble(e)
            .reason()
            .map_or(String::new(), |r| format!(" {r}")),
    }
}

impl Shared {
    pub(super) fn now(&self) -> i64 {
        (self.clock)() as i64
    }

    /// The account to change, when someone is signed in.
    pub(super) fn signed_in(&self) -> Option<Arc<Music>> {
        let music = (self.music)();
        music.signed_in().then_some(music)
    }

    /// Sends a change after those before it; `then` shows what came of it. Neither happens in another account.
    fn send<T, F>(
        self: &Arc<Self>,
        music: Arc<Music>,
        ask: impl FnOnce(Arc<Music>) -> F + Send + 'static,
        then: impl FnOnce(&Arc<Shared>, &Arc<Music>, Result<T, YtError>) + Send + 'static,
    ) where
        F: Future<Output = Result<T, YtError>> + Send + 'static,
    {
        let me = self.clone();
        let job = Box::pin(async move {
            if !me.is_current(&music) {
                return;
            }
            let done = at_most(LIST_LIMIT, ask(music.clone())).await;
            if me.is_current(&music) {
                if let Err(e) = &done {
                    eprintln!("Prism: the account could not be changed: {e}");
                }
                then(&me, &music, done);
            }
        });
        let mut w = lock(&self.writes);
        w.pending += 1;
        w.count += 1;
        // The worker is there as long as this is asked.
        let _ = w.jobs.send(job);
    }

    /// Changes the account's lists as they are here, and keeps them.
    fn edit_lists(&self, music: &Arc<Music>, edit: impl FnOnce(&mut Account)) {
        self.edit_account(music, edit);
        self.keep_account(music);
    }

    /// The open page of a playlist, whichever way its id is written.
    fn page_of(&self, list: &str) -> Option<Place> {
        let state = self.state();
        let mut all = state.pages.iter().map(|(place, _)| place);
        all.find(|p| matches!(p, Place::Playlist(id) if plain(id) == plain(list)))
            .cloned()
    }

    /// The playlist is read again after the last change.
    fn stale(&self, list: &str) {
        let place = self.page_of(list);
        let mut w = lock(&self.writes);
        w.pages.extend(place);
        w.lists = true;
    }

    /// Shows one of Prism's own playlists as it is now.
    pub(super) fn show_own(&self, list: &str) {
        let place = Place::Playlist(list.into());
        let page = self.read("a playlist", |db| library::own_page(db, list));
        if let Some(page) = page {
            self.edit(&place, |c| *c = self.collected(page));
        }
    }

    // ------------------------------------------------------------ songs

    /// `LibraryRepository.likeNow`.
    pub(super) fn like(self: &Arc<Self>, song: Song, on: bool, say: bool) {
        let done = match on {
            true => "Added to liked songs",
            false => "Removed from liked songs",
        };
        let done = say.then_some(done);
        let Some(music) = self.signed_in() else {
            return self.arrange(done, |db, now| library::like(db, &song, on, now));
        };
        if !is_video_id(&song.id) {
            return self.say("That couldn't be saved.".into());
        }
        let (now, id) = (self.now(), song.id.clone());
        self.read_yours();
        self.edit_lists(&music, |a| {
            a.liked.retain(|s| s.id != song.id);
            let waiting = WaitingLike {
                liked: on,
                at: now,
                tries: 1,
                told: false,
            };
            a.waiting.insert(song.id.clone(), waiting);
            if on {
                a.liked.insert(0, song);
            }
        });
        if let Some(done) = done {
            self.say(done.into());
        }
        self.send_like(music, id, on);
    }

    /// One that fails waits: it goes again with the next reading of the account.
    pub(super) fn send_like(self: &Arc<Self>, music: Arc<Music>, id: String, on: bool) {
        self.send(
            music,
            move |m| async move { m.like(&id, on).await },
            |me, _, done| {
                if let Err(e) = done {
                    me.say(format!("Couldn't sync like.{}", because(&e)));
                }
            },
        );
    }

    /// `LibraryRepository.setDisliked`: a song that isn't for the listener isn't liked either.
    pub(super) fn dislike(self: &Arc<Self>, song: Song, on: bool) {
        let done = match on {
            true => "Got it — Prism will steer clear of this song",
            false => "Prism may play this song again",
        };
        if on && self.state().yours.liked.contains(&song.id) {
            self.like(song.clone(), false, false);
        }
        self.arrange(Some(done), |db, now| {
            library::dislike(db, &song.id, on, now)
        });
        if let Some(music) = self.signed_in().filter(|_| is_video_id(&song.id)) {
            let ask = move |m: Arc<Music>| async move { m.dislike(&song.id, on).await };
            // It only teaches YouTube's own recommendations: Prism keeps to it either way.
            self.send(music, ask, |_, _, _| {});
        }
    }

    // ------------------------------------------------------------ playlists

    /// Adds `songs` to a playlist of the account's.
    pub(super) fn add_there(self: &Arc<Self>, music: Arc<Music>, list: String, songs: &[Song]) {
        let ids: Vec<String> = songs.iter().map(|s| s.id.clone()).collect();
        let name = {
            let yours = self.state().yours.clone();
            let mut all = yours.playlists.iter();
            let item = all.find(|i| plain(i.id()) == plain(&list));
            item.map_or("the playlist".into(), |i| i.title().to_owned())
        };
        let of = list.clone();
        self.send(
            music,
            move |m| async move { m.add_to_playlist(&of, &ids).await },
            move |me, _, done| {
                me.stale(&list);
                me.say(match done {
                    Ok(add) => added(&name, add.added, add.refused),
                    Err(e) => format!("Couldn't add to {name}.{}", because(&e)),
                });
            },
        );
    }

    /// A new playlist in the account, with `songs` in it.
    pub(super) fn new_there(
        self: &Arc<Self>,
        music: Arc<Music>,
        name: &str,
        privacy: &str,
        songs: &[Song],
    ) {
        let name: String = list_name(name).chars().take(LONGEST_NAME).collect();
        let privacy = match privacy {
            "PUBLIC" | "UNLISTED" => privacy.to_owned(),
            _ => "PRIVATE".into(),
        };
        let ids: Vec<String> = songs.iter().map(|s| s.id.clone()).collect();
        let art = songs.first().and_then(|s| s.thumbnail.clone());
        let title = name.clone();
        let ask = move |m: Arc<Music>| async move {
            let (first, rest) = ids.split_at(ids.len().min(FIRST_SONGS));
            let id = m.create_playlist(&title, first, "", &privacy).await?;
            let id = id.filter(|id| !id.trim().is_empty());
            let id = id.ok_or(YtError::Refused(None))?;
            let first = crate::ytm::req::video_ids_for(first).len();
            let left_out = ids.len().min(FIRST_SONGS) - first;
            // It is made: what doesn't go in after that is only told.
            let more = match rest {
                [] => Ok(Default::default()),
                rest => m.add_to_playlist(&id, rest).await,
            };
            let (more, refused) = more.map_or((0, rest.len()), |a| (a.added, a.refused));
            Ok((id, first + more, left_out + refused))
        };
        let picked = !songs.is_empty();
        self.send(music, ask, move |me, music, done| match done {
            Ok((id, count, refused)) => {
                let item = BrowseItem::Playlist {
                    id: plain(&id).into(),
                    title: name.clone(),
                    subtitle: crate::my_library::count_of(count, "song"),
                    thumbnail: art,
                    is_mix: false,
                    seed_video_id: None,
                    params: None,
                    owned: true,
                };
                let now = me.now();
                me.edit_lists(music, |a| a.put(item, now));
                // For YouTube's own cover and count.
                lock(&me.writes).lists = true;
                me.say(match picked {
                    true => added(&name, count, refused),
                    false => "Playlist made".into(),
                });
            }
            Err(e) => {
                // It may have been made all the same.
                lock(&me.writes).lists = true;
                me.say(format!("Couldn't make the playlist.{}", because(&e)));
            }
        });
    }

    pub(super) fn remove(self: &Arc<Self>, place: Place, song: String) {
        let Some((id, page)) = self.playlist(&place) else {
            return;
        };
        let title = page.page.title.clone();
        let done = format!("Removed from {title}");
        if is_own(&id) {
            self.arrange(Some(&done), |db, now| {
                library::remove_song(db, &id, &song, now)
            });
            return self.show_own(&id);
        }
        let slot = page.page.set_video_ids.get(&song).cloned();
        let at = page.page.songs.iter().position(|s| s.id == song);
        let (Some(music), Some(slot), Some(at)) = (self.signed_in(), slot, at) else {
            return self.say("Couldn't remove it. Open the playlist again and retry.".into());
        };
        let (taken, twice) = (page.page.songs[at].clone(), page.twice);
        self.edit(&place, |c| c.page.songs.retain(|s| s.id != song));
        self.send(
            music,
            move |m| async move { m.remove_from_playlist(&id, &song, Some(&slot)).await },
            move |me, _, removed| {
                lock(&me.writes).lists = true;
                match removed {
                    Ok(()) => me.say(done),
                    Err(e) => {
                        me.edit(&place, |c| {
                            let songs = &mut c.page.songs;
                            if songs.iter().all(|s| s.id != taken.id) {
                                songs.insert(at.min(songs.len()), taken);
                            }
                        });
                        me.say(format!("Couldn't remove it.{}", because(&e)));
                        lock(&me.writes).pages.insert(place);
                        return;
                    }
                }
                if twice {
                    // The other copy is still in it.
                    lock(&me.writes).pages.insert(place);
                }
            },
        );
    }

    /// Moves a song just before another, or to the end.
    pub(super) fn reorder(self: &Arc<Self>, place: Place, song: String, before: Option<String>) {
        let Some((id, page)) = self.playlist(&place) else {
            return;
        };
        let of = |s: &Song| s.id.clone();
        if is_own(&id) {
            self.arrange(None, |db, now| {
                library::move_song(db, &id, &song, before.as_deref(), now)
            });
            return self.show_own(&id);
        }
        if page.paging != Paging::Idle {
            let wait = "Wait a moment: the rest of the songs are still loading";
            return self.say(wait.into());
        }
        if page.twice {
            let twice = "This playlist has a song in it twice, so it can only be rearranged on YouTube Music";
            return self.say(twice.into());
        }
        let slot = |id: &String| page.page.set_video_ids.get(id).cloned();
        let to = before.as_ref().map(slot);
        let (Some(music), Some(from), None | Some(Some(_))) = (self.signed_in(), slot(&song), &to)
        else {
            return self.say("Couldn't move it here. Open the playlist again and retry.".into());
        };
        let to = to.flatten();
        let at = page.page.songs.iter().position(|s| s.id == song);
        let was_before = at.and_then(|at| page.page.songs.get(at + 1)).map(of);
        let move_to = |me: &Shared, before: Option<&str>| {
            me.edit(&place, |c| {
                library::move_before(&mut c.page.songs, |s| &s.id, &song, before);
            });
        };
        move_to(self, before.as_deref());
        let (place, song) = (place.clone(), song.clone());
        self.send(
            music,
            move |m| async move { m.move_playlist_item(&id, &from, to.as_deref()).await },
            move |me, _, moved| {
                if let Err(e) = moved {
                    me.edit(&place, |c| {
                        let back = was_before.as_deref();
                        library::move_before(&mut c.page.songs, |s| &s.id, &song, back);
                    });
                    me.say(format!("Couldn't move it.{}", because(&e)));
                    // What is there may have changed elsewhere.
                    lock(&me.writes).pages.insert(place);
                }
            },
        );
    }

    /// Its name, description and who can open it, `None` for what stays; a blank name leaves the one it has.
    pub(super) fn describe(
        self: &Arc<Self>,
        place: Place,
        title: Option<String>,
        about: Option<String>,
        privacy: Option<String>,
    ) {
        let Some((id, _)) = self.playlist(&place) else {
            return;
        };
        if is_own(&id) {
            self.arrange(Some("Saved"), |db, now| {
                library::edit_list(db, &id, title.as_deref(), about.as_deref(), now)
            });
            return self.show_own(&id);
        }
        let Some(music) = self.signed_in() else {
            return self.say(format!("Couldn't save.{}", because(&YtError::NotSignedIn)));
        };
        // Not compared with the page: a change to it may still be on its way.
        let cut = |t: String, most: usize| t.trim().chars().take(most).collect::<String>();
        let title = title
            .map(|t| cut(t, LONGEST_NAME))
            .filter(|t| !t.is_empty());
        let about = about.map(|t| cut(t, LONGEST_ABOUT));
        let privacy = privacy.filter(|p| ["PRIVATE", "UNLISTED", "PUBLIC"].contains(&&**p));
        if title.is_none() && about.is_none() && privacy.is_none() {
            return;
        }
        let new = (title.clone(), about.clone(), privacy.clone());
        self.send(
            music,
            move |m| async move {
                let (title, about, privacy) = &new;
                m.edit_playlist(&id, title.as_deref(), about.as_deref(), privacy.as_deref())
                    .await
            },
            move |me, music, saved| {
                if let Err(e) = saved {
                    return me.say(format!("Couldn't save.{}", because(&e)));
                }
                if let Some(title) = &title {
                    me.edit_lists(music, |a| a.rename(place.id(), title));
                }
                me.edit(&place, |c| {
                    c.page.title = title.unwrap_or_else(|| std::mem::take(&mut c.page.title));
                    if let Some(about) = about {
                        c.page.description = Some(about).filter(|a| !a.is_empty());
                    }
                    c.page.privacy = privacy.or_else(|| c.page.privacy.take());
                });
                me.say("Saved".into());
            },
        );
    }

    /// Deletes a playlist of the listener's, or takes someone else's, or an album, out of their library.
    pub(super) fn delete(self: &Arc<Self>, item: BrowseItem) {
        let (id, title) = (item.id().to_owned(), item.title().to_owned());
        if is_own(&id) {
            let pin = Place::Playlist(id.clone()).pin();
            self.arrange(Some(&format!("Deleted {title}")), |db, now| {
                library::pin(db, &pin, "", None, false, now)?;
                library::delete_list(db, &id, now)
            });
            return self.close(&id);
        }
        let owned = matches!(item, BrowseItem::Playlist { owned: true, .. });
        if !owned {
            let as_ids = self.saved_as(&item, None, false);
            return self.keep_there(item, as_ids, false);
        }
        let Some(music) = self.signed_in() else {
            return self.say(format!(
                "Couldn't delete {title}.{}",
                because(&YtError::NotSignedIn)
            ));
        };
        let now = self.now();
        let mut at = None;
        self.edit_lists(&music, |a| at = a.take_out(&item, now));
        self.close(&id);
        let pin = Place::Playlist(id.clone()).pin();
        self.send(
            music,
            move |m| async move { m.delete_playlist(&id).await },
            move |me, music, deleted| match deleted {
                Ok(()) => {
                    let done = format!("Deleted {title}");
                    me.arrange(Some(&done), |db, now| {
                        library::pin(db, &pin, "", None, false, now).map(|()| true)
                    });
                }
                Err(e) => {
                    me.edit_lists(music, |a| a.put_back(item, at));
                    me.say(format!("Couldn't delete {title}.{}", because(&e)));
                }
            },
        );
    }

    /// Its page is not shown from memory again.
    fn close(&self, list: &str) {
        if let Some(place) = self.page_of(list) {
            self.change(|s| s.pages.retain(|(p, _)| *p != place));
        }
    }

    /// The page's album or playlist into the library, or out of it (`setSaved`).
    pub(super) fn save(self: &Arc<Self>, place: &Place, on: bool) {
        let state = self.state();
        let Some(Page::Collection(c)) = state.page(place) else {
            return;
        };
        if on && self.signed_in().is_none() {
            return self.arrange(Some(SAVED), |db, now| {
                library::save(db, &c.page, on, now).map(|()| true)
            });
        }
        let item = library::item(&c.page);
        let as_ids = self.saved_as(&item, Some(&c.page), on);
        self.keep_there(item, as_ids, on);
    }

    /// The ids that YouTube Music may save it by, the likeliest first: it refuses an album's own. An album can be in the
    /// library as another edition of the one that opens, so that both go out (`removeAlbum`).
    fn saved_as(&self, item: &BrowseItem, page: Option<&CollectionPage>, on: bool) -> Vec<String> {
        let BrowseItem::Album {
            id, playlist_id, ..
        } = item
        else {
            return vec![item.id().to_owned()];
        };
        let state = self.state();
        let listed = state.yours.albums.iter().find_map(|i| match i {
            BrowseItem::Album {
                id: its,
                playlist_id,
                ..
            } if its == id => playlist_id.clone(),
            _ => None,
        });
        let library = page.and_then(|p| p.library_id.clone());
        let mut ids: Vec<String> = Vec::new();
        for id in [
            library.or(playlist_id.clone()),
            playlist_id.clone(),
            listed.filter(|_| !on),
        ] {
            ids.extend(id.filter(|id| !ids.contains(id)));
        }
        ids
    }

    /// `as_ids`: see [Shared::saved_as]. What this PC has of it goes too.
    fn keep_there(self: &Arc<Self>, item: BrowseItem, as_ids: Vec<String>, on: bool) {
        let done = if on {
            SAVED
        } else {
            "Removed from your library"
        };
        let id = item.id().to_owned();
        let music = self.signed_in();
        let mut was_here = false;
        if !on {
            let done = music.is_none().then_some(done);
            self.arrange(done, |db, now| {
                was_here = library::unsave(db, &id, now)?;
                Ok(true)
            });
        }
        let Some(music) = music else {
            return;
        };
        let now = self.now();
        let mut at = None;
        self.edit_lists(&music, |a| match on {
            true => a.put(item.clone(), now),
            false => at = a.take_out(&item, now),
        });
        self.mark_saved(&id, on);
        let album = matches!(item, BrowseItem::Album { .. }).then(|| id.clone());
        self.send(
            music,
            move |m| async move { set_saved(&m, &album, &as_ids, on).await },
            move |me, music, saved| match saved {
                Ok(()) => me.say(done.into()),
                Err(e) => {
                    me.edit_lists(music, |a| match on {
                        true => a.forget(&id),
                        false => a.put_back(item, at),
                    });
                    if was_here {
                        me.arrange(None, |db, now| library::resave(db, &id, now));
                    }
                    me.mark_saved(&id, !on);
                    me.say(format!("Couldn't update your library.{}", because(&e)));
                }
            },
        );
    }

    fn mark_saved(&self, id: &str, on: bool) {
        let state = self.state();
        let places = state.pages.iter().map(|(place, _)| place);
        let its = |p: &&Place| {
            matches!(p, Place::Album(_) | Place::Playlist(_)) && plain(p.id()) == plain(id)
        };
        for place in places.filter(its) {
            self.edit(place, |c| c.page.saved_to_library = Some(on));
        }
    }

    /// Follows the artist here, and in the account.
    pub(super) fn star(self: &Arc<Self>, place: &Place, on: bool) {
        let state = self.state();
        let Some(Page::Artist(a)) = state.page(place) else {
            return;
        };
        let name = a.page.name.clone();
        let done = match on {
            true => format!("Following {name}"),
            false => format!("No longer following {name}"),
        };
        self.arrange(Some(&done), |db, now| library::star(db, &a.page, on, now));
        if let Some(music) = self.signed_in() {
            let channel = a.page.channel_id.clone().unwrap_or(a.page.id.clone());
            self.send(
                music,
                move |m| async move { m.subscribe(&channel, on).await },
                move |me, _, done| {
                    if let Err(e) = done {
                        let why = because(&e);
                        me.say(format!("Couldn't update {name} on YouTube Music.{why}"));
                    }
                },
            );
        }
    }

    /// A playlist's page that the listener can change.
    fn playlist(&self, place: &Place) -> Option<(String, Arc<Collection>)> {
        match (place, self.state().page(place)) {
            (Place::Playlist(id), Some(Page::Collection(c))) if c.page.owned => {
                Some((id.clone(), c.clone()))
            }
            _ => None,
        }
    }
}

const SAVED: &str = "Saved to your library";

/// `setSaved`, and `removeAlbum` for the `album` of this id: saved by one of `as_ids`, or taken out by all of them, and
/// then looked for.
async fn set_saved(
    music: &Music,
    album: &Option<String>,
    as_ids: &[String],
    on: bool,
) -> Result<(), YtError> {
    let mut done = Err(YtError::Refused(None));
    for id in as_ids {
        match music.set_saved(id, on).await {
            Ok(()) => done = Ok(()),
            Err(e) if done.is_err() => done = Err(e),
            Err(_) => {}
        }
        if on && done.is_ok() {
            break;
        }
    }
    if let (Ok(()), false, Some(album)) = (&done, on, album)
        && let Ok(all) = music.library_albums().await
        && all.iter().any(|i| i.id() == album)
    {
        return Err(YtError::Refused(None));
    }
    done
}

/// `addedMessage` of `PlaylistPicker.kt`, with the songs that didn't go in.
pub(super) fn added(name: &str, added: usize, refused: usize) -> String {
    let done = match added {
        0 if refused > 0 => return format!("Couldn't add to {name}."),
        0 => return format!("Already in {name}"),
        1 => format!("Added to {name}"),
        n => format!("Added {n} songs to {name}"),
    };
    match refused {
        0 => done,
        1 => format!("{done}. 1 song couldn't be added."),
        n => format!("{done}. {n} songs couldn't be added."),
    }
}
