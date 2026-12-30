package com.prism.music.playback

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import com.prism.music.data.model.Song
import com.prism.music.data.stream.ForgetOnForbidden
import com.prism.music.data.stream.LinkTries
import com.prism.music.data.stream.SongStreamException
import java.util.WeakHashMap

/**
 * #845: songs whose link YouTube refuses (403, 410) as they load. A song read ahead had nobody to tell: the player
 * reports its failure only at its turn, so Media3 asked for the same refused link again every few seconds until then (56
 * times in five minutes in the listener's log). Each refusal is now told to the resolver as it comes ([forget]), so the
 * next try has a fresh link, the resolver's ways in their order; after [MAX] failures in a row the song is left alone
 * until its turn. A lookup that finds no link at all counts too: each is every way asked again.
 */
class RefusedLinks(
    private val now: () -> Long = android.os.SystemClock::elapsedRealtime,
    private val forget: (songId: String, code: Int, count: Int) -> Unit,
) {
    private class Refusals(val count: Int, val atMs: Long, val loaded: Long)

    private val songs = HashMap<String, Refusals>()
    /** The errors already told, with the song each was for (the player may report the same one later). */
    private val told = WeakHashMap<Throwable, String>()

    /** [songId]'s link was refused ([code]; null: no link was found) with [loaded] bytes in; false when it's enough. */
    fun refused(songId: String, code: Int?, loaded: Long, error: Throwable): Boolean {
        val count = synchronized(this) {
            if (code != null) told[error] = songId
            val at = now()
            songs.values.removeAll { at - it.atMs > FORGIVEN_MS }
            // More of it loaded since the last one: that link worked, and this is another one's first refusal.
            val was = songs[songId]?.takeIf { loaded <= it.loaded }
            // The most that came of it is kept: a link that gives a little and one that gives nothing, in turn, still add up.
            ((was?.count ?: 0) + 1).also { songs[songId] = Refusals(it, at, maxOf(loaded, was?.loaded ?: 0)) }
        }
        if (code != null) forget(songId, code, count)
        return count < MAX
    }

    /** The song [error] (or what it wraps) was told for, or null: not a refusal told here. */
    @Synchronized fun songOf(error: Throwable): String? = generateSequence(error) { it.cause }.firstNotNullOfOrNull { told[it] }

    /** [songId] was refused every way just now: no more tries for it. */
    @Synchronized fun spent(songId: String): Boolean =
        songs[songId]?.let { it.count >= MAX && now() - it.atMs <= FORGIVEN_MS } == true

    /** [songId] plays from something else now. */
    @Synchronized fun forgive(songId: String) { songs.remove(songId) }

    /** Another network: it may well get them. */
    @Synchronized fun clear() = songs.clear()

    companion object {
        /** The resolver's ways each with its turn ([LinkTries]), and two more: the account's link can be refused too. */
        const val MAX = 1 + LinkTries.FRESH + 2
        const val FORGIVEN_MS = 5 * 60_000L
    }
}

/**
 * Tells [refusals] of a song's refused link as it fails to load, and tries again as [inner] says until it's enough. A
 * connection that failed isn't counted: such a song is still tried until the network is back.
 */
@OptIn(UnstableApi::class)
internal class RenewRefusedLinks(
    private val inner: LoadErrorHandlingPolicy,
    private val refusals: RefusedLinks,
) : LoadErrorHandlingPolicy by inner {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val asked = loadErrorInfo.loadEventInfo.dataSpec.uri
        // A music video's sound beside its picture has its own handling ([NoteVideoLegFailures], #558), and a feed's episode
        // has one link for good, with nothing to ask afresh.
        val song = asked.takeIf { it.scheme == "prism" && it.authority == "audio" && it.getQueryParameter("leg") == null }?.lastPathSegment?.takeUnless { it.startsWith(Song.RSS_PREFIX) }
        val e = loadErrorInfo.exception
        val code = ForgetOnForbidden.refusedCode(e)
        val noLink = e is SongStreamException && !networkFailure(PlaybackException.ERROR_CODE_IO_UNSPECIFIED, e)
        if (song != null && (code != null || noLink) && !refusals.refused(song, code, loadErrorInfo.loadEventInfo.bytesLoaded, e)) return C.TIME_UNSET
        return inner.getRetryDelayMsFor(loadErrorInfo)
    }
}
