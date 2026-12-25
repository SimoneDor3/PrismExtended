package com.prism.music.data.podcast

import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * New episodes of the listener's shows (Home's section, and Podcasts'): what the shows added by RSS published in the last
 * [RECENT_MS], and YouTube Music's own "New episodes" list for the shows the account follows. Without the ones played.
 * Shared with Prism for Windows as it is (desktop/build.gradle.kts), so it's given what it needs.
 */
class NewEpisodes(
    /** The shows added by RSS. Asked for off the main thread only: the first time reads their whole file. */
    private val rss: () -> RssPodcasts,
    played: Flow<Set<String>>,
    /** YouTube Music's "New episodes" list. Asked only when signed in. */
    private val youtube: suspend () -> List<Song>,
    /** An episode to hold on to though its feed dropped it (one under way, or playing). */
    private val keep: (String) -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** Whose account is on (null: nobody's), and the last list YouTube gave with whose it is. */
    private val account = MutableStateFlow<String?>(null)
    private val theirs = MutableStateFlow<Pair<String?, List<Song>>>(null to emptyList())
    private val lock = Mutex()
    private var feedsAt = 0L
    /** When YouTube is next asked for [askedFor]'s list. */
    private var askYouTubeAt = 0L
    private var askedFor: String? = null

    private val shows = flow { emitAll(withContext(Dispatchers.IO) { rss() }.shows) }

    /** Follows the shows themselves, so one just added (or removed) counts at once, and never lists another account's. */
    val episodes: Flow<List<Song>> = combine(shows, theirs, account, played) { shows, (whose, list), account, played ->
        // YouTube's rows carry no date to sort the two together by, so the feeds' (which do) go first.
        (recentRss(shows, now()) + if (whose == account) list else emptyList()).filter { it.id !in played }
    }

    /**
     * Asks the feeds and YouTube again, when what's here is older than [STALE_MS] or for another [account] (null when
     * signed out: YouTube isn't asked). What can't answer keeps what it had, and YouTube is asked again after [RETRY_MS].
     */
    suspend fun refresh(account: String?) {
        this.account.value = account
        lock.withLock {
            val now = now()
            val askYouTube = account != null && (account != askedFor || now >= askYouTubeAt)
            val askFeeds = now - feedsAt >= STALE_MS
            withContext(Dispatchers.IO) {
                // YouTube's answer shows as it comes, whatever the feeds take.
                if (askYouTube) launch {
                    val answer = runCatching { youtube() }.onSuccess { theirs.value = account to it }
                    askedFor = account
                    askYouTubeAt = now + if (answer.isSuccess) STALE_MS else RETRY_MS
                }
                // ponytail: one feed after another; ask them together if someone with many shows finds this slow.
                if (askFeeds) rss().let { rss ->
                    rss.shows.value.filter { now - it.refreshedAt > STALE_MS }.forEach { show ->
                        runCatching { rss.refresh(show.id, keep) }
                    }
                }
            }
            if (askFeeds) feedsAt = now
        }
    }

    companion object {
        private const val STALE_MS = 30 * 60_000L
        private const val RETRY_MS = 30_000L
        private const val RECENT_MS = 14 * 24 * 3_600_000L

        /**
         * Which account and channel is on, for [refresh]; null when signed out. Its data sync id alone once known: names
         * don't tell two channels apart, and the name and email are filled in (and reworded) after the sign-in.
         */
        fun accountKey(s: AppSettings): String? = if (!s.isLoggedIn) null else s.dataSyncId.ifBlank { "user ${s.authUser}" }

        /** The feeds' episodes of the last [RECENT_MS], newest first. One with no date isn't known to be new. */
        internal fun recentRss(shows: List<RssShow>, now: Long): List<Song> = shows
            .flatMap { show -> show.episodes.filter { (it.publishedAt ?: 0L) > now - RECENT_MS }.map { it to show } }
            .sortedByDescending { it.first.publishedAt }
            .map { (episode, show) -> episode.song(show) }
    }
}
