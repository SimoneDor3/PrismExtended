package com.prism.music.sync.live

import com.prism.music.connect.HandoffSnapshot
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the live view's messages take and refuse, and its clocks. Runs in both builds (desktop/build.gradle.kts copies it). */
class LiveWireTest {
    private val cover = "https://lh3.googleusercontent.com/a=w544"
    private fun song(id: String = "aaaaaaaaaaa", title: String = "Title", thumb: String? = cover) = Song(id, title, listOf(ArtistRef("Artist")), thumbnail = thumb)
    private fun now(song: Song = song(), coming: List<Song> = emptyList(), playing: Boolean = true, at: Long = 1_000, volume: Int? = 40) =
        LiveWire.out(LiveLocal.Now(song, playing, false, at, 200_000, volume = volume, coming = coming), 5_000)
    private fun said(n: LiveWire.NowOut) = LiveWire.say(LiveWire.encode(LiveWire.Say(1, n))).now!!
    private fun bad(json: String) { assertThrows(json, LiveBadMessage::class.java) { LiveWire.say(json.toByteArray()) } }
    private fun badAsk(json: String) { assertThrows(json, LiveBadMessage::class.java) { LiveWire.ask(json.toByteArray()) } }

    @Test fun whatPlaysComesThroughAsItIs() {
        val n = now(coming = List(30) { song("b".repeat(9) + "%02d".format(it)) })
        assertEquals("twenty at most", LiveWire.MOST_COMING, n.coming.size)
        assertEquals(n, said(n))
        val s = LiveWire.shown(n.song)
        assertEquals(LiveSong("aaaaaaaaaaa", "Title", "Artist", cover, LiveKind.SONG), s)
        assertEquals(LiveKind.VIDEO, LiveWire.shown(LiveWire.out(song().copy(isVideo = true))).kind)
        assertEquals(LiveKind.STATION, LiveWire.shown(LiveWire.out(song().copy(isLive = true))).kind)
        assertEquals(LiveKind.EPISODE, LiveWire.shown(LiveWire.out(song().copy(isEpisode = true))).kind)
    }

    /** A file goes by title and artist: not its id, its path or its picture, anywhere in what's sent. */
    @Test fun aFileLeavesNothingOfItself() {
        val path = "C:/Music/secret folder/a.flac"
        val file = song(Song.LOCAL_PREFIX + path, "My recording", "file:///$path")
        val sent = LiveWire.encode(LiveWire.Say(1, now(file, listOf(file)))).decodeToString()
        assertFalse(sent, listOf("secret", "flac", "C:", "file:", Song.LOCAL_PREFIX).any { it in sent })
        val s = LiveWire.shown(said(now(file)).song)
        assertEquals(LiveSong(null, "My recording", "Artist", null, LiveKind.FILE), s)
        assertTrue("drawn as a file, by title and artist", s.toSong().isLocal)
        assertEquals(s.toSong().id, s.toSong(5_000).id)
    }

    /** An episode from a feed: its id is the feed's, so it goes by title and artist too. */
    @Test fun aFeedsEpisodeLeavesOnlyTitleAndArtist() {
        val episode = song(Song.RSS_PREFIX + "0f1e2d3c", "Episode 12", "https://feeds.example/private-token/cover.jpg").copy(isEpisode = true, podcastId = "rss:feedhash")
        val sent = LiveWire.encode(LiveWire.Say(1, now(episode, listOf(episode)))).decodeToString()
        assertFalse(sent, listOf("0f1e2d3c", "feeds.example", "token", "feedhash", "rss:").any { it in sent })
        assertEquals(LiveSong(null, "Episode 12", "Artist", null, LiveKind.EPISODE), LiveWire.shown(said(now(episode)).song))
    }

    /** The queue of Play here, as the rest: its sizes and places first, then each song (as any handoff's, both ways). */
    @Test fun aQueueIsCheckedBeforeAnythingIsDoneWithIt() {
        fun take(q: HandoffSnapshot) = LiveWire.say(LiveWire.encode(LiveWire.Say(snapshot = q)), queue = true).snapshot!!
        val songs = List(3) { song("c".repeat(10) + it) }
        val good = HandoffSnapshot(songs, 1, 5_000, playing = true, shuffle = true, order = listOf(2, 1, 0))
        assertEquals(good, take(good).cleaned())
        for (q in listOf(
            good.copy(index = 3), good.copy(index = -1), good.copy(songs = emptyList()), good.copy(positionMs = -1), good.copy(positionMs = Long.MAX_VALUE),
            good.copy(order = List(4) { 0 }), good.copy(songs = List(HandoffSnapshot.MAX_SONGS + 1) { songs[0] }),
        )) assertThrows(LiveBadMessage::class.java) { take(q) }
        // Anybody's queue, the older handoff's too: out-of-range numbers and endless addresses don't get through.
        val odd = HandoffSnapshot(
            listOf(song("d".repeat(11), "x".repeat(5_000), "https://lh3.googleusercontent.com/" + "a".repeat(5_000)).copy(durationSec = Int.MAX_VALUE), songs[0].copy(durationSec = -4)),
            0, Long.MAX_VALUE, playing = true, shuffle = true, order = List(100_000) { 1 },
        ).cleaned()!!
        assertEquals(HandoffSnapshot.MAX_MS, odd.positionMs)
        assertEquals(listOf((HandoffSnapshot.MAX_MS / 1000).toInt(), 0), odd.songs.map { it.durationSec })
        assertNull(odd.songs[0].thumbnail)
        assertEquals(300, odd.songs[0].title.length)
        assertTrue(!odd.shuffle && odd.order.isEmpty())
        assertNull(good.copy(index = 9).cleaned())
        // A long queue of this device's own still goes, its first songs.
        assertEquals(HandoffSnapshot.MAX_SONGS, good.copy(songs = List(5_000) { songs[0] }, shuffle = false, order = emptyList()).cleaned()!!.songs.size)
    }

