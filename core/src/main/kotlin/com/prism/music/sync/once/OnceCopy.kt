package com.prism.music.sync.once

import com.prism.music.sync.SyncRunner
import com.prism.music.sync.SyncTransport
import com.prism.music.sync.control.SyncPairings
import com.prism.music.sync.control.SyncPeer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/*
 * What a phone hands its paired computer once, on the listener's yes (I378): its Last.fm connection, that it uses Spotify
 * (never a token, cookie or session: the computer opens its own sign-in), and the settings sync keeps on each device.
 *
 * It rides the sync link as it is (sealed with the pairing's key, after the session's account check), as a request of
 * its own beside the runner's: never part of a sync, nothing of it is kept in the sync store. Messages are JSON that
 * starts with `{"once":`. A Prism from before this (1.9.0) reads one as a request it doesn't know and answers "bad
 * request": the phone then offers nothing there ([OnceSender.can]), and sync goes on as it was.
 */

/** The phone's Last.fm connection: who, and the session key. [app]: which Last.fm app the key is for (a short hash). */
@Serializable
class OnceLastFm(
    val user: String,
    val key: String,
    val app: String,
    /** Whose connection on the computer the listener agreed to replace; null when the phone was told there is none. */
    val over: String? = null,
) {
    /** Without the key: this may end up in a log. */
    override fun toString(): String = "OnceLastFm(key hidden)"

    fun replacing(there: String?) = OnceLastFm(user, key, app, there)
}

/** The phone uses Spotify: through the listener's own developer app ([clientId], public by design), or (null) signed in on Spotify's page. */
@Serializable
class OnceSpotify(val clientId: String? = null) {
    override fun toString(): String = "OnceSpotify(${if (clientId == null) "signed in" else "own app"})"
}

@Serializable
internal class OnceAsk(
    val once: String,
    val lastFm: OnceLastFm? = null,
    val spotify: OnceSpotify? = null,
    /** Name → its typed value, as a backup writes it. */
    val settings: Map<String, String>? = null,
)

/** What a computer can take, and what it already has. */
@Serializable
data class OnceAbout(
    /** The Last.fm app the computer's Prism uses ([OnceLastFm.app]); null when it has none. */
    val lastFmApp: String? = null,
    /** Who is connected to Last.fm there, or null. */
    val lastFmUser: String? = null,
    /** Spotify can be connected there with the listener's own developer app. */
    val spotifyApp: Boolean = false,
    /** "Sign in to Spotify" works there. */
    val spotifyWeb: Boolean = false,
    /** Connected to Spotify there already: the account's name (maybe empty); null when not. */
    val spotifyUser: String? = null,
    val settings: Boolean = false,
)

/** How one part went: taken, not taken because the computer has its own now, or not possible there. */
@Serializable
enum class OnceResult { DONE, TAKEN, NO }

@Serializable
internal class OnceAnswer(
    val once: String? = null,
    val about: OnceAbout? = null,
    val lastFm: OnceResult? = null,
    val spotify: OnceResult? = null,
    /** How many settings were put in place. */
    val settings: Int? = null,
    val error: String? = null,
)

internal object OnceWire {
    const val CAN = "can"
    const val SEND = "send"
    /** The most a message may be, in bytes: a full one is a few KB. A bigger one isn't read at all. */
    const val MAX = 64 * 1024
    private val json = Json { ignoreUnknownKeys = true }
    private val START = "{\"once\":".toByteArray()

    /** Whether [bytes] is one of these messages (the runner's own never start so). */
    fun isOnce(bytes: ByteArray): Boolean = bytes.size > START.size && START.indices.all { bytes[it] == START[it] }

    fun encode(a: OnceAsk): ByteArray = json.encodeToString(OnceAsk.serializer(), a).toByteArray()
    fun encode(a: OnceAnswer): ByteArray = json.encodeToString(OnceAnswer.serializer(), a).toByteArray()
    fun ask(bytes: ByteArray): OnceAsk? = runCatching { json.decodeFromString(OnceAsk.serializer(), bytes.decodeToString()) }.getOrNull()
    fun answer(bytes: ByteArray): OnceAnswer? = runCatching { json.decodeFromString(OnceAnswer.serializer(), bytes.decodeToString()) }.getOrNull()
}

/** The computer's own stores, as [OnceAnswerer] uses them. */
interface OnceTaker {
    fun about(): OnceAbout
    /** Keeps the Last.fm connection, unless someone else than [OnceLastFm.over] is connected here. */
    suspend fun lastFm(from: SyncPeer, sent: OnceLastFm): OnceResult
    /** Offers this computer's own Spotify sign-in; nothing is connected by it. */
    suspend fun spotify(from: SyncPeer, sent: OnceSpotify): OnceResult
    /** Puts the settings it knows in place; how many. */
    suspend fun settings(from: SyncPeer, sent: Map<String, String>): Int
}

