package com.prism.music

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.stream.ResolvedStream
import com.prism.music.data.stream.StreamWay
import com.prism.music.data.stream.WayMemory
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.random.Random

/**
 * I430 / I425 (1.9.1): YouTube refuses every visionOS link of about one visitor id in four, and none of the others' (live,
 * 20 Dec: [StreamStall430LiveTest.refusalsPerVisitor]). Prism kept one for as long as it ran and asked with it again after
 * a refusal, over IPv4 only, which was refused too, and went over to NewPipe (~2 s a lookup, refused as often) for the
 * network. Now a refusal costs that visitor id, and the same quick way goes on with another.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class VisitorRefusal430Test {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var yt: StreamFakeYouTube? = null

    @After fun close() { yt?.close() }

    private fun fake(account: Boolean = false) = StreamFakeYouTube(context, account).also { yt = it; it.streams.servedPausesMs = emptyList(); it.newVisitors = true }

    private fun visitor(url: String) = Uri.parse(url).getQueryParameter("vis")
    private fun client(url: String) = Uri.parse(url).getQueryParameter("c")
    private fun v4(url: String) = Uri.parse(url).getQueryParameter("prism_v4") != null
    private fun remembered() = WayMemory(context.getSharedPreferences(WayMemory.PREFS, Context.MODE_PRIVATE).asStore()).get("net-1")

    /** [url] refused part-way, as the app tells it: its first bytes came, then a 403, told by the stream and the player. */
    private fun refuse(yt: StreamFakeYouTube, id: String, url: String) {
        yt.streams.fetched(url.toHttpUrl(), 200, null)
        yt.streams.fetched(url.toHttpUrl(), 403, null)
        yt.streams.invalidate(id, refused = true)
    }

    /** [id] played as the player does, a fresh link after each refusal, six at most; its links, the last one serving. */
    private fun play(yt: StreamFakeYouTube, id: String, refused: (String) -> Boolean): List<String> {
        val links = mutableListOf<String>()
        repeat(6) {
            val url = runCatching { yt.streams.resolve(id).audioUrl }.getOrNull() ?: return links
            links += url
            if (!refused(url)) { yt.streams.fetched(url.toHttpUrl(), 200, null); return links }
            refuse(yt, id, url)
        }
        return links
    }

    @Test fun aRefusedVisitorIsGivenUpForEverySong() {
        val yt = fake()
        val bad = { url: String -> visitor(url) == "v1" }
        val a = play(yt, "songA", bad)
        assertEquals("the same way, as another visitor: $a", listOf("v1", "v2"), a.map(::visitor))
        assertFalse("not over IPv4 only", a.any(::v4))
        val rest = (1..10).map { play(yt, "song$it", bad) }
        assertEquals("no other song is refused", List(10) { listOf("v2") }, rest.map { l -> l.map(::visitor) })
        assertEquals("one quick lookup a song, one more for the refused one: ${yt.asked}", 12, yt.asked.size)
        assertEquals(0, yt.newPipeAsks.get())
        assertNull("the network keeps its order", remembered())
    }

    @Test fun songsLookedUpAheadAsTheRefusedVisitorArentPlayedFromItsLinks() {
        val yt = fake()
        val next = yt.streams.resolve("songB").audioUrl
        assertEquals("v1", visitor(next))
        assertEquals("kept while nothing is refused", next, yt.streams.resolve("songB").audioUrl)
        play(yt, "songA") { visitor(it) == "v1" }
        assertEquals("v2", visitor(yt.streams.resolve("songB").audioUrl))
    }

    @Test fun aLateRefusalOfTheOldLinkDoesntCostTheNewVisitor() {
        val yt = fake()
        val old = yt.streams.resolve("songB").audioUrl
        play(yt, "songA") { visitor(it) == "v1" }
        val new = yt.streams.resolve("songB").audioUrl
        refuse(yt, "songB", old)
        assertEquals("its new link stands", new, yt.streams.resolve("songB").audioUrl)
        assertEquals("v2", visitor(yt.streams.resolve("songC").audioUrl))
    }

    /** The follow-up's own case: one link in ten refused whoever asks, 100 songs. */
    @Test fun oneLinkInTenRefusedAtRandomNeverMovesTheNetwork() {
        val yt = fake()
        val random = Random(430)
        val links = (1..100).map { play(yt, "song$it") { random.nextInt(10) == 0 } }
        val refused = links.sumOf { it.size - 1 }
        assertTrue("some were: $refused", refused in 5..20)
        assertEquals("a quick lookup for each refusal, no more", 100 + refused, yt.asked.size)
        assertTrue("never over IPv4 only, never another client", links.flatten().all { !v4(it) && client(it) == "VISIONOS" })
        assertEquals("nor through NewPipe", 0, yt.newPipeAsks.get())
        assertNull(remembered())
    }

    /** As measured: one visitor id in four has everything refused. 40 starts of the app, 15 songs each. */
    @Test fun oneVisitorInFourRefusedCostsAtMostAFewLookupsAStart() {
        val random = Random(430)
        var refusals = 0; var newPipe = 0; var ipv4Starts = 0; var lookups = 0
        repeat(40) { start ->
            yt?.close()
            val yt = fake()
            val bad = HashMap<String, Boolean>()
            val links = (1..15).flatMap { song -> play(yt, "s${start}_$song") { bad.getOrPut(visitor(it)!!) { random.nextInt(4) == 0 } } }
            refusals += links.count { bad[visitor(it)] == true }
            newPipe += yt.newPipeAsks.get()
            if (links.any(::v4)) ipv4Starts++
            lookups += yt.asked.size
        }
        println("[430] 600 songs, 40 starts: $refusals refusals, $lookups lookups, $newPipe NewPipe asks, $ipv4Starts starts moved to IPv4 only")
        assertTrue("$refusals refusals in 600 songs", refusals in 1..25)
        assertEquals(600 + refusals, lookups)
        assertEquals("never the slow way", 0, newPipe)
        // Three refused visitors in a row (1.6 % of starts by chance) do look like the network; that way is as quick.
        assertTrue("$ipv4Starts of 40 starts", ipv4Starts <= 2)
    }

    // ------------------------------------------------------------------ a way that really doesn't work is still left

    /** "Beat It" `kOn-HdEg6AQ` signed in had a 403 on every direct link while the account's played. */
    @Test fun aSongRefusedToEveryVisitorGoesOnToTheAccount() {
        val yt = fake(account = true)
        val links = play(yt, "beatit") { client(it) == "VISIONOS" }
        assertEquals("three visitors, one more over IPv4 only, then the account: $links", listOf("VISIONOS", "VISIONOS", "VISIONOS", "VISIONOS", "TV_SAMSUNG"), links.map(::client))
        assertEquals(listOf(false, false, false, true, false), links.map(::v4))
        assertEquals("each a visitor of its own", 4, links.take(4).map(::visitor).toSet().size)
    }

    /** #408: a network where only links asked for and fetched over IPv4 play. */
    @Test fun aNetworkWhereOnlyIpv4PlaysIsStillFoundAndKept() {
        val yt = fake()
        val a = play(yt, "songA") { !v4(it) }
        assertEquals(listOf(false, false, false, true), a.map(::v4))
        assertEquals(StreamWay(StreamWay.DIRECT, ipv4 = true), remembered())
        assertEquals("the next song that way at once", listOf(true), play(yt, "songB") { !v4(it) }.map(::v4))
        // A refused visitor there: the same way again with another, and it's kept as before.
        val bad = visitor(yt.streams.resolve("songC").audioUrl)
        val c = play(yt, "songC") { !v4(it) || visitor(it) == bad }
        assertEquals("$c", listOf(true, true), c.map(::v4))
        assertEquals(StreamWay(StreamWay.DIRECT, ipv4 = true), remembered())
        assertEquals(listOf(true), play(yt, "songD") { !v4(it) }.map(::v4))
    }

    /** One refusal over IPv4 only used to end those tries for the session; a refused visitor alone no longer does. */
    @Test fun aRefusedVisitorSaysNothingOfIpv4() {
        val yt = fake()
        play(yt, "songA") { visitor(it) in setOf("v1", "v2") }
        val b = play(yt, "songB") { !v4(it) }
        assertEquals("the IPv4-only step is still there: $b", listOf(false, false, false, true), b.map(::v4))
    }

    @Test fun aMusicVideosRefusedVisitorIsReplacedToo() {
        val yt = fake()
        fun video(): ResolvedStream = yt.streams.resolve("vid", withVideo = true)
        val first = video()
        yt.streams.fetched(first.videoUrl!!.toHttpUrl(), 403, null)
        yt.streams.fetched(first.audioUrl.toHttpUrl(), 403, null)
        repeat(3) { yt.streams.invalidate("vid", refused = true) }
        val again = video()
        assertEquals("v2", visitor(again.videoUrl!!))
        assertFalse(v4(again.videoUrl!!))
        assertEquals("two lookups: ${yt.asked}", 2, yt.asked.size)
        assertEquals("and songs go on as that visitor", "v2", visitor(yt.streams.resolve("songA").audioUrl))
    }

    // ------------------------------------------------------------------ the second read's points (fixes 2)

    private fun newPipe(url: String) = Uri.parse(url).getQueryParameter("np") != null
    /** What a link is: its client, "NewPipe" for NewPipe's, and whether it's over IPv4 only. */
    private fun way(url: String) = (if (newPipe(url)) "NewPipe" else client(url)) + if (v4(url)) " v4" else ""

    /** 1: another song's lookup is under way as the visitor whose links are refused meanwhile. */
    @Test fun aLookupUnderWayAsTheRefusedVisitorIsAskedAgain() {
        val yt = fake()
        val saved = yt.streams.resolve("songC").audioUrl
        val a = yt.streams.resolve("songA").audioUrl
        assertEquals(listOf("v1", "v1"), listOf(saved, a).map(::visitor))
        var once = true
        yt.onAsk = { _, id -> if (id == "songB" && once) { once = false; refuse(yt, "songA", a); yt.streams.resolve("songA") } }
        assertEquals("its answer as v1 isn't used", "v2", visitor(yt.streams.resolve("songB").audioUrl))
        assertEquals("nor does it bring v1 back for the songs looked up before", "v2", visitor(yt.streams.resolve("songC").audioUrl))
        assertEquals("one more ask for the song under way: ${yt.asked}", 2, yt.asked.count { it.endsWith(" songB") })
    }

    /** 1: the same id handed out again after the refusal is the only one there is: its links are taken. */
    @Test fun theSameVisitorHandedOutAgainIsTaken() {
        val yt = fake().also { it.newVisitors = false }
        val a = yt.streams.resolve("songA").audioUrl
        var once = true
        yt.onAsk = { _, id -> if (id == "songB" && once) { once = false; refuse(yt, "songA", a); yt.streams.resolve("songA") } }
        val b = yt.streams.resolve("songB").audioUrl
        assertEquals("kept, not looked up over and over", b, yt.streams.resolve("songB").audioUrl)
        assertEquals("${yt.asked}", 2, yt.asked.count { it.endsWith(" songB") })
    }

    /** The links [id] is given when all but the account's are refused, [most] at most; [ask] looks it up. */
    private fun accountOnly(yt: StreamFakeYouTube, id: String, most: Int, ask: () -> String): List<String> {
        val links = mutableListOf<String>()
        while (links.size < most) {
            val url = ask()
            links += url
            if (client(url) == "TV_SAMSUNG") break
            refuse(yt, id, url)
        }
        return links.map(::way)
    }

    private val everyWay = listOf("VISIONOS", "VISIONOS", "VISIONOS", "VISIONOS v4", "NewPipe", "TV_SAMSUNG")

    /** 2: as the player loads it ([com.prism.music.playback.RefusedLinks]): the account isn't the last try there is. */
    @Test fun aSongOnlyTheAccountPlaysGetsThereWithTriesLeft() {
        val yt = fake(account = true).also { it.newPipe = true }
        val refusals = com.prism.music.playback.RefusedLinks(now = { 0 }) { id, code, _ -> yt.streams.invalidate(id, refused = code == 403) }
        val links = mutableListOf<String>()
        var more = true
        while (more) {
            val url = yt.streams.resolve(ACCOUNT_ONLY).audioUrl
            links += url
            if (client(url) == "TV_SAMSUNG") break
            yt.streams.fetched(url.toHttpUrl(), 403, null)
            more = refusals.refused(ACCOUNT_ONLY, 403, 0, java.io.IOException("403"))
        }
        assertEquals(everyWay, links.map(::way))
        assertTrue("a refusal of the account's link too isn't the end yet", refusals.refused(ACCOUNT_ONLY, 403, 0, java.io.IOException("403")))
    }

    /** A network without IPv4: its step has no link, and the song goes on to NewPipe and the account all the same. */
    @Test fun aNetworkWithoutIpv4StillGetsToTheAccount() {
        val yt = fake(account = true).also { it.newPipe = true }
        val asks = java.util.concurrent.atomic.AtomicInteger()
        yt.onAsk = { client, _ -> if (client == "VISIONOS" && asks.incrementAndGet() == 4) throw java.io.IOException("no IPv4 here") }
        assertEquals(listOf("VISIONOS", "VISIONOS", "VISIONOS", "VISIONOS", "NewPipe", "TV_SAMSUNG"), accountOnly(yt, ACCOUNT_ONLY, 8) { yt.streams.resolve(ACCOUNT_ONLY).audioUrl })
    }

    /** 2: a download has one link and Media3's retries. */
    @Test @Config(application = PrismApp::class) fun aDownloadOnlyTheAccountPlaysGetsThere() {
        val retries = ApplicationProvider.getApplicationContext<PrismApp>().container.downloads.manager.minRetryCount
        val yt = fake(account = true).also { it.newPipe = true }
        assertEquals(everyWay, accountOnly(yt, ACCOUNT_ONLY, 1 + retries) { yt.streams.resolve(ACCOUNT_ONLY).audioUrl })
    }

    /** 2: a music video has Media3's four links twice (the player's one more go). */
    @Test fun aMusicVideoOnlyTheAccountPlaysGetsThere() {
        val yt = fake(account = true).also { it.newPipe = true }
        assertEquals(everyWay, accountOnly(yt, ACCOUNT_ONLY, 8) { yt.streams.resolve(ACCOUNT_ONLY, withVideo = true).videoUrl!! })
    }

    /** 3: a refusal told again while nothing is in hand isn't kept for later, when it would give a refused link back. */
    @Test fun anOldRefusalNeverBringsARefusedLinkBack() {
        val yt = fake()
        val first = yt.streams.resolve("songA").audioUrl
        refuse(yt, "songA", first)
        refuse(yt, "songA", first)
        val second = yt.streams.resolve("songA").audioUrl
        yt.streams.invalidate("songA", refused = true) // the player's report alone, as after a music video's error
        assertNotEquals(second, yt.streams.resolve("songA").audioUrl)
    }

    /** 3: a link over IPv4 only refused on one network, and the song asked for on the next (Windows isn't told of it). */
    @Test fun ipv4OnlyIsntTakenAlongToAnotherNetwork() {
        for (told in listOf(true, false)) {
            yt?.close()
            val yt = fake()
            play(yt, "songA") { !v4(it) }
            refuse(yt, "songB", yt.streams.resolve("songB").audioUrl.also { assertTrue(v4(it)) })
            yt.streams.networkNow = { "net-2" }
            if (told) yt.streams.anotherNetwork()
            assertEquals("told: $told", listOf(false), play(yt, "songB") { false }.map(::v4))
            assertNull("nor kept for it", WayMemory(context.getSharedPreferences(WayMemory.PREFS, Context.MODE_PRIVATE).asStore()).get("net-2"))
        }
        // The step itself, asked for and not taken yet.
        yt?.close()
        val yt = fake()
        repeat(3) { refuse(yt, "songC", yt.streams.resolve("songC").audioUrl) }
        yt.streams.networkNow = { "net-2" }
        yt.streams.anotherNetwork()
        assertFalse(v4(yt.streams.resolve("songC").audioUrl))
    }

    /** 4: NewPipe's link, where the direct way gets a bot check: nobody else to ask as, so on to the next way at once. */
    @Test fun aNewPipeRefusalMovesOnAtOnceWhereTheDirectWayCantAnswer() {
        for (answer in listOf(StreamFakeYouTube.BOT, StreamFakeYouTube.UNPLAYABLE)) {
            yt?.close()
            val yt = fake().also { it.newPipe = true; it.status["VISIONOS"] = answer; it.status["TV_SAMSUNG"] = answer }
            val links = play(yt, ACCOUNT_ONLY) { !v4(it) }
            assertEquals(answer, listOf("NewPipe", "NewPipe v4"), links.map(::way))
        }
    }

    /** 4: NewPipe kept as this network's first way: the direct way, not asked yet, is; NewPipe's next step if it has nothing. */
    @Test fun aKeptNewPipesRefusalAsksTheDirectWayOnce() {
        for (direct in listOf("OK", StreamFakeYouTube.UNPLAYABLE)) {
            yt?.close()
            val yt = fake().also { it.newPipe = true; it.status["VISIONOS"] = direct; it.status["TV_SAMSUNG"] = direct }
            WayMemory(context.getSharedPreferences(WayMemory.PREFS, Context.MODE_PRIVATE).asStore()).worked("net-1", StreamWay(StreamWay.NEWPIPE, ipv4 = false))
            val links = play(yt, ACCOUNT_ONLY) { newPipe(it) && !v4(it) }
            assertEquals(direct, listOf("NewPipe", if (direct == "OK") "VISIONOS" else "NewPipe v4"), links.map(::way))
            assertEquals("the direct way once: ${yt.asked}", 1, yt.asked.count { it.startsWith("VISIONOS ") })
        }
    }

    /** 5: one refusal told by two (the stream and the player), and YouTube hands the same visitor out: it's one refusal. */
    @Test fun aRefusalToldTwiceIsOneThoughTheVisitorStays() {
        val yt = fake(account = true).also { it.newPipe = true; it.newVisitors = false }
        val links = (1..3).map {
            val url = yt.streams.resolve(ACCOUNT_ONLY).audioUrl
            if (it < 3) { refuse(yt, ACCOUNT_ONLY, url); yt.streams.invalidate(ACCOUNT_ONLY, refused = true) }
            url
        }
        assertEquals("NewPipe has its turn before the account", listOf("VISIONOS", "VISIONOS v4", "NewPipe"), links.map(::way))
    }

    // ------------------------------------------------------------------ links that ran out, or were dropped

    /** A song paused past its link's life: YouTube refuses the old link for its age, which says nothing of the visitor. */
    @Test fun aLinkThatRanOutCostsNothing() {
        val yt = fake().also { it.expiresIn = 600 }
        val old = yt.streams.resolve("songA").audioUrl
        yt.expiresIn = 21600
        refuse(yt, "songA", old)
        yt.streams.invalidate("songA", refused = true) // the player's report of the same refusal
        val new = yt.streams.resolve("songA").audioUrl
        assertNotEquals("a fresh link", old, new)
        assertEquals("the same way, as the same visitor", "VISIONOS" to "v1", way(new) to visitor(new))
        assertEquals("the next song too", "v1", visitor(yt.streams.resolve("songB").audioUrl))
        assertEquals(0, yt.newPipeAsks.get())
    }

    /** The same for a link asked for on the last network: YouTube ties links to the address that asked. */
    @Test fun theLastNetworksLinkCostsNothing() {
        val yt = fake()
        val old = yt.streams.resolve("songA").audioUrl
        yt.streams.networkNow = { "net-2" }
        yt.streams.anotherNetwork()
        refuse(yt, "songA", old)
        val new = yt.streams.resolve("songA").audioUrl
        assertNotEquals("a fresh link", old, new)
        assertEquals("VISIONOS" to "v1", way(new) to visitor(new))
    }

    @Test fun onlyTheLatestSongsLinksAreKept() {
        val yt = fake()
        val first = (1..170).map { yt.streams.resolve("song$it").audioUrl }
        assertEquals("a late one is still there", first.last(), yt.streams.resolve("song170").audioUrl)
        yt.streams.resolve("song1")
        fun asks(id: String) = yt.asked.count { it.endsWith(" $id") }
        assertEquals("the oldest was let go", 2, asks("song1"))
        assertEquals(1, asks("song170"))
        // One let go and still playing, refused now: the quick way again, none of the later ones.
        refuse(yt, "song2", first[1])
        assertEquals("VISIONOS", way(yt.streams.resolve("song2").audioUrl))
        assertEquals(0, yt.newPipeAsks.get())
    }

    private companion object { const val ACCOUNT_ONLY = "acc0unt0nly" }
}
