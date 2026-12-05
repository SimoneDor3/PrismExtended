package com.prism.music.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.prism.music.playback.OutputTap
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Debug builds only (1.8.8.1, #610: measured sound checks). Records what each of Prism's players hands its audio track
 * (the main player, and every second player Mix, "Blend when I skip" and the editor's Listen make), each to its own WAV
 * on one shared clock, with its volume changes beside it as an ffmpeg `asendcmd` file (for a filter named
 * `volume@<file name>`), so the PC can rebuild what was
 * heard and measure it. Off until asked; nothing is touched while off but a copy of each buffer.
 *
 *     adb shell am broadcast -p com.prism.music.dev -a com.prism.music.debug.RECORD --es cmd start
 *     adb shell am broadcast -p com.prism.music.dev -a com.prism.music.debug.RECORD --es cmd stop
 *
 * Files: `Android/data/<package>/files/recordings/rec-<time>/` (`<label>.wav`, `<label>.cmd`, `events.txt`). Stops by
 * itself after [MAX_MS].
 *
 * Where a piece reaches the speaker is worked out from the player's own reported position (its freshest reading over the
 * last [WINDOW_MS]): the rebuilt mix is what the players say they played. A delay added after the audio track (an effect
 * on the audio session, the output's own processing) is not in it.
 */
@UnstableApi
object OutputRecorder : OutputTap.Recorder {
    const val ACTION = "com.prism.music.debug.RECORD"
    private const val TAG = "PrismRecorder"
    private const val MAX_MS = 15 * 60_000L
    private const val PROBE_MS = 10L
    private const val WINDOW_MS = 600L
    /** At most this much sound waits for a fresh reading after a flush. */
    private const val HOLD_MS = 20_000L

    /**
     * After a flush, is the player's reading of [heardNowUs] (song time now) of the new place, which starts at
     * [firstPieceUs]? A reading still of the old place (the song before a skip, or before a seek) is far from it.
     * Between 3 s before (what is still in the audio track's buffer) and 5 s after (time since the flush).
     */
    @JvmStatic
    fun readingIsOfTheNewPlace(heardNowUs: Long, firstPieceUs: Long): Boolean =
        firstPieceUs != Long.MIN_VALUE && heardNowUs in (firstPieceUs - 3_000_000)..(firstPieceUs + 5_000_000)

    private lateinit var app: Context
    private val main = Handler(Looper.getMainLooper())
    private val taps = CopyOnWriteArrayList<Tap>()
    private var count = 0

    private class Session(val dir: File, val t0Us: Long) {
        val tracks = ArrayList<Pair<String, OutputTrack>>()
        @Volatile var open = true
    }
    @Volatile private var session: Session? = null

    @JvmStatic
    fun install(context: Context) {
        if (OutputTap.recorder != null) return
        app = context.applicationContext
        OutputTap.recorder = this
        ContextCompat.registerReceiver(app, object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                when (intent.getStringExtra("cmd")) {
                    "start" -> start()
                    "stop" -> stop()
                    else -> Log.i(TAG, "cmd start or stop; recording now: ${session?.dir}")
                }
            }
        }, IntentFilter(ACTION), ContextCompat.RECEIVER_EXPORTED)
        Log.i(TAG, "ready: adb shell am broadcast -p ${app.packageName} -a $ACTION --es cmd start")
    }

    private fun nowUs() = SystemClock.elapsedRealtimeNanos() / 1000

    fun start() {
        if (session != null) stop()
        val root = app.getExternalFilesDir("recordings") ?: File(app.filesDir, "recordings")
        val dir = File(root, "rec-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())).apply { mkdirs() }
        session = Session(dir, nowUs())
        main.post(probe)
        main.postDelayed(autoStop, MAX_MS)
        Log.i(TAG, "recording to $dir")
    }

    fun stop() {
        val s = session ?: return
        session = null
        s.open = false
        main.removeCallbacks(probe)
        main.removeCallbacks(autoStop)
        val lines = ArrayList<String>()
        synchronized(s.tracks) {
            for ((label, t) in s.tracks) {
                t.close()
                lines += "$label.wav: starts at %.3f s, %.3f s long, %d Hz %d ch".format((t.startUs ?: 0) / 1e6, t.frames.toDouble() / t.rate, t.rate, t.channels)
                t.events.forEach { lines += "  $label $it" }
            }
        }
        for (tap in taps) tap.cmds?.let { runCatching { it.close() } }
        for (tap in taps) { tap.cmds = null; tap.track = null }
        File(s.dir, "events.txt").writeText(lines.joinToString("\n") + "\n")
        Log.i(TAG, "stopped: ${s.dir}\n" + lines.joinToString("\n"))
    }

    private val autoStop = Runnable { stop() }

    override fun processor(label: String, shiftMs: () -> Long): AudioProcessor =
        Tap(if (label == "main") label else "$label${++count}", shiftMs).also { taps += it }

    override fun watch(processor: AudioProcessor, player: ExoPlayer, shiftMs: () -> Long) {
        val t = processor as? Tap ?: return
        t.player = player
        t.playerShift = shiftMs
    }

    /** Every [PROBE_MS] while recording: each player's place against the clock, and its volume. */
    private val probe = object : Runnable {
        override fun run() {
            val s = session ?: return
            val now = nowUs()
            for (t in taps) t.look(s, now)
            main.postDelayed(this, PROBE_MS)
        }
    }

    private class Lead { var best = Long.MIN_VALUE; var from = 0L; var last = Long.MIN_VALUE }

    /** A player's pass-through: copies each buffer to its file while recording, where it'll be heard. */
    private class Tap(val label: String, val shiftMs: () -> Long) : BaseAudioProcessor() {
        @Volatile var player: ExoPlayer? = null
        @Volatile var playerShift: () -> Long = { 0L }
        @Volatile var track: OutputTrack? = null
        @Volatile var cmds: java.io.Writer? = null
        /**
         * The song time at the speaker against the clock: song = [speed] × clock + [leadUs] (µs), by the freshest reading of
         * the last window (a reading is never ahead of the sound); MIN_VALUE: not known.
         */
        @Volatile var leadUs = Long.MIN_VALUE
        @Volatile var speed = 1f
        private val lead = Lead()
        private var lastVolume = Float.NaN
        private var rate = 48_000
        private var channels = 2
        private var float = false
        private var flushUs: Long? = null
        private var frames = 0L
        /** Set at a flush; cleared by the first reading of the new place ([look]). Pieces wait in [held] meanwhile. */
        @Volatile var stale = false
        /** The song time of the first piece after the flush (µs); MIN_VALUE until it comes. */
        @Volatile var staleFromUs = Long.MIN_VALUE
        private val held = ArrayDeque<Triple<FloatArray, Long, Long>>()
        private var heldFrames = 0L

        /** Main thread: the player's reading now, and its volume (written as a command when it changes). */
        fun look(s: Session, now: Long) {
            val p = player ?: return
            // Let go of with its player (each blend makes a second player).
            if (runCatching { p.isReleased }.getOrDefault(false)) {
                // 1.8.8.5: its volume file is closed now (stop() only reaches the players still here): the blends'
                // second players' fades were lost, so the PC played their songs at full volume throughout.
                cmds?.let { runCatching { it.close() } }; cmds = null
                player = null; taps.remove(this); return
            }
            if (p.playbackState == androidx.media3.common.Player.STATE_IDLE) return
            if (p.isPlaying && stale) {
                // After a flush (a skip, a seek, the next song): wait for a reading of the new place, then start afresh.
                val sp = p.playbackParameters.speed
                val l = (p.currentPosition + playerShift()) * 1000 - (sp * now).toLong()
                if (readingIsOfTheNewPlace((sp * now).toLong() + l, staleFromUs)) {
                    lead.best = l; lead.from = now; lead.last = l; speed = sp; leadUs = l
                    stale = false
                }
            } else if (p.isPlaying) {
                val sp = p.playbackParameters.speed
                val l = (p.currentPosition + playerShift()) * 1000 - (sp * now).toLong()
                // A seek, a stall or a new speed: start the window afresh.
                if (sp != speed || (lead.last != Long.MIN_VALUE && kotlin.math.abs(l - lead.last) > 300_000)) {
                    lead.best = Long.MIN_VALUE; lead.from = now; leadUs = Long.MIN_VALUE; speed = sp
                }
                lead.last = l
                if (lead.from == 0L) lead.from = now
                lead.best = maxOf(lead.best, l)
                if (leadUs == Long.MIN_VALUE || now - lead.from >= WINDOW_MS * 1000) {
                    leadUs = lead.best
                    if (now - lead.from >= WINDOW_MS * 1000) { lead.from = now; lead.best = l }
                }
            } else { lead.last = Long.MIN_VALUE; lead.from = 0L; lead.best = Long.MIN_VALUE }
            val v = p.volume
            val t = track
            if (v != lastVolume && t != null) {
                // The file's first command at its very start: ffmpeg's filter begins at full volume, and a second player
                // starts silent before a blend.
                val atS = if (lastVolume.isNaN()) 0.0 else t.fileSeconds(now - s.t0Us)
                lastVolume = v
                // Each file's own filter name: ffmpeg sends a command to every filter of that name in the graph.
                cmds?.let { w ->
                    w.write("%.4f volume@%s volume %.6f;\n".format(Locale.US, atS, t.file.nameWithoutExtension, v))
                    w.flush()
                }
            }
        }

        override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
            if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT && inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT) return AudioProcessor.AudioFormat.NOT_SET
            return inputAudioFormat
        }

        override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
            rate = inputAudioFormat.sampleRate.takeIf { it > 0 } ?: rate
            channels = inputAudioFormat.channelCount.takeIf { it > 0 } ?: channels
            float = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
            flushUs = streamMetadata.positionOffsetUs.takeIf { it != C.TIME_UNSET }
            frames = 0
            // What was held and never placed is not heard (flushed away); what comes now waits for a fresh reading.
            held.clear(); heldFrames = 0
            staleFromUs = Long.MIN_VALUE
            stale = true
        }

        override fun onReset() {
            flushUs = null
            frames = 0
        }

        override fun queueInput(inputBuffer: ByteBuffer) {
            val bytes = inputBuffer.remaining()
            if (bytes == 0) return
            val s = session
            val frameBytes = (if (float) 4 else 2) * channels
            val count = bytes / frameBytes
            val at = flushUs
            val l = leadUs
            val sp = speed
            if (s != null && s.open && at != null) {
                val mediaUs = at + frames * 1_000_000 / rate + shiftMs() * 1000
                val src = inputBuffer.duplicate().order(ByteOrder.nativeOrder())
                val samples = FloatArray(count * channels) { if (float) src.float else src.short / 32768f }
                val endUs = mediaUs + count * 1_000_000L / rate
                if (stale || l == Long.MIN_VALUE) {
                    // 1.8.8.5: not known yet where this is heard (the A16 queued 3 s of a skipped-to song on the old
                    // song's reading): keep it until a reading comes, up to HOLD_MS.
                    if (stale && staleFromUs == Long.MIN_VALUE) staleFromUs = mediaUs
                    held.addLast(Triple(samples, mediaUs, endUs)); heldFrames += count
                    while (heldFrames > HOLD_MS * rate / 1000 && held.size > 1) heldFrames -= held.removeFirst().first.size / channels
                } else {
                    val t = trackFor(s)
                    // (This is before the player's speed change: at another speed it's stretched to the time it's heard over.)
                    while (held.isNotEmpty()) {
                        val (hs, hm, he) = held.removeFirst()
                        t.place(((hm - l) / sp).toLong() - s.t0Us, OutputTrack.stretch(hs, channels, sp), hm, he)
                    }
                    heldFrames = 0
                    t.place(((mediaUs - l) / sp).toLong() - s.t0Us, OutputTrack.stretch(samples, channels, sp), mediaUs, endUs)
                }
            }
            frames += count
            replaceOutputBuffer(bytes).put(inputBuffer).flip()
        }

        private fun trackFor(s: Session): OutputTrack {
            track?.takeIf { it.rate == rate && it.channels == channels }?.let { return it }
            val name = if (track == null) label else "${label}_${System.currentTimeMillis() % 100_000}"
            val t = OutputTrack(File(s.dir, "$name.wav"), rate, channels)
            synchronized(s.tracks) { s.tracks += name to t }
            cmds = File(s.dir, "$name.cmd").bufferedWriter()
            lastVolume = Float.NaN
            track = t
            return t
        }
    }
}