/** The computer's side: answers [OnceSender], and leaves every other request to the sync runner. */
class OnceAnswerer(private val pairings: SyncPairings, private val taker: OnceTaker) {
    private val one = Mutex()

    /** The answer to [bytes] from [from], or null when it isn't one of these messages. */
    suspend fun answer(from: SyncPeer, bytes: ByteArray): ByteArray? {
        if (!OnceWire.isOnce(bytes)) return null
        if (pairings.keyFor(from.id) == null) return OnceWire.encode(OnceAnswer(error = SyncRunner.ERR_NOT_PAIRED))
        if (bytes.size > OnceWire.MAX) return OnceWire.encode(OnceAnswer(error = SyncRunner.ERR_BAD))
        val ask = OnceWire.ask(bytes)
        return OnceWire.encode(
            when (ask?.once) {
                OnceWire.CAN -> OnceAnswer(once = "ok", about = taker.about())
                OnceWire.SEND -> one.withLock {
                    OnceAnswer(
                        once = "ok",
                        lastFm = ask.lastFm?.let { part(OnceResult.NO) { taker.lastFm(from, it) } },
                        spotify = ask.spotify?.let { part(OnceResult.NO) { taker.spotify(from, it) } },
                        settings = ask.settings?.let { part(0) { taker.settings(from, it) } },
                    )
                }
                else -> OnceAnswer(error = SyncRunner.ERR_BAD)
            },
        )
    }

    /** One part failing (a file that can't be written) never takes the others with it. */
    private suspend fun <T> part(failed: T, block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        failed
    }
}

/** The phone's side, over the sync link's [transport]. */
class OnceSender(
    private val pairings: SyncPairings,
    private val transport: () -> SyncTransport?,
    private val timeoutMs: Long = 45_000,
) {
    sealed interface Can {
        data class Yes(val about: OnceAbout) : Can
        /** Its Prism is from before this. */
        data object Old : Can
        /** Not reached now, or not a sync pairing (any more). */
        data object Unreached : Can
    }

    /** [problem]: nothing went ([Can.Old] or [Can.Unreached]). */
    data class Sent(val lastFm: OnceResult? = null, val spotify: OnceResult? = null, val settings: Int? = null, val problem: Can? = null)

    /** What [peer] can take. Asks only; nothing of the listener's goes. [now]: the listener is waiting (an earlier wait ends). */
    suspend fun can(peer: SyncPeer, now: Boolean = false): Can {
        if (pairings.keyFor(peer.id) == null) return Can.Unreached
        if (now) transport()?.retryNow(peer)
        val a = exchange(peer, OnceAsk(OnceWire.CAN)) ?: return Can.Unreached
        return when {
            a.once != null && a.about != null -> Can.Yes(a.about)
            a.error == SyncRunner.ERR_BAD -> Can.Old
            else -> Can.Unreached
        }
    }

    /**
     * Sends [peer] what the listener said yes to, after asking it again whether it can take it: a Prism that can't, or a
     * device that isn't paired, never gets any of it.
     */
    suspend fun send(peer: SyncPeer, lastFm: OnceLastFm?, spotify: OnceSpotify?, settings: Map<String, String>?): Sent {
        val key = pairings.keyFor(peer.id) ?: return Sent(problem = Can.Unreached)
        when (val c = can(peer, now = true)) {
            is Can.Yes -> Unit
            else -> return Sent(problem = c)
        }
        // Forgotten, suspended or paired anew while it was asked: the yes was for the pairing as it stood.
        if (pairings.keyFor(peer.id) != key) return Sent(problem = Can.Unreached)
        val a = exchange(peer, OnceAsk(OnceWire.SEND, lastFm, spotify, settings))?.takeIf { it.once != null } ?: return Sent(problem = Can.Unreached)
        return Sent(
            lastFm = lastFm?.let { a.lastFm ?: OnceResult.NO },
            spotify = spotify?.let { a.spotify ?: OnceResult.NO },
            settings = settings?.let { a.settings ?: 0 },
        )
    }

    private suspend fun exchange(peer: SyncPeer, ask: OnceAsk): OnceAnswer? {
        val t = transport() ?: return null
        return try {
            withTimeoutOrNull(timeoutMs) { t.exchange(peer, OnceWire.encode(ask)) }?.let(OnceWire::answer)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }
}
