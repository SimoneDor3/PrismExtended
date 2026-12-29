package com.prism.music

import com.prism.music.data.foryou.Discovery
import com.prism.music.data.foryou.Heard
import com.prism.music.data.foryou.LocalRadio
import com.prism.music.data.foryou.MadeForYou
import com.prism.music.data.foryou.MixMaker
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
import org.junit.Test

/**
 * 1.9.1 ("Songs in a mix", #577): with the choice left alone, every mix is the very one it was before, song for song,
 * from the same requests. The values here were taken by running these mixes on the code from before the choice.
 */
class MixDefaultsTest {
    private fun song(id: String, artist: String) = Song(id, "Song $id", listOf(ArtistRef(artist)), durationSec = 200)

    private val artists = listOf("NSYNC", "Britney Spears", "Backstreet Boys")
    private val library = artists.flatMap { a -> (1..30).map { song("${a.take(3)}$it", a) } }
    private val world = (1..40).flatMap { a -> (1..15).map { song("w$a-$it", "Artist $a") } }

    private inner class Youtube : Discovery.Sources {
        var asked = 0
        private fun slice(key: String, n: Int, offset: Int): List<Song> {
            val start = ((key.hashCode() and 0x7fffffff) + offset) % world.size
            return (0 until n).map { world[(start + it * 7) % world.size] }
        }
        override suspend fun radio(seed: Song): List<Song> { asked++; return slice(seed.id, 25, 0) }
        override suspend fun related(seed: Song): Related {
            asked++
            return Related(slice(seed.id, 20, 101), (1..5).map { i -> val n = ((seed.id.hashCode() and 0x7fff) + i * 3) % 40 + 1; ArtistItem("UC$n", "Artist $n", "", null) })
        }
        override suspend fun artistTop(artist: ArtistItem): List<Song> { asked++; return world.filter { it.primaryArtist == artist.title }.take(6) }
        override suspend fun catalog(artist: Discovery.LovedArtist): Discovery.Catalog {
            asked++
            return Discovery.Catalog(emptyList(), (1..3).map { AlbumItem("${artist.name}/$it", "Album $it", "Album", null) })
        }
        override suspend fun album(item: AlbumItem): CollectionPage {
            asked++
            val name = item.id.substringBefore('/')
            return CollectionPage(item.id, CollectionKind.ALBUM, item.title, "", thumbnail = null, songs = (1..12).map { song("${item.id}/$it", name) })
        }
    }

    private fun print(songs: List<Song>) = songs.joinToString(",") { it.id }.hashCode()

    private fun taste() = MixMaker.Taste(
        library.map { MixMaker.Known(it, 0.3 + (it.id.hashCode() and 63) / 100.0) },
        played = library.map { it.id }.toSet() + library.map { LocalRadio.sameSong(it) },
        refused = { _, _ -> false },
    )

    @Test fun dailyAndTimeMixes() = runBlocking {
        val youtube = Youtube()
        val daily = (2..8).flatMap { MixMaker(youtube).make(MadeForYou.dailyRecipe("daily:1", 3), taste(), "2026-11-0$it") { true }.songs }
        val time = (2..8).flatMap { MixMaker(youtube).make(MadeForYou.timeRecipe, taste(), "2026-11-0$it") { true }.songs }
        assertEquals("daily -928200162 time -1291643943 asked 140", "daily ${print(daily)} time ${print(time)} asked ${youtube.asked}")
    }

    @Test fun newToYouAndDeepCuts() = runBlocking {
        val youtube = Youtube()
        val listener = Discovery.Listener(
            library.map { Discovery.Favorite(it, 1.0 + (it.id.hashCode() and 15)) },
            (1..40).map { Discovery.LovedArtist("Artist $it", "UC$it", 1.0 + it % 5) }, Heard.NOTHING,
        )
        val new = Discovery(youtube).newToYou(listener, "2026-11-02").songs
        val deep = Discovery(youtube).deepCuts(listener, "2026-11-02").songs
        assertEquals("new -1946362814 30 deep -1181069102 30 asked 39", "new ${print(new)} ${new.size} deep ${print(deep)} ${deep.size} asked ${youtube.asked}")
    }

    @Test fun holidayMix() {
        val mix = HolidayMixes.all.first { !it.holidayOnly }
        val found = mix.seeds.mapIndexed { s, seed ->
            HolidayMixMaker.Found(seed, (1..30).map { i -> song("h$s-$i", "Artist ${(s * 7 + i) % 45}") })
        }
        val songs = HolidayMixMaker.assemble(mix, found, "2026-W47")
        assertEquals("holiday -770327582 50", "holiday ${print(songs)} ${songs.size}")
    }
}
