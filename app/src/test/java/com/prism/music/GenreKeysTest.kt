package com.prism.music

import com.prism.music.data.db.GenreEntity
import com.prism.music.data.db.MetaDao
import com.prism.music.data.db.MotionArtEntity
import com.prism.music.data.meta.MetaRepository
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Collections

/** Genres are kept per artist and song: names in any script stay apart, and an error answer isn't kept as one. */
class GenreKeysTest {
    private val kept: MutableMap<String, GenreEntity> = Collections.synchronizedMap(HashMap())
    private val dao = object : MetaDao {
        override suspend fun genre(key: String) = kept[key]
        override suspend fun genres(keys: List<String>) = keys.mapNotNull { kept[it] }
        override suspend fun putGenre(e: GenreEntity) { kept[e.key] = e }
        override suspend fun clearGenresBefore(before: Long) {}
        override suspend fun motion(key: String): MotionArtEntity? = null
        override suspend fun putMotion(e: MotionArtEntity) {}
    }

    private fun http(answer: (okhttp3.HttpUrl) -> String) = OkHttpClient.Builder().addInterceptor { chain ->
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(answer(chain.request().url).toResponseBody("application/json".toMediaType())).build()
    }.build()

    private fun song(id: String, artist: String) = Song(id, "Title", listOf(ArtistRef(artist)), durationSec = 200)

    @Test fun artistsInOtherScriptsDontShareAGenre() = runBlocking {
        val meta = MetaRepository(http { url ->
            val q = url.queryParameter("q")
            when (url.encodedPath) {
                "/search/artist" -> """{"data":[{"id":"${if (q == "あい") 1 else 2}","name":"$q","nb_fan":10}]}"""
                "/artist/1/albums" -> """{"data":[{"genre_id":132,"record_type":"album"}]}"""
                "/artist/2/albums" -> """{"data":[{"genre_id":152,"record_type":"album"}]}"""
                else -> "{}"
            }
        }, dao)
        assertNotEquals(meta.artistGenre("あい"), meta.artistGenre("うえ"))
    }

    @Test fun aSongsOldGuessUnderAnEmptyNameIsNotUsed() = runBlocking {
        kept["song3:old"] = GenreEntity("song3:old", "Pop", 1)
        kept["song3:latin"] = GenreEntity("song3:latin", "Pop", 1)
        val found = MetaRepository(http { "{}" }, dao).cachedGenres(listOf(song("old", "あい"), song("latin", "Beyoncé")))
        assertEquals(setOf("latin"), found.keys)
    }

    @Test fun anErrorForAnAlbumIsAskedAgain() = runBlocking {
        val meta = MetaRepository(http { url ->
            when (url.encodedPath) {
                "/search" -> """{"data":[{"title":"Title","duration":"200","artist":{"name":"Someone"},"album":{"id":"7"}}]}"""
                "/album/7" -> """{"error":{"type":"DataException","message":"no data","code":800}}"""
                else -> "{}"
            }
        }, dao)
        meta.genreFor(song("s", "Someone"))
        assertNull(kept["dzalbum:7"])
    }
}
