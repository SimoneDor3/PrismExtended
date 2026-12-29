package com.prism.music.playback

import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.RendererCapabilities
import org.junit.Assert.assertTrue
import org.robolectric.Shadows.shadowOf
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * #845: a music video as Prism plays it (its sound and its picture, two files side by side) from made-up files, with what
 * was asked of each counted and the two renderers standing in for the phone's decoders.
 */
@OptIn(UnstableApi::class)
internal object PictureRig {
    const val SECONDS = 180
    /** One second of the picture: 2.4 Mbps, about a 1080p music video. */
    const val PICTURE_BYTES_A_SECOND = 300_000

    /** 8 kHz 16-bit mono silence. */
    val sound: Fake by lazy {
        val data = 8_000 * 2 * SECONDS
        val head = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        head.put("RIFF".toByteArray()).putInt(36 + data).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
        head.putInt(8_000).putInt(16_000).putShort(2).putShort(16).put("data".toByteArray()).putInt(data)
        Fake(head.array(), 44L + data)
    }

    /** An MP4 with one video track of [SECONDS] frames, one a second, every one a key frame. */
    val picture: Fake by lazy {
        fun box(type: String, body: DataOutputStream.() -> Unit): ByteArray {
            val b = ByteArrayOutputStream().also { DataOutputStream(it).body() }.toByteArray()
            return ByteArrayOutputStream().also { o -> DataOutputStream(o).run { writeInt(8 + b.size); write(type.toByteArray()); write(b) } }.toByteArray()
        }
        fun DataOutputStream.zeros(n: Int) = write(ByteArray(n))
        fun DataOutputStream.matrix() { for (v in intArrayOf(0x10000, 0, 0, 0, 0x10000, 0, 0, 0, 0x40000000)) writeInt(v) }
        val ms = SECONDS * 1000
        fun moov(dataAt: Int) = box("moov") {
            write(box("mvhd") { writeInt(0); writeInt(0); writeInt(0); writeInt(1000); writeInt(ms); writeInt(0x10000); writeShort(0x100); zeros(10); matrix(); zeros(24); writeInt(2) })
            write(box("trak") {
                write(box("tkhd") { writeInt(7); writeInt(0); writeInt(0); writeInt(1); writeInt(0); writeInt(ms); zeros(16); matrix(); writeInt(640 shl 16); writeInt(360 shl 16) })
                write(box("mdia") {
                    write(box("mdhd") { writeInt(0); writeInt(0); writeInt(0); writeInt(1000); writeInt(ms); writeShort(0x55c4); writeShort(0) })
                    write(box("hdlr") { writeInt(0); writeInt(0); write("vide".toByteArray()); zeros(13) })
                    write(box("minf") {
                        write(box("vmhd") { writeInt(1); zeros(8) })
                        write(box("stbl") {
                            write(box("stsd") {
                                writeInt(0); writeInt(1)
                                write(box("H263") { zeros(6); writeShort(1); zeros(16); writeShort(640); writeShort(360); writeInt(0x480000); writeInt(0x480000); writeInt(0); writeShort(1); zeros(32); writeShort(24); writeShort(-1) })
                            })
                            write(box("stts") { writeInt(0); writeInt(1); writeInt(SECONDS); writeInt(1000) })
                            write(box("stsc") { writeInt(0); writeInt(1); writeInt(1); writeInt(SECONDS); writeInt(1) })
                            write(box("stsz") { writeInt(0); writeInt(PICTURE_BYTES_A_SECOND); writeInt(SECONDS) })
                            write(box("stco") { writeInt(0); writeInt(1); writeInt(dataAt) })
                        })
                    })
                })
            })
        }
        val ftyp = box("ftyp") { write("isom".toByteArray()); writeInt(0); write("isom".toByteArray()) }
        val data = SECONDS.toLong() * PICTURE_BYTES_A_SECOND
        val head = ByteArrayOutputStream().apply {
            val at = ftyp.size + moov(0).size + 8
            write(ftyp); write(moov(at)); DataOutputStream(this).run { writeInt((data + 8).toInt()); write("mdat".toByteArray()) }
        }.toByteArray()
        Fake(head, head.size + data)
    }

    /** A file: [head], then zeros to [length]. */
    class Fake(val head: ByteArray, val length: Long)

    /** Counts what is asked of each file ([bytes], [opened]) by its id: "sound" or "picture" and the song's own. */
    class Meter {
        val bytes = ConcurrentHashMap<String, AtomicLong>()
        val opened = java.util.concurrent.CopyOnWriteArrayList<String>()
        /** The picture's server doesn't answer while this is on: its reads wait (a slow or lost connection). */
        @Volatile var pictureStalls = false
        /** How much of the picture its server gives before it makes the reader wait. */
        @Volatile var pictureUpTo = Long.MAX_VALUE
        val pictureGiven = AtomicLong()
        fun read(key: String) = bytes[key]?.get() ?: 0L
        fun source(kind: String, file: Fake) = DataSource.Factory { Source(this, kind, file) }
    }

    private class Source(private val meter: Meter, private val kind: String, private val file: Fake) : BaseDataSource(true) {
        private var uri: Uri? = null
        private var at = 0L
        private var key = ""

