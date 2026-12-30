package com.prism.music

import com.prism.music.data.model.AlbumRef
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.playback.together.ClockSync
import com.prism.music.playback.together.Link
import com.prism.music.playback.together.Msg
import com.prism.music.playback.together.Wire
import com.prism.music.playback.together.cleaned
import com.prism.music.playback.together.fromPeer
import com.prism.music.playback.together.guestName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Listen Together's wire protocol: what phones send each other, over a real local socket. */
class TogetherProtocolTest {
    private val song = Song("dQw4w9WgXcQ", "Never Gonna Give You Up", listOf(ArtistRef("Rick Astley", "UC1")), AlbumRef("Whenever You Need Somebody", "MPRE1"), 213, "https://i.ytimg.com/x.jpg")

    @Test
    fun everyMessageRoundTrips() {
        val all = listOf(
            Msg.Hello("Sam", "4821"),
            Msg.Welcome("Alex"),
            Msg.Denied("That code doesn't match"),
            Msg.State(listOf(song, song.copy(id = "abc", title = "Next")), positionMs = 61_234, playing = true, buffering = false, sentAt = 99, title = "Party", guests = listOf("Sam"), canControl = true),
            Msg.Ping(5),
            Msg.Pong(5, 1_000),
            Msg.Add(song, next = true),
            Msg.Added(song, "Sam"),
            Msg.Control("seek", 30_000),
            Msg.Bye("bye"),
            Msg.Hello("Sam", "4821", speaks = 2, device = "d"),
            Msg.Welcome("Alex", 2, "party", 3),
            Msg.Ping2(5_000_000_000),
            Msg.Pong2(5_000_000_000, 7, 9),
            Msg.Schedule(4, song.id, 61_234.567, 12_345_678_901, playing = true),
            Msg.Schedule(5, song.id, -80.0, 12_345_678_901, playing = false, loading = true),
            Msg.Schedule(6, song.id, 1.0, 2, playing = true, lengthMs = 213_000),
            Msg.Step("in", "rough"),
            Msg.People(listOf(Msg.Person(0, "Alex", "in"), Msg.Person(1, "Sam", "catching", "loading"))),
        )
        for (m in all) {
            val line = Wire.encode(m)
            assertTrue("one line: $line", '\n' !in line)
            assertEquals(m, Wire.decode(line))
        }
    }

    /** Prism 1.9.0's own lines, as it writes them, and what it makes of ours: it only lets version 1 in. */
    @Test
    fun prism190IsUnderstoodAndUnderstandsUs() {
        val theirs = Wire.decode("""{"t":"hello","name":"Sam","code":"4821","version":1}""") as Msg.Hello
        assertEquals(1, theirs.common)
        assertEquals(1, (Wire.decode("""{"t":"welcome","hostName":"Alex"}""") as Msg.Welcome).version)
        val ours = Msg.Hello("Sam", "4821", speaks = Msg.VERSION, device = "d")
        assertEquals(2, ours.common)
        assertTrue("says version 1 first: ${Wire.encode(ours)}", "\"version\":1," in Wire.encode(ours))
        assertNull(Msg.Hello("Sam", "4821", version = Msg.VERSION + 1).common)
        assertEquals(2, Msg.Hello("Sam", "4821", speaks = 7).common)
        assertNull(Msg.Hello("Sam", "4821", version = 0).common)
    }

    @Test
    fun whatAHostSendsIsBounded() {
        val state = Msg.State(List(90) { song }, 0, playing = true, sentAt = 0, title = "t".repeat(9_000), guests = List(900) { "g".repeat(900) }, addedBy = mapOf(song.id to "n".repeat(900), "elsewhere" to "x")).cleaned()
        assertEquals(25, state.songs.size)
        assertEquals(50, state.guests.size)
        assertEquals(mapOf(song.id to "n".repeat(32)), state.addedBy)
        assertEquals(32, state.guests[0].length)
        assertEquals(50, Msg.People(List(900) { Msg.Person(it, "n".repeat(900), "in") }).cleaned().size)
    }

