package com.prism.music.data.lastfm

import com.prism.music.R
import com.prism.music.tr
import android.content.Context
import com.prism.music.BuildConfig
import com.prism.music.data.model.Song
import com.prism.music.playback.AudioDiagnostics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.security.MessageDigest

/**
 * Last.fm scrobbling (1.7.8, #133): off until the listener connects their own Last.fm account, through Last.fm's own
 * page in the browser (Prism never sees the password; it gets a session for this app back). A song counts once
 * it's been heard for half its length or 4 minutes (Last.fm's rule; songs shorter than 30 s never), "Now playing"
 * is sent as each starts, and scrobbles wait on the phone while offline. Podcast episodes and live streams aren't
 * scrobbled. It's the listener's own account, connected by them, so this isn't telemetry. The API key and secret
 * are Prism's (local.properties: lastfm.apiKey, lastfm.secret); a build without them doesn't offer it.
 */
class LastFm(
    private val context: Context,
    private val http: OkHttpClient,
    private val scope: CoroutineScope,
    private val apiKey: String = KEY,
    private val apiSecret: String = SECRET,
) {
    /** The listener's choices (Settings → Recommendations & Replay → Last.fm). */
    data class Options(
        val scrobble: Boolean = true,
        /** Only a song's first artist (#160: "A, B & C" is three artists to Last.fm, and none of them matched). */
        val firstArtistOnly: Boolean = false,
        val loveOnLike: Boolean = false,
    )

    @Serializable
    private data class Scrobble(val artist: String, val track: String, val album: String? = null, val timestamp: Long, val duration: Int = 0)

    @Serializable
    private data class Love(val artist: String, val track: String, val love: Boolean)

    val available: Boolean get() = apiKey.isNotBlank() && apiSecret.isNotBlank()

    private val prefs = context.getSharedPreferences("lastfm", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    private val _user = MutableStateFlow(prefs.getString("user", null)?.takeIf { prefs.getString("session", null) != null })
    /** The connected Last.fm account's name, or null. */
    val user: StateFlow<String?> = _user

    private val _options = MutableStateFlow(
        Options(prefs.getBoolean("scrobble", true), prefs.getBoolean("first_artist", false), prefs.getBoolean("love", false)),
    )
    val options: StateFlow<Options> = _options

    private val _waiting = MutableStateFlow(queue().size)
    /** Scrobbles not sent yet (offline, or Last.fm busy). */
    val waiting: StateFlow<Int> = _waiting

    // Error 33 is remembered for a week, then love is tried again once (the listener may have taken Pro since).
    private val _loveUnavailable = MutableStateFlow(
        (System.currentTimeMillis() - prefs.getLong(PREF_LOVE_UNAVAILABLE_AT, 0L)) in 0 until LOVE_RETRY_MS && prefs.contains(PREF_LOVE_UNAVAILABLE_AT),
    )
    /** True once Last.fm refused track.love/unlove with error 33 (Pro subscription required). */
    val loveUnavailable: StateFlow<Boolean> = _loveUnavailable

    // Error 33 on user.getRecentTracks is tied to the API key owner: remembered for this key so taps don't hammer Last.fm.
    private val _historyUnavailable = MutableStateFlow(
        apiKey.isNotBlank() && prefs.getString(PREF_HISTORY_PRO_KEY, null) == keyHash(apiKey) &&
            (System.currentTimeMillis() - prefs.getLong(PREF_HISTORY_PRO_AT, 0L)) in 0 until PRO_RETRY_MS,
    )
    /** True once Last.fm refused user.getRecentTracks with error 33 (Pro subscription required). */
    val historyUnavailable: StateFlow<Boolean> = _historyUnavailable

    fun setOptions(o: Options) {
        val turningLoveOn = o.loveOnLike && !_options.value.loveOnLike
        _options.value = o
        prefs.edit().putBoolean("scrobble", o.scrobble).putBoolean("first_artist", o.firstArtistOnly).putBoolean("love", o.loveOnLike).apply {
            if (turningLoveOn) remove(PREF_LOVE_UNAVAILABLE_AT)
        }.apply()
        if (turningLoveOn) _loveUnavailable.value = false
    }

    private val active: Boolean get() = available && _user.value != null && _options.value.scrobble

    // ---- Signing in

    /** Last.fm's page that asks the listener to let Prism scrobble; it comes back to prism://lastfm?token=… */
    fun authUrl(): String = "https://www.last.fm/api/auth/?api_key=$apiKey&cb=" + java.net.URLEncoder.encode("prism://lastfm", "UTF-8")

    /** Swaps the token Last.fm sent back for a session. False when Last.fm refused it. */
    suspend fun finishSignIn(token: String): Boolean = runCatching {
        val res = call(mapOf("method" to "auth.getSession", "token" to token))
        val session = res["session"]?.jsonObject ?: return false
        val key = session["key"]?.jsonPrimitive?.contentOrNull ?: return false
        val name = session["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
        synchronized(queueLock) {
            val who = prefs.getString("user", null)
            prefs.edit().putString("session", key).putString("user", name).apply()
            if (who != null && !who.equals(name, ignoreCase = true)) dropWaiting()
            _user.value = name
        }
        scope.launch { flush() }
        true
    }.getOrElse { AudioDiagnostics.log("lastfm", "sign-in failed: $it"); false }

    /** Which Last.fm app this Prism's keys belong to (a short hash): a session key only works with the app it was made for. */
    val appTag: String? get() = if (available) keyHash(apiKey) else null

    /** The session key, for the listener's own paired computer on their word (I378); null when not connected. Never logged. */
    fun sessionKey(): String? = if (_user.value == null) null else prefs.getString("session", null)

    /**
     * Connects as [name] with a session key the listener's phone handed over ([sessionKey] there). Someone else's waiting
     * scrobbles go: they would count for [name]. False, with everything as it was, when it can't be one or couldn't be kept.
     */
    fun adopt(name: String, key: String): Boolean {
        if (!available || name.isBlank() || name.length > 100 || key.length !in 8..200 || key.any { it.isWhitespace() || it.isISOControl() }) return false
        synchronized(queueLock) {
            val before = prefs.getString("session", null)
            val who = prefs.getString("user", null)
            val other = who != null && !who.equals(name, ignoreCase = true)
            if (!prefs.edit().putString("session", key).putString("user", name).commit()) {
                prefs.edit().putString("session", before).putString("user", who).apply()
                return false
            }
            if (other) dropWaiting()
            _user.value = name
        }
        scope.launch { flush() }
        return true
    }

    fun signOut() = synchronized(queueLock) {
        prefs.edit().remove("session").remove("user").remove("queue").remove("loves").remove(PREF_LOVE_UNAVAILABLE_AT).apply()
        _user.value = null
        _waiting.value = 0
        _loveUnavailable.value = false
    }

    /**
     * Last.fm ended the session: only that goes. The name and what's waiting stay for when the same account connects
     * again; another one signing in empties them.
     */
    private fun sessionEnded() = synchronized(queueLock) {
        prefs.edit().remove("session").remove(PREF_LOVE_UNAVAILABLE_AT).apply()
        _user.value = null
        _loveUnavailable.value = false
    }

    /** What waited for one account never counts for another. */
    private fun dropWaiting() {
        playing = null
        prefs.edit().remove("loves").apply()
        saveQueue(emptyList())
    }

    // ---- Scrobbling

    /** The play being heard now, and how much of it has been. */
    private class Play(val song: Song, val startedAt: Long) { var heardMs = 0L; var done = false }
    @Volatile private var playing: Play? = null

    /** A song started (the player's queue moved on to it). */
    fun started(song: Song) {
        if (!active || song.isEpisode || song.isLive) { playing = null; return }
        playing = Play(song, System.currentTimeMillis() / 1000)
        scope.launch { runCatching { nowPlaying(song) } }
    }

    /** [ms] more of [song] was heard; once that's enough, it's scrobbled (once per play). */
    fun heard(song: Song, ms: Long) {
        val p = playing ?: return
        if (p.done || p.song.id != song.id || !active) return
        p.heardMs += ms
        val sec = song.durationSec
        if (sec in 1 until MIN_SONG_SEC) return
        val needMs = if (sec > 0) minOf(sec * 500L, MAX_NEEDED_MS) else MAX_NEEDED_MS
        if (p.heardMs < needMs) return
        p.done = true
        val scrobble = Scrobble(artistOf(song), song.title, song.album?.title, p.startedAt, sec.coerceAtLeast(0))
        // The queue is JSON of up to 2,000 plays: not read and written on the player's thread.
        scope.launch(Dispatchers.IO) { enqueue(scrobble); flush() }
    }

    /** The song was liked or unliked here: loved or unloved on Last.fm too, when that's on. */
    fun liked(song: Song, liked: Boolean) {
        if (_loveUnavailable.value && (System.currentTimeMillis() - prefs.getLong(PREF_LOVE_UNAVAILABLE_AT, 0L)) !in 0 until LOVE_RETRY_MS) _loveUnavailable.value = false
        if (!available || _user.value == null || !_options.value.loveOnLike || _loveUnavailable.value || song.isEpisode) return
        scope.launch {
            val love = Love(artistOf(song), song.title, liked)
            sending.withLock {
                // The newest word on a song replaces one still waiting.
                dropLove(love)
                if (!sendLove(love)) synchronized(queueLock) { if (prefs.contains("user")) saveLoves((loves() + love).takeLast(MAX_LOVES)) }
            }
        }
    }

    /** True when [l] is done with: sent, or turned down for good. */
    private suspend fun sendLove(l: Love): Boolean {
        val failure = runCatching { call(mapOf("method" to if (l.love) "track.love" else "track.unlove", "artist" to l.artist, "track" to l.track), signed = true) }
            .exceptionOrNull() ?: return true
        if (failure is LastFmError && failure.code == ERROR_PRO_REQUIRED) {
            if (!_loveUnavailable.value) {
                _loveUnavailable.value = true
                prefs.edit().putLong(PREF_LOVE_UNAVAILABLE_AT, System.currentTimeMillis()).apply()
                AudioDiagnostics.log("lastfm", "love unavailable (error 33, Pro required): $failure")
            }
        } else {
            AudioDiagnostics.log("lastfm", "love failed: $failure")
        }
        return forGood(failure)
    }

    private fun loves(): List<Love> = runCatching {
        json.decodeFromString(ListSerializer(Love.serializer()), prefs.getString("loves", null) ?: "[]")
    }.getOrDefault(emptyList())

    private fun saveLoves(l: List<Love>) { prefs.edit().putString("loves", json.encodeToString(ListSerializer(Love.serializer()), l)).apply() }

    private fun dropLove(l: Love) = synchronized(queueLock) {
        val all = loves()
        val rest = all.filterNot { it.artist == l.artist && it.track == l.track }
        if (rest.size != all.size) saveLoves(rest)
    }

    /** Refused for what it is, not for the moment: trying again would get the same answer. */
    private fun forGood(e: Throwable) = e is LastFmError && e.code !in TRY_AGAIN && e.code != ERROR_INVALID_SESSION

    private fun artistOf(song: Song): String =
        if (_options.value.firstArtistOnly) song.artists.firstOrNull()?.name ?: song.artistText else song.artistText

    private suspend fun nowPlaying(song: Song) {
        call(
            buildMap {
                put("method", "track.updateNowPlaying"); put("artist", artistOf(song)); put("track", song.title)
                song.album?.title?.let { put("album", it) }
                if (song.durationSec > 0) put("duration", song.durationSec.toString())
            },
            signed = true,
        )
    }

    private val queueLock = Any()

    private fun queue(): List<Scrobble> = runCatching {
        json.decodeFromString(ListSerializer(Scrobble.serializer()), prefs.getString("queue", null) ?: "[]")
    }.getOrDefault(emptyList())

    private fun saveQueue(q: List<Scrobble>) {
        prefs.edit().putString("queue", json.encodeToString(ListSerializer(Scrobble.serializer()), q)).apply()
        _waiting.value = q.size
    }

    // Nothing is added once the listener has disconnected.
    private fun enqueue(s: Scrobble) = synchronized(queueLock) { if (prefs.contains("user")) saveQueue((queue() + s).takeLast(MAX_QUEUE)) }

    private val sending = Mutex()

    /** Sends what's waiting (scrobbles, then loves), 50 at a time (Last.fm's most per request); what fails stays for next time. */
    suspend fun flush() = sending.withLock {
        if (!available || _user.value == null) return@withLock
        while (true) {
            val batch = synchronized(queueLock) { queue() }.take(BATCH)
            if (batch.isEmpty()) break
            val params = HashMap<String, String>().apply {
                put("method", "track.scrobble")
                batch.forEachIndexed { i, s ->
                    put("artist[$i]", s.artist); put("track[$i]", s.track); put("timestamp[$i]", s.timestamp.toString())
                    s.album?.let { put("album[$i]", it) }
                    if (s.duration > 0) put("duration[$i]", s.duration.toString())
                }
            }
            val failure = runCatching { call(params, signed = true) }.exceptionOrNull()
            if (failure != null) {
                // Offline, or Last.fm busy for a while: kept for later. Turned down for good (its data, not the moment):
                // dropped, or it would hold up every scrobble after it.
                val refused = forGood(failure)
                AudioDiagnostics.log("lastfm", if (refused) "${batch.size} scrobbles refused, dropped: $failure" else "scrobbles kept for later: $failure")
                if (!refused) return@withLock
            }
            synchronized(queueLock) { saveQueue(queue().drop(batch.size)) }
        }
        for (love in synchronized(queueLock) { loves() }) {
            if (!_options.value.loveOnLike || _loveUnavailable.value || !sendLove(love)) return@withLock
            dropLove(love)
        }
    }

    // ---- Bring your history (1.8.1)

    /**
     * One page of the connected account's scrobbles, newest first ([com.prism.music.data.imports.LastFmHistory]), as
     * Last.fm's JSON. Public data of the account, asked with Prism's key: nothing is signed or sent but the user's name.
     */
    suspend fun recentTracksPage(page: Int, perPage: Int = 200, from: Long? = null): String = withContext(Dispatchers.IO) {
        val name = _user.value ?: throw IOException("Last.fm isn't connected")
        // Asked again after [PRO_RETRY_MS] (as love), in case Prism's key gets Pro or Last.fm opens the call again.
        if (_historyUnavailable.value && (System.currentTimeMillis() - prefs.getLong(PREF_HISTORY_PRO_AT, 0L)) !in 0 until PRO_RETRY_MS) _historyUnavailable.value = false
        if (_historyUnavailable.value) throw LastFmError(ERROR_PRO_REQUIRED, PRO_REQUIRED_MESSAGE)
        val url = recentTracksUrl(name, page, perPage, from, apiKey)
        val req = Request.Builder().url(url).header("User-Agent", "Prism/${BuildConfig.VERSION_NAME}").build()
        http.newCall(req).execute().use { r ->
            val body = r.body.string()
            // Last.fm sends its own error JSON with HTTP 200 or 4xx/5xx (e.g. error 17 hidden history, error 33 Pro required).
            parseError(body)?.let { (code, msg) ->
                if (code == ERROR_PRO_REQUIRED) markHistoryUnavailable()
                throw LastFmError(code, msg)
            }
            if (!r.isSuccessful) throw IOException(tr(R.string.last_fm_answered_http, r.code))
            body
        }
    }

    private fun markHistoryUnavailable() {
        if (_historyUnavailable.value) return
        _historyUnavailable.value = true
        if (apiKey.isNotBlank()) prefs.edit().putString(PREF_HISTORY_PRO_KEY, keyHash(apiKey)).putLong(PREF_HISTORY_PRO_AT, System.currentTimeMillis()).apply()
        AudioDiagnostics.log("lastfm", "recent tracks unavailable (error 33, Pro required)")
    }

    // ---- The API

    class LastFmError(val code: Int, val apiMessage: String) : IOException(tr(R.string.last_fm, apiMessage, code))

    /** One request to Last.fm's API (POST, JSON answer). Signed calls carry the session and the signature. */
    private suspend fun call(params: Map<String, String>, signed: Boolean = true): JsonObject = withContext(Dispatchers.IO) {
        val all = HashMap(params).apply {
            put("api_key", apiKey)
            if (signed && params["method"] != "auth.getSession") prefs.getString("session", null)?.let { put("sk", it) }
        }
        val form = FormBody.Builder().apply {
            all.forEach { (k, v) -> add(k, v) }
            add("api_sig", signature(all, apiSecret))
            add("format", "json")
        }.build()
        val req = Request.Builder().url(API).post(form).header("User-Agent", "Prism/${BuildConfig.VERSION_NAME}").build()
        http.newCall(req).execute().use { r ->
            val raw = r.body.string()
            parseError(raw)?.let { (code, msg) ->
                // The listener took Prism's access back on Last.fm: signed out here too.
                if (code == ERROR_INVALID_SESSION) sessionEnded()
                throw LastFmError(code, msg)
            }
            if (!r.isSuccessful) throw IOException(tr(R.string.last_fm_answered_http, r.code))
            runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: throw IOException(tr(R.string.last_fm_answered_http, r.code))
        }
    }

    companion object {
        private val KEY get() = BuildConfig.LASTFM_API_KEY
        private val SECRET get() = BuildConfig.LASTFM_SECRET
        private const val API = "https://ws.audioscrobbler.com/2.0/"
        private const val BATCH = 50
        private const val MAX_QUEUE = 2_000
        private const val MAX_LOVES = 200
        private const val MIN_SONG_SEC = 30
        private const val MAX_NEEDED_MS = 4 * 60_000L
        private const val ERROR_INVALID_SESSION = 9
        const val ERROR_PRO_REQUIRED = 33
        private const val PREF_LOVE_UNAVAILABLE_AT = "love_unavailable_at"
        private const val PREF_HISTORY_PRO_KEY = "history_pro_key"
        private const val PREF_HISTORY_PRO_AT = "history_pro_at"
        private const val PRO_REQUIRED_MESSAGE = "Pro Required"
        private const val LOVE_RETRY_MS = 7L * 24 * 60 * 60_000
        /** How long a Pro-only read (error 33) is left alone before Prism asks again. */
        const val PRO_RETRY_MS = LOVE_RETRY_MS

        /** Short non-reversible fingerprint of an API key, used to scope persisted Pro-required flags without storing the key. */
        internal fun keyHash(key: String): String =
            MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }.take(16)

        private val errJson = Json { ignoreUnknownKeys = true }

        /** Parses Last.fm's `{"error": code, "message": "..."}` JSON, or null when [body] isn't one. */
        internal fun parseError(body: String): Pair<Int, String>? {
            val obj = runCatching { errJson.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
            val code = (obj["error"] as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull ?: return null
            return code to ((obj["message"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull ?: "error")
        }

        /** `user.getRecentTracks` for [user]: one page, and with [from] (seconds) only the scrobbles since then. */
        fun recentTracksUrl(user: String, page: Int, perPage: Int, from: Long?, key: String): okhttp3.HttpUrl =
            okhttp3.HttpUrl.Builder().scheme("https").host("ws.audioscrobbler.com").addPathSegments("2.0/")
                .addQueryParameter("method", "user.getrecenttracks").addQueryParameter("user", user)
                .addQueryParameter("limit", perPage.toString()).addQueryParameter("page", page.toString())
                .apply { if (from != null) addQueryParameter("from", from.toString()) }
                .addQueryParameter("api_key", key).addQueryParameter("format", "json").build()

        /**
         * Last.fm's errors that pass or aren't the scrobbles' fault, so they're kept: operation failed (8), service offline
         * (11), temporarily unavailable (16), rate limit (29), and Prism's own key refused (10, 13, 26).
         */
        private val TRY_AGAIN = setOf(8, 10, 11, 13, 16, 26, 29)

        /** Last.fm's api_sig: every parameter (not format or callback) sorted by name, name and value joined, the secret after, MD5. */
        internal fun signature(params: Map<String, String>, secret: String): String {
            val text = params.filterKeys { it != "format" && it != "callback" }.toSortedMap().entries.joinToString("") { it.key + it.value } + secret
            return MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        }
    }
}