        override fun open(dataSpec: DataSpec): Long {
            uri = dataSpec.uri
            key = "$kind ${dataSpec.uri.lastPathSegment}"
            meter.opened += "$key@${dataSpec.position}"
            transferInitializing(dataSpec)
            at = dataSpec.position
            transferStarted(dataSpec)
            return file.length - at
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (at >= file.length) return C.RESULT_END_OF_INPUT
            while (kind == "picture" && (meter.pictureStalls || meter.pictureGiven.get() >= meter.pictureUpTo)) {
                try { Thread.sleep(5) } catch (e: InterruptedException) { throw java.io.InterruptedIOException() }
            }
            val n = minOf(length.toLong(), file.length - at).toInt()
            for (i in 0 until n) buffer[offset + i] = (at + i).let { if (it < file.head.size) file.head[it.toInt()] else 0 }
            at += n
            meter.bytes.getOrPut(key) { AtomicLong() }.addAndGet(n.toLong())
            if (kind == "picture") meter.pictureGiven.addAndGet(n.toLong())
            bytesTransferred(n)
            return n
        }

        override fun getUri(): Uri? = uri
        override fun close() { if (uri != null) { uri = null; transferEnded() } }
    }

    /**
     * Takes its track's samples as they come due, and says what a decoder would about being ready. The sound is taken a
     * second ahead, as a phone's sound output does: near a song's end the player is reading the next one already.
     */
    class FakeRenderer(type: Int) : BaseRenderer(type) {
        private val buf = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
        private var ended = false
        private var joining = false
        private val held = ArrayDeque<Long>()
        private val takesAheadUs = if (type == C.TRACK_TYPE_AUDIO) 1_000_000L else 0L
        /** The time of the last sample whose turn has come. */
        @Volatile var shownUs = C.TIME_UNSET
        /** Times it was started over: a decoder there loses what it has, which is heard as a gap. */
        @Volatile var resets = 0
        @Volatile var enabled = false
        /** A kind of picture this phone has no decoder for: as Media3's, asked first it says so, given it anyway it fails. */
        @Volatile var cannot: String? = null

        override fun getName() = "Fake$trackType"
        override fun supportsFormat(format: Format): Int = RendererCapabilities.create(
            when {
                MimeTypes.getTrackType(format.sampleMimeType) != trackType -> C.FORMAT_UNSUPPORTED_TYPE
                format.sampleMimeType == cannot -> C.FORMAT_UNSUPPORTED_SUBTYPE
                else -> C.FORMAT_HANDLED
            },
        )
        override fun onEnabled(joining: Boolean, mayRenderStartOfStream: Boolean) { this.joining = joining; enabled = true }
        override fun onDisabled() { enabled = false; held.clear(); shownUs = C.TIME_UNSET }
        override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamIsResetToKeyFrame: Boolean) { ended = false; held.clear(); resets++ }

        override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
            while (true) {
                while (held.isNotEmpty() && held.first() <= positionUs) shownUs = held.removeFirst() - streamOffsetUs
                if (ended || held.isNotEmpty() && held.last() > positionUs + takesAheadUs) return
                buf.clear()
                // (Asked for once: the renderer empties it each time.)
                val holder = formatHolder
                when (readSource(holder, buf, 0)) {
                    C.RESULT_BUFFER_READ -> if (buf.isEndOfStream) ended = true else { held.addLast(buf.timeUs); joining = false }
                    C.RESULT_FORMAT_READ -> holder.format?.takeIf { it.sampleMimeType == cannot }
                        ?.let { throw createRendererException(IllegalStateException("no decoder"), it, androidx.media3.common.PlaybackException.ERROR_CODE_DECODER_INIT_FAILED) }
                    else -> return
                }
            }
        }

        // As Media3's: a picture joining a song that plays holds nothing up until its first frame.
        override fun isReady() = held.isNotEmpty() || ended || joining || isSourceReady
        override fun isEnded() = ended && held.isEmpty()
    }

    /** Runs [player] for [ms] of its clock, its playback thread kept in step. */
    fun run(player: ExoPlayer, ms: Long, stepMs: Long = 50) = repeat((ms / stepMs).toInt()) { step(player, stepMs) }

    fun step(player: ExoPlayer, stepMs: Long = 20) {
        shadowOf(Looper.getMainLooper()).idleFor(stepMs, TimeUnit.MILLISECONDS)
        sync(player)
        shadowOf(Looper.getMainLooper()).idle()
        // The loader threads are real ones: a moment for them.
        Thread.sleep(1)
    }

    fun sync(player: ExoPlayer) {
        val latch = CountDownLatch(1)
        if (Handler(player.playbackLooper).post { latch.countDown() }) latch.await(5, TimeUnit.SECONDS)
    }

    fun waitFor(player: ExoPlayer, what: String, tries: Int = 1_500, ok: () -> Boolean) {
        var n = 0
        while (!ok()) {
            assertTrue("timed out waiting for $what (${player.playbackState}, at ${player.currentPosition}, error ${player.playerError?.cause})", n++ < tries)
            step(player)
        }
    }

    fun ready(p: Player) = p.playbackState == Player.STATE_READY
}