    /** The first song is the one the host plays: when it can't be followed (a file on that phone), none is, rather than the next one. */
    @Test
    fun aSongThatCantBeFollowedIsNotTheNextOne() {
        val file = song.copy(id = Song.LOCAL_PREFIX + "7", title = "A file")
        val next = song.copy(id = "abcdefghijk", title = "Next")
        fun shown(vararg songs: Song) = Msg.State(songs.toList(), 0, playing = true, sentAt = 0).cleaned().songs.map { it.id }
        assertEquals(emptyList<String>(), shown(file, song, next))
        assertEquals(listOf(song.id, next.id), shown(song, file, next))
        assertEquals(emptyList<String>(), shown())
    }

    @Test
    fun aGuestsWishesAreCounted() {
        var now = 0L
        val bucket = com.prism.music.playback.together.Bucket(5.0, 2.0) { now }
        assertEquals(5, (1..50).count { bucket.take() })
        now += 1_000_000_000
        assertEquals(2, (1..50).count { bucket.take() })
        now += 3_600_000_000_000
        assertEquals(5, (1..50).count { bucket.take() })
    }

    @Test
    fun strangersAreIgnored() {
        assertNull(Wire.decode("""{"t":"teleport","to":"mars"}"""))
        assertNull(Wire.decode("not json"))
        // Fields a newer Prism might add don't stop an older one reading the message.
        assertEquals(Msg.Ping(7), Wire.decode("""{"t":"ping","t0":7,"extra":true}"""))
    }

    @Test
    fun overlongLinesAreSkipped() {
        val huge = "x".repeat(Wire.MAX_LINE + 10)
        val input = (huge + "\n" + Wire.encode(Msg.Ping(1)) + "\n").toByteArray()
        val reader = com.prism.music.playback.together.LineReader(ByteArrayInputStream(input))
        assertEquals(Wire.encode(Msg.Ping(1)), reader.readLine())
        assertNull(reader.readLine())
    }

