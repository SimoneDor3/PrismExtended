package desktop.connect

import com.prism.music.data.model.Song
import com.prism.music.playback.together.PartyPlayer
import com.prism.music.playback.together.PlayerReading
import desktop.player.PlayerController
import desktop.player.RepeatMode

/** This computer's player as a Listen together session steers it ([PartyPlayer]): everything here is called in its steering context. */
internal class PartyPlayerHere(
    private val player: PlayerController,
    /** "Bluetooth delay" of the sound device in use, in ms. */
    private val delay: () -> Int,
    /** It isn't what it was at the last [read]: another device, or the slider was moved. */
    private val delayMoved: () -> Unit,
    private val now: () -> Long,
    /** A session's songs are about to come (true: as a new queue; false: after the song that is on). False: it's over, so they may not. */
    private val mayTake: (loads: Boolean) -> Boolean = { true },
) : PartyPlayer {
    /**
     * Asked to go to [at] (of [song], if it's another one), and not heard there yet. The player does as asked on a thread of
     * its own: until it has ([PlayerController.placed] says so), what it reads is still the place before.
     */
    private class Asked(val at: Long, val placed: Long, val song: String?, val ns: Long)
    private var asked: Asked? = null
    private var delayWas: Int? = null

    override fun read(): PlayerReading {
        // (In this order: once it is placed, the state and the position are the new ones.)
        val placed = player.placed
        val s = player.state.value
        val pos = player.positionNow()
        val d = delay()
        if (delayWas != d) { val moved = delayWas != null; delayWas = d; if (moved) delayMoved() }
        asked?.let { a ->
            val there = placed >= a.placed && (a.song == null || s.current?.id == a.song)
            // Its sound is out; or there's none to wait for (paused, over, or asked to its very end).
            val heard = pos > a.at + 5 || pos < a.at - 1_000 || !s.playing || s.ended || s.skipping || s.durationMs > 0 && a.at >= s.durationMs - 50
            if (there && heard || now() - a.ns > ASKED_NS) asked = null
        }
        return PlayerReading(
            songId = s.current?.id,
            positionMs = (pos - d).toDouble(),
            wantsPlay = s.playing,
            moving = s.playing && !s.buffering && !s.skipping && asked == null,
            durationMs = s.durationMs.coerceAtLeast(0),
            // (On Repeat one, or with the sleep timer waiting for the song's end, the next song doesn't follow by itself.)
            nextId = if (s.repeat == RepeatMode.ONE && !following || s.sleepEndOfSong) null else s.coming.firstOrNull()?.let { s.queue.getOrNull(it)?.id },
            ended = s.ended,
            refused = s.skipping,
        )
    }

    private fun ask(at: Long, steps: Int, song: String? = null) { asked = Asked(at, player.placed + steps, song, now()) }
    private fun heardAt(positionMs: Double) = (positionMs + delay()).toLong().coerceAtLeast(0)

    /** As a guest; set as [DesktopTogether] tells the player ([PlayerController.setParty]). */
    @Volatile var following = false
    @Volatile override var ready = false
    override val lagMs get() = player.speedLagMs
    override val canNudge get() = true
    override val rough get() = player.silentClock
    override val live get() = player.state.value.current?.isLive == true
    override fun speed(x: Double) = player.partySpeed(x)

    override fun load(songs: List<Song>, positionMs: Double?, play: Boolean) {
        val at = positionMs?.let(::heardAt) ?: 0L
        if (!mayTake(true)) return
        ask(at, 1, songs.firstOrNull()?.id)
        // (Never started to be paused: a moment of it would be heard.)
        player.partyLoad(songs, at, play)
    }
    override fun go(positionMs: Double?) {
        positionMs?.let(::heardAt)?.let { ask(it, 1); player.seekTo(it) }
        if (!player.state.value.playing) player.play()
    }
    override fun next(positionMs: Double) {
        val s = player.state.value
        val i = s.coming.firstOrNull() ?: return
        val at = heardAt(positionMs)
        ask(at, 2, s.queue.getOrNull(i)?.id)
        player.skipTo(i)
        player.seekTo(at)
        player.play()
    }
    override fun stopAtEnd(on: Boolean) = player.partyStopAtEnd(on)
    override fun hold(positionMs: Double?) {
        asked = null
        player.pause()
        positionMs?.let { player.seekTo(heardAt(it)) }
    }
    override fun upcoming(songs: List<Song>) { if (mayTake(false)) player.putUpcoming(songs) }

    private companion object {
        /** Longer than any load: never heard there, whatever the reason, isn't waited for for ever. */
        const val ASKED_NS = 20_000_000_000L
    }
}

/** What plays after the current song here, as the host has it. The host's order counts: Shuffle is off here. */
internal fun PlayerController.putUpcoming(wanted: List<Song>) {
    if (state.value.shuffle) setShuffle(false)
    val st = state.value
    val upcoming = st.queue.drop(st.index + 1).map { it.id }
    if (upcoming == wanted.map { it.id }) return
    for (i in st.queue.lastIndex downTo st.index + 1) removeAt(i)
    if (wanted.isNotEmpty()) addToQueue(wanted)
}
