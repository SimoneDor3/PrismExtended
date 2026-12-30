package desktop.player

import com.prism.music.data.model.Song
import com.prism.music.data.stream.LiveStreamException
import java.io.EOFException

/**
 * Live stations (B43): a 24/7 radio or a YouTube Music live stream has no file to read, only an HLS playlist that
 * grows. Songs marked live, and any song whose lookup turns out to be live ([LiveStreamException], as the phone finds
 * out at play time), open their playlist ([manifest]: the resolver's `liveManifest`) through [FfmpegAudioDecoder];
 * everything else goes to [inner] as before. Nothing about the player itself changes: a live track is a decoder
 * without a length.
 */
class LiveTrackOpener(
    private val inner: TrackOpener,
    private val manifest: (String) -> String,
    /** The sound rendition of a master playlist ([LiveHls.soundUrl]); as given by default (tests). */
    private val pickSound: (String) -> String = { it },
    private val open: (url: String, name: String) -> Decoder = { url, name -> FfmpegAudioDecoder(url, name) },
) : TrackOpener {
    override fun open(song: Song, startMs: Long, key: Long): Track {
        if (!song.isLive) {
            try {
                return inner.open(song, startMs, key)
            } catch (e: LiveStreamException) {
                // On air after all: on to its playlist below.
            }
        }
        val dec = open(pickSound(manifest(song.id)), "live ${song.id}")
        return Track(key, if (dec.durationFrames <= 0) OnAir(dec, startMs) else dec, formatOf(dec))
    }

    override fun forget(song: Song, refused: Boolean, unavailable: Boolean) = inner.forget(song, refused, unavailable)

    /**
     * A station on air never comes to its end: when FFmpeg says so, the connection broke off (its HLS reader tells the two
     * the same way). Said as the network trouble it is, so the player opens the station again, or waits for the network,
     * instead of going on to the next song. One that has really gone off the air fails to open and is skipped with the
     * reason (no words of its own here: the player's are in every language). Frames count on from [startMs], where the one before broke off.
     */
    private class OnAir(private val dec: Decoder, startMs: Long) : Decoder by dec {
        private val before = startMs * dec.sampleRate / 1000
        @Volatile private var closed = false
        override fun read(): PcmChunk? {
            val c = dec.read() ?: if (closed) return null else throw EOFException()
            return if (before == 0L) c else PcmChunk(c.data, c.frames, c.startFrame + before)
        }
        override fun close() { closed = true; dec.close() }
    }

    companion object {
        /** "live aac 128 kbps 48 kHz", as Stats for nerds shows it. */
        fun formatOf(dec: Decoder): String =
            "live ${dec.codec}" + ((dec as? FfmpegAudioDecoder)?.kbps?.takeIf { it > 0 }?.let { " $it kbps" } ?: "") +
                " ${dec.sampleRate / 1000.0}".removeSuffix(".0") + " kHz" + (if (dec.channels == 1) " mono" else "")
    }
}