    @Test
    fun hostAndGuestTalkOverASocket() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val hostSide = CompletableFuture.supplyAsync {
                Link(server.accept()).use { link ->
                    val hello = link.read() as Msg.Hello
                    link.send(Msg.Welcome("Host"))
                    link.send(Msg.State(listOf(song), 10_000, playing = true, sentAt = 50_000))
                    // Answers pings in its own clock, here 5 s ahead of the guest's.
                    val ping = link.read() as Msg.Ping
                    link.send(Msg.Pong(ping.t0, ping.t0 + 5_000))
                    hello
                }
            }
            Link(Socket(InetAddress.getLoopbackAddress(), server.localPort)).use { guest ->
                guest.send(Msg.Hello("Guest", "1234"))
                assertEquals(Msg.Welcome("Host"), guest.read())
                val state = guest.read() as Msg.State
                assertEquals(song, state.songs.first())
                val clock = ClockSync()
                val t0 = 1_000L
                guest.send(Msg.Ping(t0))
                clock.onPong(guest.read() as Msg.Pong, t1 = t0 + 20)
                // Host clock = guest + 5000, give or take half the 20 ms round trip.
                assertTrue("offset ${clock.offset}", clock.offset in 4_980..5_000)
            }
            assertEquals(Msg.Hello("Guest", "1234"), hostSide.get(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun playheadIsCarriedForwardOnlyWhilePlaying() {
        val clock = ClockSync()
        clock.onPong(Msg.Pong(t0 = 0, hostTime = 1_000), t1 = 0) // host is 1 s ahead, no delay
        val playing = Msg.State(listOf(song), positionMs = 30_000, playing = true, sentAt = 2_000)
        // Guest time 1_500 = host time 2_500: half a second after the state was sent.
        assertEquals(30_500, clock.hostPosition(playing, now = 1_500))
        assertEquals(30_000, clock.hostPosition(playing.copy(playing = false), now = 1_500))
        assertEquals(30_000, clock.hostPosition(playing.copy(buffering = true), now = 1_500))
    }

    @Test
    fun songsFromOtherPhonesAreChecked() {
        assertEquals(song, song.fromPeer())
        assertNull("not a YouTube id", song.copy(id = "../../etc/passwd").fromPeer())
        assertNull("pictures only from YouTube", song.copy(thumbnail = "http://192.168.1.1/admin").fromPeer()?.thumbnail)
        assertNull(song.copy(thumbnail = "https://evil.example/ytimg.com.png").fromPeer()?.thumbnail)
        assertEquals("https://lh3.googleusercontent.com/a=w544", song.copy(thumbnail = "https://lh3.googleusercontent.com/a=w544").fromPeer()?.thumbnail)
        assertEquals(300, song.copy(title = "x".repeat(5_000)).fromPeer()!!.title.length)
    }

    @Test
    fun theQuickestRoundTripWins() {
        val clock = ClockSync()
        clock.onPong(Msg.Pong(t0 = 0, hostTime = 5_100), t1 = 400) // slow: 400 ms round trip
        clock.onPong(Msg.Pong(t0 = 1_000, hostTime = 6_010), t1 = 1_020) // quick: 20 ms
        clock.onPong(Msg.Pong(t0 = 2_000, hostTime = 7_300), t1 = 2_500) // slow again: ignored
        assertEquals(5_000, clock.offset)
    }

    /** Review 15: a song from a guest is capped in full, and live only where it can be. */
    @Test
    fun aSongFromAnotherDeviceIsCappedInFull() {
        val big = song.copy(
            artists = List(50) { ArtistRef("a".repeat(500), "i".repeat(500)) }, album = AlbumRef("t".repeat(900), "i".repeat(900)),
            durationSec = Int.MAX_VALUE, podcastId = "p".repeat(900), thumbnail = "https://i.ytimg.com/" + "x".repeat(5_000),
        ).fromPeer()!!
        assertEquals(10, big.artists.size)
        assertEquals(200, big.artists[0].name.length)
        assertEquals(100, big.artists[0].id!!.length)
        assertEquals(300, big.album!!.title.length)
        assertEquals(100, big.album!!.id!!.length)
        assertEquals(7 * 24 * 3600, big.durationSec)
        assertEquals(100, big.podcastId!!.length)
        assertNull(big.thumbnail)
        assertEquals(0, song.copy(durationSec = -5).fromPeer()!!.durationSec)
        assertTrue(song.copy(isLive = true, durationSec = 0).fromPeer()!!.isLive)
        assertFalse("a song with a length isn't live", song.copy(isLive = true).fromPeer()!!.isLive)
        assertFalse(song.copy(isLive = true, durationSec = 0, isEpisode = true).fromPeer()!!.isLive)
    }

    @Test
    fun aGuestsNameIsMadeSafe() {
        assertEquals("Sam", guestName("  S\u0000a\u001bm\n "))
        assertEquals(32, guestName("x".repeat(500)).length)
        assertEquals("", guestName(" \n\t"))
    }

    /** Review 14: too many over-long lines end the reading; and from a guest that is in, one is enough. */
    @Test
    fun overlongLinesCanEndIt() {
        val huge = "x".repeat(100) + "\n"
        val input = (huge.repeat(3) + Wire.encode(Msg.Ping(1)) + "\n").toByteArray()
        var skipped = 0
        val counting = com.prism.music.playback.together.LineReader(ByteArrayInputStream(input), max = 50).apply { onSkipped = { ++skipped < 2 } }
        assertNull(counting.readLine())
        assertEquals(2, skipped)
        val strict = com.prism.music.playback.together.LineReader(ByteArrayInputStream(input), max = 50).apply { endOnTooLong = true }
        assertNull(strict.readLine())
    }

    /** Review 13: the hello comes whole, in one line of at most 4 KB, within the time given, however it trickles in. */
    @Test
    fun theFirstLineMustComeWholeAndInTime() {
        val loop = InetAddress.getLoopbackAddress()
        fun firstOf(write: (java.io.OutputStream) -> Unit, withinMs: Long): Pair<Msg?, Long> = ServerSocket(0, 2, loop).use { server ->
            Socket(loop, server.localPort).use { other ->
                server.accept().use { s ->
                    Thread { runCatching { write(other.getOutputStream()) } }.apply { isDaemon = true; start() }
                    val t0 = System.nanoTime()
                    Link(s).first(withinMs) to (System.nanoTime() - t0) / 1_000_000
                }
            }
        }
        val hello = Msg.Hello("Sam", "1234")
        val line = (Wire.encode(hello) + "\n").toByteArray()
        assertEquals(hello, firstOf({ it.write(line); it.flush() }, 5_000).first)
        val (slow, tookMs) = firstOf({ o -> for (b in line) { o.write(b.toInt()); o.flush(); Thread.sleep(40) } }, 300)
        assertNull("trickled in too slowly", slow)
        assertTrue("given up on in time: $tookMs ms", tookMs < 2_000)
        assertNull("too long for a hello", firstOf({ it.write(("x".repeat(5_000) + "\n").toByteArray()); it.flush() }, 5_000).first)
    }
}
