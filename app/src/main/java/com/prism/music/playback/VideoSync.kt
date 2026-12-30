package com.prism.music.playback

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import com.prism.music.data.stream.StreamResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * Works out how far a music video's audio is shifted from the album version
 * (intros, skits, edits), so lyrics timed to the song line up with the video.
 *
 * It fetches the opening minutes of both (smallest audio stream), decodes them,
 * turns each into a 100 Hz fingerprint of energy rises in 16 frequency bands
 * (drum hits, bass notes and syllables land in different bands), and finds the
 * shift where the two fingerprints agree best.
 */
class VideoSync(
    private val context: Context,
    private val http: OkHttpClient,
    private val streams: StreamResolver,
    private val scope: CoroutineScope,
) {
    private val prefs = context.getSharedPreferences("video_sync", Context.MODE_PRIVATE)
    private val failed = ConcurrentHashMap.newKeySet<String>()
    private val inFlight = ConcurrentHashMap<String, Measuring>()

    /**
     * A measure's file is its own ([fingerprintOf]); one left by a measure the app was closed during goes at the start.
     * Every measure waits for this ([measuring]), so it never takes a new one's file.
     */
    private val cleaned = scope.launch(Dispatchers.IO) {
        runCatching { context.cacheDir.listFiles { f -> f.name.startsWith("sync_") && f.name.endsWith(".part") }?.forEach { it.delete() } }
    }

    /**
     * A measure under way, and the callers waiting on it, each with what it says about going on ([lagMs]'s
     * `whileWanted`). It stops once none of them wants it any more: a caller that went away (cancelled, or done) is no
     * longer asked. Once it has stopped, nobody joins it: a caller then starts a new one ([lagMs]).
     */
    private class Measuring {
        private val callers = ArrayList<Caller>()
        private var gaveUp = false
        /** Set as it's made, inside [inFlight]'s compute, so no caller sees it unset. */
        lateinit var result: Deferred<Long?>
        /** [c] waits on this measure; false when it has stopped (then [c] needs a new one). */
        @Synchronized fun join(c: Caller): Boolean { if (gaveUp) return false; callers += c; return true }
        @Synchronized fun leave(c: Caller) { callers.remove(c) }
        /** Whether to go on; once not, for good. */
        @Synchronized fun stillWanted(): Boolean { if (!gaveUp && callers.none { it.wanted() }) gaveUp = true; return !gaveUp }
    }

    /** One caller of [lagMs] (its own object: two callers passing the same function are two callers). */
    private class Caller(val wanted: () -> Boolean)

    /** A measure stopped because nobody wanted it any more ([Measuring]): not remembered, asked again another time. */
    private class NoLongerWanted : java.io.IOException("no longer wanted")
    /** Duration of one fingerprint frame (hop / sample rate), ~10 ms. */
    @Volatile private var frameMs = 10.0

    private fun key(songId: String, videoId: String) = "$songId|$videoId"

    /** The listener watched a music video just now. */
    fun noteWatched() = prefs.edit().putLong(WATCHED_AT, System.currentTimeMillis()).apply()

    /**
     * Whether the listener watches music videos, so songs are measured against theirs ahead of time. For someone who
     * doesn't, a measure for every song on Wi-Fi was minutes of audio fetched and decoded for a button never tapped
     * (A16: about as much work as the song's own scan). The first tap measures it then, for the lyrics; the measure takes
     * longer than the seconds in which [PlaybackService] will still move the video (#203), so that video starts at the
     * song's own time. Songs after it are measured ahead again.
     */
    fun watchesVideos(): Boolean = watchesLately(prefs.getLong(WATCHED_AT, 0L), System.currentTimeMillis())

    /** Forgets any result for this pair so the next request measures again. */
    fun forget(songId: String, videoId: String) {
        failed -= key(songId, videoId)
        prefs.edit().remove(key(songId, videoId)).remove("x:" + key(songId, videoId)).apply()
    }

    /** Video time minus song time, in ms, if already measured. */
    fun cached(songId: String, videoId: String): Long? =
        if (songId == videoId) 0L else prefs.getLong(key(songId, videoId), Long.MIN_VALUE).takeIf { it != Long.MIN_VALUE }

    /**
     * Measures (or recalls) the lag; null when the two can't be matched confidently.
     * One measurement per pair runs at a time, in [scope], so a caller giving up early doesn't cancel it.
     * [whileWanted]: a measure made ahead of time goes on only while this holds (#845: while someone can see the player);
     * once it doesn't for any caller waiting on it, nothing more is fetched and null comes back, not remembered.
     */
    suspend fun lagMs(songId: String, videoId: String, whileWanted: () -> Boolean = { true }): Long? {
        cached(songId, videoId)?.let { return it }
        val k = key(songId, videoId)
        if (k in failed) return null
        // A pair that didn't line up is left alone for a week, not measured again on every launch.
        if (System.currentTimeMillis() - prefs.getLong("x:$k", 0L) < UNMATCHED_RETRY_MS) { failed += k; return null }
        val me = Caller(whileWanted)
        // Joined at once, or a new one made in its place when it has stopped: never handed a stopped one's null.
        val m = inFlight.compute(k) { _, old ->
            old?.takeIf { it.join(me) } ?: Measuring().also { it.join(me); it.result = measuring(k, songId, videoId, it) }
        }!!
        m.result.start()
        try {
            return m.result.await()
        } finally {
            m.leave(me)
        }
    }

    /** Whether the pair has an answer kept: its lag, or "these don't line up" (asked again in a week). */
    fun settled(songId: String, videoId: String): Boolean = cached(songId, videoId) != null || key(songId, videoId) in failed

    /** [m]'s measure, started by [lagMs] once it's in [inFlight]. */
    private fun measuring(k: String, songId: String, videoId: String, m: Measuring): Deferred<Long?> =
        scope.async(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val started = System.nanoTime()
            AudioDiagnostics.log("background", "video sync of $songId → $videoId started")
            try {
                cleaned.join()
                val lag = measure(songId, videoId, m::stillWanted)
                // Only a real "these don't line up" is remembered; network errors can be retried.
                if (lag == null) { failed += k; prefs.edit().putLong("x:$k", System.currentTimeMillis()).apply() }
                else prefs.edit().putLong(k, lag).apply()
                lag
            } catch (e: CancellationException) {
                throw e
            } catch (e: NoLongerWanted) {
                AudioDiagnostics.log("background", "video sync of $songId → $videoId stopped: nobody can see the player")
                null
            } catch (e: Exception) {
                Log.w(TAG, "sync $k failed", e)
                null
            } finally {
                AudioDiagnostics.log("background", "video sync of $songId ended after ${(System.nanoTime() - started) / 1_000_000} ms")
                inFlight.remove(k, m)
            }
        }

    private suspend fun measure(songId: String, videoId: String, wanted: () -> Boolean = { true }): Long? = coroutineScope {
        val (songSec, videoSec) = withContext(analysis) {
            runCatching { streams.analysisAudio(songId).durationSec }.getOrDefault(0) to runCatching { streams.analysisAudio(videoId, video = true).durationSec }.getOrDefault(0)
        }
        val seconds = videoSeconds(songSec, videoSec)
        val song = async(analysis) { fingerprintOf(songId, SONG_SECONDS, wanted = wanted) }
        val video = async(analysis) { fingerprintOf(videoId, seconds, video = true, wanted = wanted) }
        val s = song.await() ?: return@coroutineScope null
        val v = video.await() ?: return@coroutineScope null
        ensureActive()
        if (!wanted()) throw NoLongerWanted()
        val lag = withContext(analysis) { align(s, v, frameMs) }
        val kept = lag?.takeIf { fits(it, songSec, videoSec) }
        Log.i(TAG, "sync $songId -> $videoId: ${lag}ms${if (lag != null && kept == null) " (doesn't fit their lengths)" else ""}")
        AudioDiagnostics.log(
            "background",
            "video sync of $songId → $videoId: " + when {
                lag == null -> "no match"
                kept == null -> "${lag / 1000.0} s, more than the video's ${videoSec - songSec} s difference in length: not used"
                else -> "the video is ${lag / 1000.0} s ${if (lag >= 0) "behind" else "ahead"}"
            },
        )
        kept
    }

    /**
     * Two background-priority threads for the downloading, decoding and matching: a long video is minutes of audio,
     * and on the shared pools it competed with playback and the UI.
     */
    private val analysis = java.util.concurrent.Executors.newFixedThreadPool(2) { r ->
        Thread({ android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); r.run() }, "VideoSync")
    }.asCoroutineDispatcher()

    private fun fingerprintOf(id: String, seconds: Int, video: Boolean = false, wanted: () -> Boolean = { true }): Array<FloatArray>? {
        if (!wanted()) throw NoLongerWanted()
        MixTempo.ease()
        val a = streams.analysisAudio(id, video)
        val want = if (a.durationSec > 0) (a.contentLength * (seconds + 5) / a.durationSec * 1.15).toLong() + 96_000 else 2_500_000
        val end = if (a.contentLength > 0) minOf(a.contentLength, want) - 1 else want
        // A file of its own: a measure that is stopping can still be writing when a new one for the same pair starts.
        val file = File.createTempFile("sync_${id.filter { it.isLetterOrDigit() }}_", ".part", context.cacheDir)
        try {
            http.newCall(Request.Builder().url(a.url).header("Range", "bytes=0-$end").build()).execute().use { r ->
                // Thrown, not null: a refused download says nothing about whether the two line up.
                if (!r.isSuccessful) throw java.io.IOException("audio returned HTTP ${r.code}")
                file.outputStream().use { out ->
                    // Looked at every 64 KB: a measure no longer wanted stops fetching at once (#845).
                    val input = r.body.byteStream()
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        if (!wanted()) throw NoLongerWanted()
                    }
                }
            }
            val sound = decodePcm(file, seconds, a.durationSec, wanted) ?: return null
            frameMs = (sound.rate / 100) * 1000.0 / sound.rate
            return sound.bands
        } finally {
            file.delete()
        }
    }

    private class Sound(val bands: Array<FloatArray>, val rate: Int)

    /**
     * Streaming equivalent of [bandFeatures]: accepts mono PCM in pieces of any size without holding the whole
     * song's samples, and stores frames in fixed segments so unknown lengths never trigger doubling copies.
     */
    class BandStream(sr: Int, private val onward: () -> Unit = {}) {
        private val hop = (sr / 100).coerceAtLeast(1)
        private val edges = IntArray(BANDS + 1) { b ->
            val f = 80.0 * (5000.0 / 80.0).pow(b.toDouble() / BANDS)
            (f * WINDOW / sr).toInt().coerceIn(1, WINDOW / 2)
        }
        private val hann = FloatArray(WINDOW) { (0.5 - 0.5 * cos(2 * PI * it / (WINDOW - 1))).toFloat() }
        private val re = FloatArray(WINDOW)
        private val im = FloatArray(WINDOW)
        private val buf = FloatArray(WINDOW + max(hop, 1024))
        private var bufLen = 0
        private val chunks = Array(BANDS) { ArrayList<FloatArray>() }
        private var chunkPos = CHUNK_FRAMES
        private var frames = 0

        fun add(pcm: FloatArray, length: Int = pcm.size) {
            var src = 0
            while (src < length) {
                val take = minOf(length - src, buf.size - bufLen)
                System.arraycopy(pcm, src, buf, bufLen, take)
                bufLen += take
                src += take
                var pos = 0
                while (bufLen - pos >= WINDOW + hop) {
                    // (Every 5 s of the sound.)
                    if (frames % 500 == 0) onward()
                    for (i in 0 until WINDOW) { re[i] = buf[pos + i] * hann[i]; im[i] = 0f }
                    radix2Fft(re, im)
                    if (chunkPos == CHUNK_FRAMES) {
                        for (b in 0 until BANDS) chunks[b].add(FloatArray(CHUNK_FRAMES))
                        chunkPos = 0
                    }
                    val cIdx = chunks[0].size - 1
                    for (b in 0 until BANDS) {
                        var e = 0f
                        for (k in edges[b] until max(edges[b] + 1, edges[b + 1])) e += re[k] * re[k] + im[k] * im[k]
                        chunks[b][cIdx][chunkPos] = ln(e + 1e-6f)
                    }
                    chunkPos++
                    frames++
                    pos += hop
                }
                if (pos > 0) {
                    val rem = bufLen - pos
                    System.arraycopy(buf, pos, buf, 0, rem)
                    bufLen = rem
                }
            }
        }

        fun finish(): Array<FloatArray> = Array(BANDS) { b ->
            val dst = FloatArray(frames)
            val list = chunks[b]
            var at = 0
            for (i in list.indices) {
                val seg = list[i]
                val n = minOf(seg.size, frames - at)
                System.arraycopy(seg, 0, dst, at, n)
                at += n
            }
            list.clear()
            dst
        }

        private companion object { const val CHUNK_FRAMES = 1024 }
    }

    /**
     * The band features of the first [seconds] of audio, as mono decimated to roughly 11–12 kHz, taken as it's decoded
     * (the whole sound is never held: it was 27 MB for a 190-second video). [known]: the length the stream says it has.
     */
    /** (Decoding and matching stop as well once nobody wants it: they are minutes of work at the lowest priority.) */
    private fun decodePcm(file: File, seconds: Int, known: Long, wanted: () -> Boolean): Sound? {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            ex.setDataSource(file.path)
            val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
                ?: return null
            ex.selectTrack(track)
            val fmt = ex.getTrackFormat(track)
            val dec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!).also { codec = it }
            dec.configure(fmt, null, null, 0)
            dec.start()
            var rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var isFloat = false
            var factor = max(1, rate / 11025)
            var limit = seconds * (rate / factor) + 1
            var count = 0
            val block = FloatArray(4096)
            var filled = 0
            var bands: BandStream? = null
            fun hand() {
                val to = bands ?: BandStream(rate / factor) { if (!wanted()) throw NoLongerWanted() }.also { bands = it }
                to.add(block, filled)
                filled = 0
            }
            val mono = Downmix()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            while (count < limit) {
                if (!wanted()) throw NoLongerWanted()
                if (!inputDone) {
                    val i = dec.dequeueInputBuffer(5_000)
                    if (i >= 0) {
                        val size = runCatching { ex.readSampleData(dec.getInputBuffer(i)!!, 0) }.getOrDefault(-1)
                        if (size < 0) {
                            dec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            dec.queueInputBuffer(i, 0, size, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                MixTempo.ease()
                val o = dec.dequeueOutputBuffer(info, 5_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = dec.outputFormat
                    rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    isFloat = f.containsKey(MediaFormat.KEY_PCM_ENCODING) && f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    if (count == 0) {
                        factor = max(1, rate / 11025)
                        limit = seconds * (rate / factor) + 1
                    }
                } else if (o >= 0) {
                    val buf = dec.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder())
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    val frames = info.size / (channels * (if (isFloat) 4 else 2))
                    mono.add(buf, frames, channels, isFloat, factor) { v ->
                        if (count < limit) {
                            count++
                            block[filled++] = v
                            if (filled == block.size) hand()
                        }
                    }
                    dec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                } else if (inputDone && o == MediaCodec.INFO_TRY_AGAIN_LATER && count > 0) {
                    // A truncated file can stall the decoder at its end.
                    break
                }
            }
            val sr = rate / factor
            if (count < sr * 30) {
                // Cut short (the stream says it's longer): an error, so it isn't remembered as a pair that doesn't line up.
                if (known > 32) throw java.io.IOException("only ${count / sr} s of $known s decoded")
                return null
            }
            hand()
            return Sound(bands!!.finish(), sr)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            ex.release()
        }
    }

    companion object {
        private const val TAG = "VideoSync"
        /** Diagnostics hook (tests print it). */
        var log: (String) -> Unit = { Log.d(TAG, it) }
        /**
         * Whether a measured lag (video time minus song time) can be real for a song of [songSec] and a video of
         * [videoSec]: an intro can't be longer than what the video adds, nor a cut start longer than what it leaves out
         * (with [LENGTH_SLACK_MS] for fades and endings). GitHub #180: switching to the video jumped ~40 s ahead, a
         * match on a repeated chorus. Unknown lengths aren't held against it.
         */
        internal fun fits(lagMs: Long, songSec: Long, videoSec: Long): Boolean {
            if (songSec <= 0 || videoSec <= 0) return true
            val extra = (videoSec - songSec) * 1000
            return lagMs <= maxOf(0L, extra) + LENGTH_SLACK_MS && lagMs >= -(maxOf(0L, -extra) + LENGTH_SLACK_MS)
        }

        /** Watched a video in the last [WATCHED_LATELY_MS]. */
        internal fun watchesLately(watchedAt: Long, now: Long) = watchedAt > 0 && now - watchedAt < WATCHED_LATELY_MS
        private const val WATCHED_AT = "watched_at"
        private const val WATCHED_LATELY_MS = 14 * 86_400_000L

        private const val LENGTH_SLACK_MS = 8_000L
        const val SONG_SECONDS = 70
        const val VIDEO_SECONDS = 190
        private const val MAX_VIDEO_SECONDS = 540
        private const val UNMATCHED_RETRY_MS = 7 * 86_400_000L

        /**
         * How much of the video to listen to. 190 s finds intros up to ~2 min; a video much longer than its song
         * (Kendrick Lamar's "Alright" opens with minutes of film) can start the song later than that, so the window
         * grows by the extra length, up to 9 minutes.
         */
        fun videoSeconds(songSec: Long, videoSec: Long): Int {
            if (songSec <= 0 || videoSec <= 0) return VIDEO_SECONDS
            val extra = videoSec - songSec
            val cap = max(VIDEO_SECONDS.toLong(), minOf(videoSec + 5, MAX_VIDEO_SECONDS.toLong()))
            return (extra + SONG_SECONDS + 20).coerceIn(VIDEO_SECONDS.toLong(), cap).toInt()
        }
        private const val BANDS = 16
        /** FFT window of [bandFeatures], in samples: a frame's energy is that of the window starting at it. */
        const val WINDOW = 512

        /** Log energy in 16 log-spaced bands (80 Hz – 5 kHz), every 10 ms. Indexed [band][frame]. */
        fun bandFeatures(pcm: FloatArray, sr: Int, count: Int = pcm.size, onward: () -> Unit = {}): Array<FloatArray> =
            BandStream(sr, onward).apply { add(pcm, count) }.finish()

        /** Multi-band normalised cross-correlation of x (song excerpt) at each start offset in y. */
        private fun ncc(x: Array<FloatArray>, y: Array<FloatArray>, lagFrom: Int = 0, lagTo: Int = Int.MAX_VALUE): FloatArray {
            val l = x[0].size
            val lags = y[0].size - l + 1
            if (lags <= 0) return FloatArray(0)
            val xc = Array(x.size) { b -> val m = x[b].average().toFloat(); FloatArray(l) { x[b][it] - m } }
            val sx = sqrt(xc.sumOf { r -> r.sumOf { (it * it).toDouble() } })
            val pre = Array(y.size) { b -> DoubleArray(y[b].size + 1).also { p -> for (i in y[b].indices) p[i + 1] = p[i] + y[b][i] } }
            val pre2 = Array(y.size) { b -> DoubleArray(y[b].size + 1).also { p -> for (i in y[b].indices) p[i + 1] = p[i] + y[b][i].toDouble() * y[b][i] } }
            val out = FloatArray(lags) { Float.NEGATIVE_INFINITY }
            for (k in max(0, lagFrom) until minOf(lags, lagTo)) {
                var dot = 0.0
                var varY = 0.0
                for (b in x.indices) {
                    val xb = xc[b]; val yb = y[b]
                    var d = 0.0
                    for (i in 0 until l) d += xb[i] * yb[k + i]
                    dot += d
                    val s = pre[b][k + l] - pre[b][k]
                    varY += (pre2[b][k + l] - pre2[b][k]) - s * s / l
                }
                out[k] = if (varY <= 1e-9 || sx <= 1e-9) 0f else (dot / (sx * sqrt(varY))).toFloat()
            }
            return out
        }

        /**
         * Each band's loudness relative to its own recent average (so mastering
         * and volume differences cancel out), pooled over [pool] frames and
         * scaled to unit variance per band.
         */
        private fun contrast(bands: Array<FloatArray>, pool: Int, windowFrames: Int): Array<FloatArray> = Array(bands.size) { b ->
            val x = bands[b]
            val n = x.size / pool
            val p = FloatArray(n) { i -> var s = 0f; for (j in i * pool until i * pool + pool) s += x[j]; s / pool }
            val w = max(1, windowFrames / pool)
            val pre = DoubleArray(n + 1).also { for (i in 0 until n) it[i + 1] = it[i] + p[i] }
            val out = FloatArray(n) { i ->
                val lo = max(0, i - w / 2); val hi = minOf(n, i + w / 2 + 1)
                (p[i] - (pre[hi] - pre[lo]) / (hi - lo)).toFloat()
            }
            val sd = sqrt(out.sumOf { (it * it).toDouble() } / max(1, n)).toFloat().takeIf { it > 1e-6f } ?: 1f
            for (i in out.indices) out[i] /= sd
            out
        }

        /**
         * Lag in ms (video minus song) that best places the song's 10–55 s
         * excerpt in the video, or null when no placement clearly wins.
         */
        fun align(song: Array<FloatArray>, video: Array<FloatArray>, frameMs: Double = 10.0): Long? {
            val frames = song[0].size
            val from = minOf(1000, frames / 5)
            val to = minOf(frames, from + 4500)
            if (to - from < 1500) return null
            // Coarse search at 50 ms…
            val pool = 5
            val cs = contrast(song, pool, 150).map { it.copyOfRange(from / pool, to / pool) }.toTypedArray()
            val coarse = ncc(cs, contrast(video, pool, 150))
            if (coarse.isEmpty()) return null
            var best = coarse.indices.maxBy { coarse[it] }
            var second = Float.NEGATIVE_INFINITY
            for (i in coarse.indices) if (abs(i - best) > 20 && coarse[i] > second) second = coarse[i]
            log("align coarse best=${coarse[best]} second=$second lag=${(best * pool - from) * 10}ms")
            if (coarse[best] < MIN_SCORE || coarse[best] - second < MIN_MARGIN) return null
            // …then refine to 10 ms around the winner.
            val fs = contrast(song, 1, 150).map { it.copyOfRange(from, to) }.toTypedArray()
            val fine = ncc(fs, contrast(video, 1, 150), best * pool - 8, best * pool + 9)
            best = fine.indices.maxBy { fine[it] }
            return ((best - from) * frameMs).roundToLong()
        }

        private const val MIN_SCORE = 0.35f
        private const val MIN_MARGIN = 0.08f
    }
}