    @Test fun onlyCoversFromYouTubesOwnServers() {
        for (url in listOf(
            "http://lh3.googleusercontent.com/a", "https://evil.example/a.jpg", "https://lh3.googleusercontent.com.evil.example/a",
            "file:///etc/passwd", "https://lh3.googleusercontent.com/" + "a".repeat(700),
        )) {
            assertNull(url, LiveWire.out(song(thumb = url)).cover)
            val raw = LiveWire.encode(LiveWire.Say(1, now().let { it.copy(song = it.song.copy(cover = url)) }))
            assertNull("$url, sent all the same", LiveWire.say(raw).now!!.song.cover)
        }
    }

    @Test fun whatNoPrismSendsIsRefused() {
        bad("not json"); bad("[]"); bad("""{"seq":-1}"""); bad("""{"seq":"x"}""")
        fun says(now: String) = """{"seq":1,"now":{"song":{"title":"t"},"playing":true,$now}}"""
        assertNotNull(LiveWire.say(says("\"positionMs\":5").toByteArray()).now)
        for (n in listOf(
            "\"positionMs\":-1", "\"positionMs\":${LiveWire.MOST_MS + 1}", "\"durationMs\":-5", "\"at\":-1", "\"at\":9223372036854775807",
            "\"speed\":0", "\"speed\":1e30", "\"volume\":101", "\"volume\":-2",
            "\"coming\":[" + List(21) { "{\"title\":\"t\"}" }.joinToString(",") + "]",
        )) bad(says(n))
        bad("""{"seq":1,"now":{"song":{"id":"../../etc","title":"t"},"playing":true}}""")
        assertThrows(LiveBadMessage::class.java) { LiveWire.say(ByteArray(LiveWire.MOST_SAY + 1) { ' '.code.toByte() }) }
        badAsk("junk"); badAsk("""{"op":"do","key":"PLAY"}"""); badAsk("""{"op":"do","id":"ZZZZZZZZZZ","key":"PLAY"}""")
        badAsk("""{"op":"do","id":"0123456789","key":"VOLUME","value":101}"""); badAsk("""{"op":"do","id":"0123456789","key":"SEEK_TO","value":-1}""")
        assertThrows(LiveBadMessage::class.java) { LiveWire.ask(ByteArray(LiveWire.MOST_ASK + 1) { ' '.code.toByte() }) }
        // What a later Prism may add is no reason to end anything.
        assertEquals("dance", LiveWire.ask("""{"op":"dance","new":1}""".toByteArray()).op)
        // A queue comes only in the answer to Play here.
        assertNull(LiveWire.say("""{"seq":1,"snapshot":{"songs":[],"index":0,"positionMs":0,"playing":true}}""".toByteArray()).snapshot)
    }

    @Test fun longTextIsCutAndControlCharactersGo() {
        val s = LiveWire.out(song(title = "a\u0000b\n" + "x".repeat(297) + "\uD83D\uDE00" + "tail"))
        assertFalse("half an emoji", s.title.any { it.isISOControl() || it.isSurrogate() })
        assertEquals("ab" + "x".repeat(297), s.title)
    }

    @Test fun onlyNewsIsNews() {
        val a = now(at = 1_000)
        fun later(ms: Long, pos: Long) = a.copy(at = a.at + ms, positionMs = pos)
        assertFalse("time passing", LiveWire.moved(a, later(60_000, 61_000)))
        assertTrue("a seek", LiveWire.moved(a, later(60_000, 90_000)))
        assertTrue(LiveWire.moved(a, a.copy(volume = 41)))
        assertTrue(LiveWire.moved(a, a.copy(playing = false)))
        assertTrue(LiveWire.moved(null, a)); assertTrue(LiveWire.moved(a, null)); assertFalse(LiveWire.moved(null, null))
        val paused = a.copy(playing = false)
        assertFalse("paused, its place stands still", LiveWire.moved(paused, paused.copy(at = paused.at + 60_000)))
    }

    /** The clock over there is an hour off, in either direction, and one answer is slow: the place stays right. */
    @Test fun thePlaceIsRightWhateverTheOtherClockSays() {
        for (off in listOf(-3_600_000L, 0L, 3_600_000L)) {
            val lag = LiveLag()
            // Made when their clock said 10 s + off, here after 20 ms.
            assertEquals(10_020L, lag.here(10_000 + off, 10_020))
            // The next takes 900 ms to come: still placed by the quick one.
            assertEquals(12_020L, lag.here(12_000 + off, 12_900))
        }
        val c = LiveClock(50_000, at = 1_000, speed = 1.5f, durationMs = 60_000)
        assertEquals(53_000, c.position(3_000))
        assertEquals("never past the end", 60_000, c.position(100_000))
        assertEquals("never back", 50_000, c.position(0))
        assertEquals(50_000, c.copy(speed = 0f).position(9_000))
    }
}
