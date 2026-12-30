package com.prism.music

import com.prism.music.data.db.ReleaseEntity
import com.prism.music.data.foryou.Discovery
import com.prism.music.data.foryou.Heard
import com.prism.music.data.foryou.LibraryMixes
import com.prism.music.data.foryou.LocalRadio
import com.prism.music.data.foryou.MadeForYou
import com.prism.music.data.foryou.MixMaker
import com.prism.music.data.foryou.ReleaseRadar
import com.prism.music.data.foryou.Variety
import com.prism.music.data.model.AlbumItem
import com.prism.music.data.model.ArtistItem
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.CollectionKind
import com.prism.music.data.model.CollectionPage
import com.prism.music.data.model.Related
import com.prism.music.data.model.Song
import com.prism.music.data.seasonal.HolidayMixMaker
import com.prism.music.data.seasonal.HolidayMixes
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * 1.9.1: "Genre mixes" (3, 6 or 10, #865) and "Songs in a mix" (as usual, or up to 100, #577). A longer mix is the usual
 * one carried on: no song twice (nor another upload of it), artists as spread out, resting songs still resting, new
 * songs keeping their share, at most twice the requests.
 */
class MixLengthTest {
    private fun song(id: String, artist: String, title: String = "Song $id") = Song(id, title, listOf(ArtistRef(artist)), durationSec = 200)

    private fun noRepeats(mix: List<Song>) {
        assertEquals("no song twice", mix.size, mix.map { it.id }.toSet().size)
        assertEquals("nor another upload of one", mix.size, mix.map { LocalRadio.sameSong(it) }.toSet().size)
    }

    private fun spaced(mix: List<Song>) = mix.zipWithNext().forEach { (a, b) -> assertTrue("${a.primaryArtist} twice running", a.primaryArtist != b.primaryArtist) }

    private fun busiest(mix: List<Song>) = mix.groupingBy { it.primaryArtist }.eachCount().values.max().toDouble() / mix.size

    // ------------------------------------------------------------------ Mixes from the listener's own music

    /** Twelve genres of 6 artists, 30 songs each. */
    private val genres = (1..12).map { "genre%02d".format(it) }
    private val own = genres.flatMapIndexed { g, genre ->
        (1..6).flatMap { a -> (1..30).map { song("g$g-a$a-$it", "Artist $g-$a") } }
    }
    private fun genreOf(id: String) = genres[id.substring(1).substringBefore('-').toInt()]
    // Genre 1 is liked most, then 2 and so on.
    private fun liking(s: Song) = 0.9 - 0.05 * s.id.substring(1).substringBefore('-').toInt() + (s.id.hashCode() and 63) / 2000.0

    private fun listener(day: String = "2026-12-20", resting: Set<String> = emptySet(), songs: List<Song> = own, offline: Boolean = true) = LibraryMixes.Listener(
        day = day, songs = songs, liking = ::liking,
        rest = { if (it in resting) 0.05 else 1.0 }, resting = { it in resting },
        genreOf = { genreOf(it) }, artistPlays = mapOf("Artist 0-1" to 30, "Artist 1-2" to 20, "Artist 2-3" to 10),
        coListen = emptyMap(), offline = { offline },
    )

    private fun List<LibraryMixes.Drawn>.genreMixes() = filter { it.id.startsWith("lib:genre:") }

    @Test fun genreMixesAreThreeSixOrTen() {
        assertEquals("three as before", listOf("genre01", "genre02", "genre03"), LibraryMixes.make(listener()).genreMixes().map { it.key })
        assertEquals(genres.take(6), LibraryMixes.make(listener(), 6).genreMixes().map { it.key })
        assertEquals(genres.take(10), LibraryMixes.make(listener(), 10).genreMixes().map { it.key })
        // Three genres with songs enough and one with seven: that one makes no mix, however many are asked for.
        val few = own.filter { genreOf(it.id) in genres.take(3) } + own.filter { genreOf(it.id) == "genre04" }.take(7)
        for (n in listOf(3, 6, 10)) assertEquals(genres.take(3), LibraryMixes.make(listener(songs = few), n).genreMixes().map { it.key })
    }

    /** The mixes as YourMusic made them before the two choices. */
    private fun before(l: LibraryMixes.Listener): List<Pair<String, List<String>>> {
        fun j(id: String) = 0.85 + 0.3 * (((id + l.day).hashCode().toLong() and 0xffff) / 65535.0)
        val score = l.songs.associate { it.id to l.liking(it) * j(it.id) }
        val known = l.songs.sortedByDescending { score[it.id] ?: 0.0 }.distinctBy { LocalRadio.sameSong(it) }
        fun draw(songs: List<Song>, salt: String) = Variety.sample(songs, 40, Variety.daySeed(l.day, salt), sharpness = 1.5) { (score[it.id] ?: 0.0) * l.rest(it.id) }
        fun spread(list: List<Song>) = MadeForYou.interleave(list, emptyList(), list.size) { it.primaryArtist.lowercase() }
        val out = ArrayList<Pair<String, List<Song>>>()
        known.groupBy { l.genreOf(it.id) }.filterKeys { it != null }.entries.sortedByDescending { (_, s) -> s.sumOf { score[it.id] ?: 0.0 } }.take(3).forEach { (genre, songs) ->
            if (songs.size >= 8) out += "lib:genre:$genre" to spread(draw(songs, genre!!))
        }
        l.artistPlays.entries.sortedByDescending { it.value }.take(3).forEach { (artist, _) ->
            val theirs = draw(known.filter { it.primaryArtist.equals(artist, ignoreCase = true) }, "artist:$artist")
            if (theirs.size < 3) return@forEach
            val around = LocalRadio.pick(theirs.take(3), LocalRadio.Pool(known, l.coListen, l.liking, { l.genreOf(it) }), theirs.map { it.id }.toSet(), 20)
                .filter { it.related }.map { it.song }
            val list = MadeForYou.interleave(theirs.take(20), around, 40) { it.primaryArtist.lowercase() }
            if (list.size >= 8) out += "lib:artist:$artist" to list
        }
        val ready = known.filter { l.offline(it.id) }.sortedByDescending { score[it.id] ?: 0.0 }
        if (ready.size >= 8) out += "lib:offline" to spread(draw(ready, "lib:offline"))
        return out.map { (id, songs) -> id to songs.map { it.id } }
    }

    @Test fun withTheDefaultsTheMixesFromYourMusicAreTheSame() {
        for (d in 1..7) {
            val l = listener("2026-11-0$d", resting = own.filter { it.id.endsWith("-$d") }.map { it.id }.toSet())
            assertEquals(before(l), LibraryMixes.make(l).map { m -> m.id to m.songs.map { it.id } })
        }
    }

    @Test fun longMixesFromYourMusicCarryTheUsualOnesOn() {
        // Another upload of some songs, and some songs heard lately.
        val again = own.take(40).map { song(it.id + "-v", it.primaryArtist, it.title + " (Remastered)") }
        val resting = own.filter { it.id.endsWith("1") || it.id.endsWith("7") }.map { it.id }.toSet()
        val l = listener(resting = resting, songs = own + again)
        val usual = LibraryMixes.make(l).associateBy { it.id }
        val long = LibraryMixes.make(l, long = true)
        assertEquals(usual.keys, long.map { it.id }.toSet())
        for (m in long) {
            val base = usual.getValue(m.id).songs
            assertEquals("${m.id}: the usual mix comes first", base, m.songs.take(base.size))
            noRepeats(m.songs)
            val added = m.songs.drop(base.size)
            assertTrue("${m.id}: nothing added is resting", added.none { it.id in resting })
            assertTrue("${m.id}: artists as spread out (${busiest(m.songs)} against ${busiest(base)})", busiest(m.songs) <= busiest(base) + 1.0 / base.size)
        }
        val genre = long.genreMixes().first().songs
        assertEquals("a genre with enough songs fills its 100", 100, genre.size)
        // What's added never puts an artist twice running, the join included.
        spaced(genre.drop(usual.getValue(long.genreMixes().first().id).songs.size - 1))
        assertEquals(100, long.first { it.id == "lib:offline" }.songs.size)
        val artist = long.first { it.id == "lib:artist:Artist 0-1" }.songs
        val base = usual.getValue("lib:artist:Artist 0-1").songs
        fun share(s: List<Song>) = s.count { it.primaryArtist == "Artist 0-1" }.toDouble() / s.size
        assertTrue("longer (${artist.size})", artist.size > base.size)
        assertEquals("the artist's own songs keep their share", share(base), share(artist), 0.06)
    }

    @Test fun aLongMixIsShorterWhenThereArentEnough() {
        val few = own.filter { genreOf(it.id) == "genre01" }.take(55)
        val mix = LibraryMixes.make(listener(songs = few), long = true).genreMixes().single().songs
        noRepeats(mix)
        assertTrue("as long as there's songs for (${mix.size})", mix.size in 41..55)
    }

    // ------------------------------------------------------------------ Mixes that ask YouTube

    private val pop = listOf("NSYNC", "Britney Spears", "Backstreet Boys")
    private val library = pop.flatMap { a -> (1..120).map { song("${a.take(3)}$it", a) } }
    private val world = (1..90).flatMap { a -> (1..15).map { song("w$a-$it", "Artist $a") } }

    private inner class Youtube : Discovery.Sources {
        var asked = 0
        private fun slice(key: String, n: Int, offset: Int): List<Song> {
            val start = ((key.hashCode() and 0x7fffffff) + offset) % world.size
            return (0 until n).map { world[(start + it * 7) % world.size] }
        }
        override suspend fun radio(seed: Song): List<Song> { asked++; return slice(seed.id, 40, 0) }
        override suspend fun related(seed: Song): Related {
            asked++
            return Related(slice(seed.id, 30, 301), (1..5).map { i -> val n = ((seed.id.hashCode() and 0x7fff) + i * 3) % 90 + 1; ArtistItem("UC$n", "Artist $n", "", null) })
        }
        override suspend fun artistTop(artist: ArtistItem): List<Song> { asked++; return world.filter { it.primaryArtist == artist.title }.take(6) }
        override suspend fun catalog(artist: Discovery.LovedArtist): Discovery.Catalog {
            asked++
            return Discovery.Catalog(emptyList(), (1..3).map { AlbumItem("${artist.name}/$it", "Album $it", "Album", null) })
        }
        override suspend fun album(item: AlbumItem): CollectionPage {
            asked++
            return CollectionPage(item.id, CollectionKind.ALBUM, item.title, "", thumbnail = null, songs = (1..12).map { song("${item.id}/$it", item.id.substringBefore('/')) })
        }
    }

    private class Week(val mixes: List<List<Song>>, val asked: List<Int>) {
        val overlap get() = mixes.zipWithNext { a, b -> Variety.overlap(a.map { it.id }, b.map { it.id }) }.average()
        val distinct get() = mixes.flatten().map { it.id }.toSet().size
        val newShare get() = mixes.map { m -> m.count { it.id.startsWith("w") }.toDouble() / m.size }.average()
    }

    /** A week of Daily Mixes, each day's served songs resting the next (RecommendationsTest's measures). */
    private fun week(long: Boolean, hoursSince: (Song) -> Double? = { null }): Week = runBlocking {
        val served = HashMap<String, Int>()
        val asked = ArrayList<Int>()
        val mixes = (0 until 7).map { today ->
            val youtube = Youtube()
            val taste = MixMaker.Taste(
                library.map { s -> MixMaker.Known(s, if (s.id.endsWith("1")) 0.9 else 0.4, hoursSinceLast = hoursSince(s), servedDaysAgo = served[s.id]?.let { today - it }) },
                played = library.map { it.id }.toSet() + library.map { LocalRadio.sameSong(it) },
                refused = { _, _ -> false },
                servedDaysAgo = { id -> served[id]?.let { today - it } },
            )
            val made = MixMaker(youtube).make(MadeForYou.dailyRecipe("daily:1", pop.size, long), taste, LocalDate.of(2026, 11, 2).plusDays(today.toLong()).toString()) { true }
            made.songs.forEach { served[it.id] = today }
            asked += youtube.asked
            made.songs
        }
        Week(mixes, asked)
    }

    @Test fun aWeekOfLongDailyMixesIsAsVariedAsTheUsualOnes() {
        val usual = week(false)
        val long = week(true)
        long.mixes.forEach { m ->
            noRepeats(m); spaced(m)
            assertTrue("well over the usual 50 (${m.size})", m.size in 80..100)
        }
        // RecommendationsTest's measures.
        assertTrue("overlap with the day before ${long.overlap} against ${usual.overlap}", long.overlap <= usual.overlap + 0.01)
        assertTrue("more different songs in a week (${long.distinct})", long.distinct > usual.distinct)
        assertEquals("the share of new songs stays", usual.newShare, long.newShare, 0.05)
        assertTrue("no artist takes over", long.mixes.maxOf { busiest(it) } <= usual.mixes.maxOf { busiest(it) } + 0.02)
        long.asked.zip(usual.asked).forEach { (l, u) -> assertTrue("$l requests against $u", l <= 2 * u) }
    }

    @Test fun songsHeardLatelyStayOutOfWhatALongMixAdds() {
        val heard = library.filter { it.id.endsWith("3") }.map { it.id }.toSet()
        val long = week(true) { if (it.id in heard) 1.0 else null }
        val usual = week(false) { if (it.id in heard) 1.0 else null }
        // The first day's mixes have nothing served before them: the long one is the usual one and more, none of it heard.
        assertEquals(usual.mixes[0], long.mixes[0].take(usual.mixes[0].size))
        assertTrue(long.mixes[0].drop(usual.mixes[0].size).none { it.id in heard })
    }

    private fun listening() = Discovery.Listener(
        library.map { Discovery.Favorite(it, 1.0 + (it.id.hashCode() and 15)) },
        (1..90).map { Discovery.LovedArtist("Artist $it", "UC$it", 1.0 + it % 5) }, Heard.NOTHING,
    )

    @Test fun newToYouAndDeepCutsRunLongWithoutAskingMore() = runBlocking {
        for (deep in listOf(false, true)) {
            val asking = listOf(30, 100).map { size ->
                val youtube = Youtube()
                val made = Discovery(youtube).let { if (deep) it.deepCuts(listening(), "2026-11-02", size) else it.newToYou(listening(), "2026-11-02", size) }
                made.songs to youtube.asked
            }
            val (usual, long) = asking
            assertEquals("no request more", usual.second, long.second)
            assertEquals(usual.first, long.first.take(usual.first.size))
            assertTrue("${long.first.size}", long.first.size > 60)
            noRepeats(long.first); spaced(long.first)
            assertTrue(busiest(long.first) <= busiest(usual.first) + 1.0 / usual.first.size)
        }
    }

    @Test fun holidayMixesRunLongFromTheSameSearches() {
        val mix = HolidayMixes.all.first { !it.holidayOnly }
        val found = mix.seeds.mapIndexed { s, seed -> HolidayMixMaker.Found(seed, (1..40).map { i -> song("h$s-$i", "Artist ${(s * 7 + i) % 80}") }) }
        val usual = HolidayMixMaker.assemble(mix, found, "2026-W47")
        val long = HolidayMixMaker.assemble(mix, found, "2026-W47", 100)
        assertEquals(usual, long.take(usual.size))
        assertEquals(100, long.size)
        noRepeats(long); spaced(long)
        assertTrue(busiest(long) <= busiest(usual) + 1.0 / usual.size)
    }

    private fun release(i: Int) = ReleaseEntity("r$i", "a$i", "Artist $i", "Release $i", if (i % 2 == 0) "Album" else "Single", 2026, null, null, null, 0, false)

    @Test fun releaseRadarRunsLongWithAtMostTwiceTheAlbumsOpened() = runBlocking {
        suspend fun radar(releases: Int, size: Int): Pair<List<Song>, Int> {
            var opened = 0
            val songs = ReleaseRadar.radarSongs((1..releases).map(::release), size, { false }) { r ->
                opened++
                CollectionPage(r.id, CollectionKind.ALBUM, r.title, "", thumbnail = null, songs = (1..4).map { song("${r.id}-$it", r.artistName) })
            }
            return songs to opened
        }
        val usual = radar(100, 40)
        val long = radar(100, 100)
        assertEquals(40, usual.first.size)
        assertEquals(usual.first, long.first.take(40))
        assertTrue("${long.second} albums against ${usual.second}", long.second <= 2 * usual.second)
        assertTrue(long.first.size > 70)
        noRepeats(long.first)
        // Too few releases for 40: the same list and the same albums.
        assertEquals(radar(5, 40), radar(5, 100))
    }
}
