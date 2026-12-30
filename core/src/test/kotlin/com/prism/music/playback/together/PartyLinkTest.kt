package com.prism.music.playback.together

import com.prism.music.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.time.Instant
import java.time.ZoneId
import java.util.Base64
import java.util.Random
import java.util.zip.CRC32

/** A party as a link (1.9.1 N8, #423): what goes in it, reading it back, and everything a stranger could write instead. */
class PartyLinkTest {
    private val now = Instant.parse("2027-01-02T20:00:00Z").toEpochMilli()
    private val random = Random(8)
    private fun id(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(8).also(random::nextBytes))
    private fun plan(n: Int, start: Long = now + 300_000) = PartyPlan(start, List(n) { PlannedSong(id(), 30 + random.nextInt(500)) })
    private fun raw(packed: String) = Base64.getUrlDecoder().decode(packed)
    private fun text(b: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    /** [body] with the checksum it should have. */
    private fun checked(body: ByteArray) = text(ByteBuffer.allocate(body.size + 4).put(body).putInt(CRC32().apply { update(body) }.value.toInt()).array())
    private fun body(p: PartyPlan) = raw(PartyLink.pack(p)!!).let { it.copyOf(it.size - 4) }

    @Test fun aPartyComesBackAsItWas() {
        for (n in listOf(2, 10, 25, 50)) {
            val p = plan(n)
            val link = PartyLink.of(p)!!
            println("PARTY LINK $n songs: ${link.length} characters")
            assertTrue(link, link.startsWith("https://music.youtube.com/watch?v=${p.songs[0].id}#prism-party="))
            assertEquals(p, PartyLink.findIn(link, now)!!.plan)
            // In a message, as a chat has it.
            assertEquals(p, PartyLink.findIn("Listen with me tonight!\n$link\nsee you", now)!!.plan)
            assertEquals(p, PartyLink.findIn("($link)", now)!!.plan)
            assertEquals(p, PartyLink.findIn(link.replace("#", "%23").replace("prism-party=", "prism-party%3D"), now)!!.plan)
            assertEquals(p, PartyLink.findIn(link.replace("music.youtube.com", "www.youtube.com"), now)!!.plan)
        }
        // The longest and the shortest song, and ids of every kind of character.
        val ends = PartyPlan(now, listOf(PlannedSong("AAAAAAAAAAA", 1), PlannedSong("__________8", PartyLink.MAX_SECONDS), PlannedSong("-_-_-_-_-_8", 200)))
        assertEquals(ends, PartyLink.read(PartyLink.pack(ends)!!, now))
    }

    @Test fun nothingButTheSongsAndTheStartIsInIt() {
        val p = plan(3)
        assertEquals(7 + 3 * 10 + 4, raw(PartyLink.pack(p)!!).size)
    }

    @Test fun anythingElseIsNoParty() {
        val p = plan(5)
        val good = PartyLink.pack(p)!!
        fun no(what: String, packed: String) = assertNull(what, PartyLink.read(packed, now))
        no("empty", "")
        for (n in 0 until good.length) no("cut short at $n", good.take(n))
        no("longer", good + "AAAA")
        no("no base64", "!!!!" + good.drop(4))
        no("spaces", good.chunked(20).joinToString(" "))
        // Any single bit changed.
        val b = raw(good)
        for (i in b.indices) for (bit in 0..7) no("byte $i bit $bit", text(b.clone().also { it[i] = (it[i].toInt() xor (1 shl bit)).toByte() }))
        // With the right checksum, but not what it can be.
        assertNotNull(PartyLink.read(checked(body(p)), now))
        for (v in listOf(0, 2, 127, 255)) no("version $v", checked(body(p).also { it[0] = v.toByte() }))
        for (n in listOf(0, 1, 4, 6, 51, 255)) no("says $n songs", checked(body(p).also { it[6] = n.toByte() }))
        no("one song", checked(body(p).copyOf(17).also { it[6] = 1 }))
        no("51 songs", checked(ByteArray(7 + 510) { 1 }.also { body(p).copyInto(it, 0, 0, 7); it[6] = 51 }))
        no("a song without a length", checked(body(p).also { it[15] = 0; it[16] = 0 }))
        fun start(s: Long) = body(p).also { it[1] = (s shr 32).toByte(); ByteBuffer.wrap(it).putInt(2, s.toInt()) }
        assertNotNull(PartyLink.read(checked(start(now / 1000)), now))
        for (y in listOf("1970-01-01", "2020-06-01", "2026-11-30", "2028-06-01", "2999-01-01", "9999-12-31")) no("in $y", checked(start(Instant.parse("${y}T00:00:00Z").epochSecond)))
        no("the last second there is", checked(start(0xff_ffff_ffffL)))
        // Thousands of songs, and a message as long as anyone likes.
        no("thousands of songs", checked(ByteArray(7 + 10 * 5000) { 7 }))
        no("a million characters", "A".repeat(1_000_000))
        val noise = Random(1)
        repeat(20_000) { no("noise", text(ByteArray(noise.nextInt(600)).also(noise::nextBytes))) }
    }

    @Test fun aLinkThatOnlySaysItIsAPartyIsSaidToBeOne() {
        val link = PartyLink.of(plan(4))!!
        assertNull("cut short", PartyLink.findIn(link.dropLast(5), now)!!.plan)
        assertNull("nothing after it", PartyLink.findIn(link.substringBefore('=') + "=" + "", now)?.plan)
        // Ordinary links, other sites, and no text at all.
        assertNull(PartyLink.findIn("https://music.youtube.com/watch?v=AAAAAAAAAAA", now))
        assertNull(PartyLink.findIn("https://music.youtube.com/watch?v=AAAAAAAAAAA#t=20", now))
        assertNull(PartyLink.findIn(link.replace("music.youtube.com", "example.com"), now))
        assertNull(PartyLink.findIn(link.replace("music.youtube.com", "evilyoutube.com"), now))
        assertNull(PartyLink.findIn(link.replace("music.youtube.com", "youtube.com.example.com"), now))
        assertNull(PartyLink.findIn(null, now))
        assertNull(PartyLink.findIn("", now))
        val t = System.nanoTime()
        assertNull(PartyLink.findIn("https://youtube.com/".repeat(100_000), now))
        assertTrue("a hostile message holds nothing up", System.nanoTime() - t < 5_000_000_000L)
    }

    @Test fun onlySongsEveryoneCanPlayGoIn() {
        fun song(id: String = id(), sec: Int = 200) = Song(id, "Made-up song", durationSec = sec)
        val fine = List(3) { song() }
        val not = listOf(song("local:12"), song("rss:abc"), song().copy(isLive = true), song().copy(isEpisode = true), song().copy(isUpload = true),
            song().copy(unavailable = true), song(sec = 0), song(sec = 70_000), song("short"), song("AAAAAAAAAAB"), song("AAAA AAAAAA"))
        for (s in not) assertFalse("$s", PartyLink.takes(s))
        val p = PartyLink.pick(listOf(fine[0]) + not + fine.drop(1))
        assertEquals(fine, p.songs)
        assertEquals(not.size, p.leftOut)
        assertEquals(0, p.tooMany)
        assertTrue(p.enough)
        assertFalse(PartyLink.pick(fine.take(1) + not).enough)
        val many = PartyLink.pick(List(60) { song() })
        assertEquals(50, many.songs.size)
        assertEquals(10, many.tooMany)
        assertEquals(0, many.leftOut)
        assertEquals("whole seconds", now, many.plan(now + 999).startMs)
        assertNotNull(PartyLink.of(many.plan(now)))
    }

    @Test fun theClockSaysWhatPlays() {
        val p = PartyPlan(now, listOf(PlannedSong(id(), 100), PlannedSong(id(), 1), PlannedSong(id(), 60)))
        assertEquals(PartyWhere.Waiting(300_000), p.where(now - 300_000))
        assertEquals(PartyWhere.Waiting(1), p.where(now - 1))
        assertEquals(PartyWhere.On(0, 0, 100_000), p.where(now))
        assertEquals(PartyWhere.On(0, 99_999, 1), p.where(now + 99_999))
        assertEquals(PartyWhere.On(1, 0, 1_000), p.where(now + 100_000))
        assertEquals(PartyWhere.On(2, 0, 60_000), p.where(now + 101_000))
        assertEquals(PartyWhere.On(2, 59_999, 1), p.where(now + 160_999))
        assertEquals(PartyWhere.Over, p.where(now + 161_000))
        assertEquals(PartyWhere.Over, p.where(now + 1_000_000_000_000))
    }

    /** "At 8 in the evening" is meant by the clock on the wall; on the night the clocks change too. */
    @Test fun aPickedTimeIsTheNextOneTheClockShows() {
        val zone = ZoneId.of("America/New_York")
        fun ms(s: String) = Instant.parse(s).toEpochMilli()
        fun next(from: String, h: Int, m: Int) = Instant.ofEpochMilli(PartyLink.nextTime(ms(from), h, m, zone)).toString()
        assertEquals("later today", "2027-01-02T23:30:00Z", next("2027-01-02T20:00:00Z", 18, 30))
        assertEquals("this very minute is over", "2027-01-03T20:00:00Z", next("2027-01-02T20:00:00Z", 15, 0))
        assertEquals("tomorrow", "2027-01-03T19:00:00Z", next("2027-01-02T20:00:00Z", 14, 0))
        // 14 March 2027: 2:00 becomes 3:00.
        assertEquals("after the change", "2027-03-14T14:00:00Z", next("2027-03-14T04:00:00Z", 10, 0))
        assertEquals("a time there isn't", "2027-03-14T07:30:00Z", next("2027-03-14T04:00:00Z", 2, 30))
        // 7 November 2027: 2:00 becomes 1:00 again.
        assertEquals("the first of two", "2027-11-07T05:30:00Z", next("2027-11-07T03:00:00Z", 1, 30))
        assertEquals("the second, once the first is over", "2027-11-07T06:30:00Z", next("2027-11-07T06:00:00Z", 1, 30))
        // The same party, whatever each listener's clock shows.
        val p = plan(3, ms("2027-03-14T06:59:00Z"))
        assertEquals(PartyWhere.On(0, 20_000, p.songs[0].seconds * 1000L - 20_000), p.where(ms("2027-03-14T06:59:20Z")))
    }

    // ------------------------------------------------------------ the network's time

    @Test fun aWrongClockIsPutRightByTheNetworks() {
        var wall = now; var mono = 50_000L
        val t = NetworkTime({ wall }, { mono })
        fun pass(ms: Long) { wall += ms; mono += ms }
        fun answer(trueMs: Long) = t.onDate(trueMs / 1000 * 1000, mono - 100, mono)
        assertEquals("nothing known: the device's own", wall, t.now())
        // Right, or nearly: left alone.
        repeat(3) { answer(wall + 900); pass(10_000) }
        assertEquals(wall, t.now())

        // This clock is 5 minutes slow.
        val slow = NetworkTime({ wall - 300_000 }, { mono })
        slow.onDate(wall / 1000 * 1000, mono - 100, mono)
        assertEquals("one answer alone isn't believed", wall - 300_000, slow.now())
        pass(30_000)
        slow.onDate(wall / 1000 * 1000, mono - 100, mono)
        assertTrue("${slow.now() - wall}", kotlin.math.abs(slow.now() - wall) <= 1_000)
        pass(3_600_000)
        assertTrue("still right an hour on", kotlin.math.abs(slow.now() - wall) <= 1_000)
    }

    @Test fun aClockPutRightMeanwhileChangesNothing() {
        var wall = now - 300_000; var mono = 50_000L
        val t = NetworkTime({ wall }, { mono })
        repeat(2) { t.onDate(now, mono - 100, mono) }
        val before = t.now()
        wall = now + 500
        assertTrue("${t.now() - before}", kotlin.math.abs(t.now() - before) <= 1_000)
    }

    @Test fun answersThatSayNothingAreLeftOut() {
        val t = NetworkTime({ now }, { 50_000L })
        repeat(5) { t.onDate(now + 900_000, 10_000, 50_000) }
        repeat(5) { t.onDate(0, 49_900, 50_000) }
        repeat(5) { t.onDate(now + 900_000, 50_001, 50_000) }
        assertEquals(now, t.now())
    }

    @Test fun twoAnswersThatDisagreeAreNotBelieved() {
        var mono = 50_000L
        val t = NetworkTime({ now }, { mono })
        fun answer(ms: Long) = t.onDate(ms / 1000 * 1000, mono - 100, mono)
        answer(now); answer(now + 3_600_000)
        assertEquals(now, t.now())
        answer(now)
        assertEquals("one bad among good ones", now, t.now())
        val bad = NetworkTime({ now }, { mono })
        repeat(2) { bad.onDate(now + 3_600_000, mono - 100, mono) }
        assertTrue("two that agree are", bad.now() - now in 3_598_000..3_602_000)
    }

    /** Windows' clock that nobody sets can stand still while the computer sleeps. */
    @Test fun whatWasKnownBeforeASleepIsForgotten() {
        var wall = now; var mono = 50_000L
        val t = NetworkTime({ wall }, { mono }, sleeps = true)
        repeat(3) { t.onDate(wall / 1000 * 1000, mono - 100, mono) }
        assertEquals(wall, t.now())
        wall += 8 * 3_600_000L
        assertEquals("not eight hours ago", wall, t.now())
    }
}
