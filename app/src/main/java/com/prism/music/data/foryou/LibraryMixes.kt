package com.prism.music.data.foryou

import com.prism.music.data.model.Song

/**
 * Which songs make up the mixes from the listener's own music ([YourMusic]), apart from where the data comes from (so
 * it's unit-tested): one for each of their top genres and artists, and what's ready offline, each drawn by weighted
 * chance (the day's own draw) with what was heard lately resting.
 */
internal object LibraryMixes {
    /** A mix's songs: [key] is its genre or artist, [from] what its artists are named from. */
    class Drawn(val id: String, val key: String, val songs: List<Song>, val from: List<Song> = songs)

    class Listener(
        val day: String,
        /** The songs a mix can be made from (played, liked, downloaded, on the phone). */
        val songs: List<Song>,
        /** How likely they are to want it now (PlayLikelihood). */
        val liking: (Song) -> Double,
        /** [Variety.rest] and [Variety.resting], by id. */
        val rest: (String) -> Double,
        val resting: (String) -> Boolean,
        val genreOf: (String) -> String?,
        /** Each main artist's plays. */
        val artistPlays: Map<String, Int>,
        val coListen: Map<String, Map<String, Double>>,
        val offline: (String) -> Boolean,
    )

    /** [genreMixes]: how many top genres get a mix (#865). [long]: up to [MadeForYou.LONG_MIX] songs a mix, not 40 (#577). */
    fun make(l: Listener, genreMixes: Int = MadeForYou.GENRE_MIXES.first(), long: Boolean = false): List<Drawn> {
        fun j(id: String) = 0.85 + 0.3 * (((id + l.day).hashCode().toLong() and 0xffff) / 65535.0)
        val score = l.songs.associate { it.id to l.liking(it) * j(it.id) }
        // One copy of each song (the best liked), however many uploads of it you've played.
        val known = l.songs.sortedByDescending { score[it.id] ?: 0.0 }.distinctBy { LocalRadio.sameSong(it) }
        val out = ArrayList<Drawn>()
        fun weight(s: Song) = (score[s.id] ?: 0.0) * l.rest(s.id)

        // Each mix is drawn by weighted chance (the day's own draw), resting what was heard lately, instead of the same top forty.
        fun draw(songs: List<Song>, salt: String) = Variety.sample(songs, SIZE, Variety.daySeed(l.day, salt), sharpness = 1.5, weight = ::weight)
        // The songs a long mix can add: not resting, in their own draw's order.
        fun rested(songs: List<Song>, salt: String) = songs.filterNot { l.resting(it.id) }
            .let { Variety.sample(it, it.size, Variety.daySeed(l.day, "$salt+"), sharpness = 1.5, weight = ::weight) }
        fun artistOf(s: Song) = s.primaryArtist.lowercase()
        fun longer(base: List<Song>, pool: List<Song>, salt: String) = if (!long) base
            else Variety.extend(base, rested(pool, salt), emptyList(), MadeForYou.LONG_MIX, { false }, ::artistOf, LocalRadio::sameSong)

        val byGenre = known.groupBy { l.genreOf(it.id) }.filterKeys { it != null }
        byGenre.entries.sortedByDescending { (_, songs) -> songs.sumOf { score[it.id] ?: 0.0 } }.take(genreMixes).forEach { (genre, songs) ->
            if (songs.size < MIN_MIX) return@forEach
            out += Drawn("lib:genre:$genre", genre!!, longer(spread(draw(songs, genre)), songs, genre))
        }

        l.artistPlays.entries.sortedByDescending { it.value }.take(3).forEach { (artist, _) ->
            val all = known.filter { it.primaryArtist.equals(artist, ignoreCase = true) }
            val theirs = draw(all, "artist:$artist")
            if (theirs.size < 3) return@forEach
            // Their songs you know, with the ones you play around them.
            val pool = LocalRadio.Pool(known, l.coListen, l.liking, { l.genreOf(it) })
            fun around(exclude: List<Song>, count: Int) = LocalRadio.pick(theirs.take(3), pool, exclude.map { it.id }.toSet(), count)
                .filter { it.related }.map { it.song }
            var list = MadeForYou.interleave(theirs.take(20), around(theirs, 20), SIZE) { artistOf(it) }
            if (list.size < MIN_MIX) return@forEach
            if (long) {
                val their = artistOf(all.first())
                // The radio takes only a few songs of each artist at a time, so it's asked for the next ones until there's enough.
                val near = ArrayList<Song>()
                val asked = ArrayList(list)
                // (Each asking goes through the whole library, so there's an end to it.)
                for (round in 1..ROUNDS) {
                    if (near.size >= MadeForYou.LONG_MIX) break
                    val more = around(asked, MadeForYou.LONG_MIX)
                    if (more.isEmpty()) break
                    asked += more
                    near += more.filter { artistOf(it) != their && !l.resting(it.id) }
                }
                list = Variety.extend(list, near, rested(all, "artist:$artist"), MadeForYou.LONG_MIX, { artistOf(it) == their }, ::artistOf, LocalRadio::sameSong)
            }
            out += Drawn("lib:artist:$artist", artist, list)
        }

        // What plays with no connection at all: downloads, songs kept whole in the cache, files on the phone.
        val ready = known.filter { l.offline(it.id) }.sortedByDescending { score[it.id] ?: 0.0 }
        if (ready.size >= MIN_MIX) out += Drawn(YourMusic.OFFLINE_MIX, YourMusic.OFFLINE_MIX, longer(spread(draw(ready, YourMusic.OFFLINE_MIX)), ready, YourMusic.OFFLINE_MIX), from = ready)
        return out
    }

    /** The same artist not twice running where it can be helped. */
    private fun spread(list: List<Song>) = MadeForYou.interleave(list, emptyList(), list.size) { it.primaryArtist.lowercase() }

    const val MIN_MIX = 8
    const val SIZE = 40
    private const val ROUNDS = 6
}
