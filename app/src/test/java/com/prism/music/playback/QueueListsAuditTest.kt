package com.prism.music.playback

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.prism.music.PrismApp
import com.prism.music.data.model.Song
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.random.Random

/**
 * 1.9.1 audit, B1, B2 and B5: [PlayerConnection]'s queue, up next and played lists are made again only when the queue, its
 * order or the place in it changes, and must be what a full rebuild gives after any change; many songs go out at once.
 */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class QueueListsAuditTest {
    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private val c get() = app.container
    private lateinit var player: ExoPlayer

    private fun song(n: Int, title: String = "Song $n") = Song("s$n", title, durationSec = 200)
    private fun songs(n: Int) = (0 until n).map { song(it) }
    private val playlist = QueueSource(QueueKind.PLAYLIST, "A playlist", originId = "PLtest")

    @Before fun setUp() {
        runBlocking { c.settings.editNow { it.clear() } }
        player = ExoPlayer.Builder(app).build()
        player.setShuffleOrder(HistoryShuffleOrder(IntArray(0)) { player.currentMediaItemIndex })
        c.player.testPlayer = player
        player.addListener(c.player)
        c.queue.smartShuffle.value = false
        forget()
    }

    @After fun tearDown() {
        player.removeListener(c.player)
        c.player.testPlayer = null
        player.release()
        forget()
        runBlocking { c.settings.editNow { it.clear() } }
    }

    private fun forget() { c.queue.userQueued.value = emptySet(); c.queue.autoplayStart.value = -1 }

    private fun ids() = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }

    /** The lists made from nothing but the player, as they were on every event before. */
    private fun rebuilt(): Triple<List<QueueEntry>, List<Int>, List<Int>> {
        val seen = HashMap<String, Int>()
        val queue = (0 until player.mediaItemCount).mapNotNull { i ->
            val mi = player.getMediaItemAt(i)
            val n = seen.merge(mi.mediaId, 1, Int::plus) ?: 1
            mi.toSong()?.let { QueueEntry(i, it, "${mi.mediaId}#$n", mi.queuedMark) }
        }
        val tl = player.currentTimeline
        fun walk(step: (Int) -> Int) = buildList {
            if (tl.isEmpty || player.currentMediaItemIndex !in 0 until tl.windowCount) return@buildList
            var i = step(player.currentMediaItemIndex)
            while (i != C.INDEX_UNSET && size < tl.windowCount) { add(i); i = step(i) }
        }
        return Triple(
            queue,
            walk { tl.getNextWindowIndex(it, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled) },
            walk { tl.getPreviousWindowIndex(it, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled) }.asReversed(),
        )
    }

    private fun sameAsRebuilt(after: String) {
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle() // the player tells of a change in a message
        val (queue, next, played) = rebuilt()
        assertEquals("queue after $after", queue, c.player.queue.value)
        assertEquals("up next after $after", next, c.player.upNext.value)
        assertEquals("played after $after", played, c.player.played.value)
        assertEquals("index after $after", player.currentMediaItemIndex, c.player.currentIndex.value)
        assertEquals("current after $after", player.currentMediaItem?.toSong(), c.player.currentSong.value)
    }

    @Test fun theListsAreWhatAFullRebuildGivesAfterAnyChange() {
        for (seed in 1..12) {
            val r = Random(seed)
            // The same songs again and again (copies), some marked as queued, some items with no song in them.
            fun item(): MediaItem = when (r.nextInt(12)) {
                0 -> MediaItem.Builder().setMediaId("s${r.nextInt(15)}").setUri("file:///none").build()
                in 1..3 -> song(r.nextInt(15)).toMediaItem().withQueuedMark(true)
                else -> song(r.nextInt(15)).toMediaItem()
            }
            fun any() = r.nextInt(player.mediaItemCount)
            player.setMediaItems(List(12) { item() }, r.nextInt(12), 0)
            sameAsRebuilt("seed $seed: a new queue")
            repeat(150) { step ->
                val n = player.mediaItemCount
                val what = if (n < 3) 0 else r.nextInt(18)
                when (what) {
                    0 -> player.addMediaItems(List(4) { item() })
                    1 -> player.addMediaItem(r.nextInt(n + 1), item())
                    2 -> player.addMediaItem(player.currentMediaItemIndex + 1, item())
                    3 -> player.removeMediaItem(any())
                    4 -> { val from = any(); player.removeMediaItems(from, (from + 1 + r.nextInt(3)).coerceAtMost(n)) }
                    5 -> player.moveMediaItem(any(), any())
                    // Swapped for its video, or back; the same song under another title (a cover or an edit taken up).
                    6 -> any().let { i -> player.getMediaItemAt(i).toSong()?.let { player.replaceKeepingOrder(i, it.toMediaItem("video-${it.id}")) } }
                    7 -> any().let { i -> player.getMediaItemAt(i).toSong()?.let { player.replaceKeepingOrder(i, it.toMediaItem()) } }
                    8 -> player.currentMediaItemIndex.let { i -> player.getMediaItemAt(i).toSong()?.let { player.replaceKeepingOrder(i, it.copy(title = "Edited $step").toMediaItem()) } }
                    9 -> player.shuffleModeEnabled = !player.shuffleModeEnabled
                    10 -> player.setShuffleOrder(HistoryShuffleOrder.shuffled(n, player.currentMediaItemIndex) { player.currentMediaItemIndex })
                    11 -> player.repeatMode = r.nextInt(3)
                    12 -> player.seekTo(any(), 0)
                    13 -> if (player.hasNextMediaItem()) player.seekToNextMediaItem()
                    14 -> player.volume = r.nextFloat()
                    15 -> c.player.removeMany(List(4) { any() })
                    16 -> c.player.clearAfter(any())
                    17 -> if (r.nextInt(3) == 0) c.player.clearUpcoming() else player.setMediaItems(List(8) { item() }, r.nextInt(8), 0)
                }
                sameAsRebuilt("seed $seed, step $step, change $what")
            }
            player.clearMediaItems()
            sameAsRebuilt("seed $seed: emptied")
        }
    }

    @Test fun aFadeReadsNoSongAgain() {
        var told = 0
        val ear = object : Player.Listener { override fun onVolumeChanged(volume: Float) { told++ } }
        player.addListener(ear)
        val before = c.player.songReads
        player.setMediaItems(songs(1_000).map { it.toMediaItem() })
        assertEquals("each song once", 1_000, c.player.songReads - before)

        val read = c.player.songReads
        val queue = c.player.queue.value
        for (i in 1..50) player.volume = i / 100f
        assertEquals("the volume did change", 50, told)
        assertEquals(read, c.player.songReads)
        assertSame(queue, c.player.queue.value)
        // Nor do play and pause, the next song or Shuffle; a song added is the only one read.
        player.play(); player.pause(); player.seekToNextMediaItem(); player.shuffleModeEnabled = true
        assertEquals(read, c.player.songReads)
        player.addMediaItem(song(1_000).toMediaItem())
        assertEquals(read + 1, c.player.songReads)
        sameAsRebuilt("it all")
        player.removeListener(ear)
    }

    /** What's left after [remove] on a made-up queue of its own ([seed]): the items, the order, the added ones, autoplay's start. */
    private fun leftAfter(seed: Int, remove: (List<Int>) -> Unit): List<Any> {
        val r = Random(seed)
        val n = 30
        player.shuffleModeEnabled = false
        player.setMediaItems(List(n) { song(r.nextInt(12)).toMediaItem().let { m -> if (r.nextInt(3) == 0) m.withQueuedMark(true) else m } }, r.nextInt(n), 0)
        player.setShuffleOrder(HistoryShuffleOrder((0 until n).shuffled(r).toIntArray()) { player.currentMediaItemIndex })
        player.shuffleModeEnabled = r.nextBoolean()
        c.queue.userQueued.value = (0 until n).map { player.getMediaItemAt(it) }.filter { it.queuedMark }.map { it.mediaId }.toSet()
        c.queue.autoplayStart.value = r.nextInt(-1, n + 1)
        val from = r.nextInt(n)
        remove(if (r.nextBoolean()) (0 until n).filter { r.nextBoolean() } else (from until n).toList())
        sameAsRebuilt("seed $seed")
        return listOf(
            ids(), (0 until player.mediaItemCount).map { player.getMediaItemAt(it).queuedMark }, player.currentMediaItemIndex,
            c.player.upNext.value, c.player.played.value, c.queue.userQueued.value, c.queue.autoplayStart.value,
        )
    }

    @Test fun manyTakenOutAtOnceLeaveWhatOneByOneDid() {
        for (seed in 1..60) {
            val oneByOne = leftAfter(seed) { all -> all.filter { it != player.currentMediaItemIndex }.sortedDescending().forEach { c.player.removeAt(it) } }
            assertEquals("seed $seed", oneByOne, leftAfter(seed) { c.player.removeMany(it) })
        }
    }

    @Test fun clearingAThousandSongsIsOneChange() {
        player.setMediaItems(songs(1_000).map { it.toMediaItem() })
        var changes = 0
        val ear = object : Player.Listener { override fun onTimelineChanged(timeline: Timeline, reason: Int) { changes++ } }
        player.addListener(ear)
        c.player.clearAfter(0)
        player.removeListener(ear)
        assertEquals(listOf("s0"), ids())
        assertEquals(1, changes)
        sameAsRebuilt("clearing")
    }

    /** Shuffled, "Clear" takes out what still plays, wherever it is in the list, and leaves what has played. */
    @Test fun clearGoesByThePlayOrder() {
        player.setMediaItems(songs(8).map { it.toMediaItem() }, 7, 0)
        player.setShuffleOrder(HistoryShuffleOrder(intArrayOf(5, 2, 7, 0, 6, 1, 3, 4)) { player.currentMediaItemIndex })
        player.shuffleModeEnabled = true
        c.queue.source.value = playlist
        c.queue.userQueued.value = setOf("s0")
        c.queue.autoplayStart.value = 6
        c.player.clearUpcoming()
        assertEquals("the current one is last in the list: nothing went", listOf("s2", "s5", "s7"), ids())
        assertEquals("s7", player.currentMediaItem?.mediaId)
        assertEquals(emptyList<Int>(), c.player.upNext.value)
        assertEquals(listOf("s5", "s2"), c.player.played.value.map { player.getMediaItemAt(it).mediaId })
        assertTrue(c.queue.userQueued.value.isEmpty())
        assertEquals(-1, c.queue.autoplayStart.value)
    }

    @Test fun clearWithShuffleOffIsAsBefore() {
        player.setMediaItems(songs(8).map { it.toMediaItem() }, 3, 0)
        c.player.clearUpcoming()
        assertEquals(listOf("s0", "s1", "s2", "s3"), ids())
        assertEquals("s3", player.currentMediaItem?.mediaId)
    }
}
