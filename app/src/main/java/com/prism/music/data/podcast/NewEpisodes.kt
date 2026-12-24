package com.prism.music.data.podcast

import com.prism.music.data.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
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
    private val rss: RssPodcasts,
    played: Flow<Set<String>>,
    /** YouTube Music's "New episodes" list. Asked only when signed in. */
    private val youtube: suspend () -> List<Song>,
    /** An episode to hold on to though its feed dropped it (one under way, or playing). */
    private val keep: (String) -> Boolean,
) {
    /** Whose account is on (null: nobody's), and the last list YouTube gave with whose it is. */
    private val account = MutableStateFlow<String?>(null)
    private val theirs = MutableStateFlow<Pair<String?, List<Song>>>(null to emptyList())
    private val lock = Mutex()
    private var loadedAt = 0L
    private var loadedFor: String? = null

    /** Follows the shows themselves, so one just added (or removed) counts at once, and never lists another account's. */
    val episodes: Flow<List<Song>> = combine(rss.shows, theirs, account, played) { shows, (whose, list), account, played ->
        // YouTube's rows carry no date to sort the two together by, so the feeds' (which do) go first.
        (recentRss(shows, System.currentTimeMillis()) + if (whose == account) list else emptyList()).filter { it.id !in played }
    }

    /**
     * Asks the feeds and YouTube again, when what's here is older than [STALE_MS] or for another [account] (null when
     * signed out: YouTube isn't asked). A feed that can't answer keeps what it had.
     */
    suspend fun refresh(account: String?) {
        this.account.value = account
        lock.withLock {
            val now = System.currentTimeMillis()
            if (now - loadedAt < STALE_MS && account == loadedFor) return
            withContext(Dispatchers.IO) {
                // YouTube's answer shows as it comes, whatever the feeds take.
                if (account != null) launch { theirs.value = account to runCatching { youtube() }.getOrDefault(emptyList()) }
                // ponytail: one feed after another; ask them together if someone with many shows finds this slow.
                rss.shows.value.filter { now - it.refreshedAt > STALE_MS }.forEach { show ->
                    runCatching { rss.refresh(show.id, keep) }
                }
            }
            loadedAt = now
            loadedFor = account
        }
    }

    companion object {
        private const val STALE_MS = 30 * 60_000L
        private const val RECENT_MS = 14 * 24 * 3_600_000L

        /** The feeds' episodes of the last [RECENT_MS], newest first. One with no date isn't known to be new. */
        internal fun recentRss(shows: List<RssShow>, now: Long): List<Song> = shows
            .flatMap { show -> show.episodes.filter { (it.publishedAt ?: 0L) > now - RECENT_MS }.map { it to show } }
            .sortedByDescending { it.first.publishedAt }
            .map { (episode, show) -> episode.song(show) }
    }
}
