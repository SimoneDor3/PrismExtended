package com.prism.music.playback.together

import com.prism.music.R
import com.prism.music.tr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.Socket
import kotlin.coroutines.CoroutineContext

/**
 * Following a host on Prism 1.9.0 or older (version 1): by its State messages alone, with a jump when well off, as it
 * always went. One for each connection; called in the party's steering context.
 */
interface PartyOlder {
    /** The listener paused, skipped or played something else here since the last [follow]. */
    fun strayed(): Boolean
    /** Play what [s] says, which is at [positionMs] by now. */
    fun follow(s: Msg.State, positionMs: Long, hostName: String)
}

/**
 * One time in someone's session, from knocking to leaving (phone and Windows): the connection and getting it back when it
 * drops, what the host says, and this device's player kept in step ([PartyFollowing]; [PartyOlder] with a host on Prism
 * 1.9.0). Everything that belongs to the visit lives in here and ends with it: once [leave] was called, or it has ended by
 * itself, nothing still under way (a connection being made, a message being read) changes anything any more.
 */
class PartyVisit(
    private val scope: CoroutineScope,
    private val steer: CoroutineContext,
    private val now: () -> Long,
    private val player: PartyPlayer,
    private val leads: PartyGuest.Leads,
    /** Made up anew each time Prism starts: a host takes this device back into its own place by it. */
    private val device: String,
    private val myName: () -> String,
    /** A connection to the host, or null. Blocks. */
    private val dial: (String, Int) -> Socket?,
    /** The first look for a dropped connection comes this much later, each next one that much later again. */
    private val retryMs: Long,
    listenHere: Boolean,
    private val older: () -> PartyOlder,
    private val side: Side,
) {
    /** What there is to show. */
    data class View(
        val hostName: String, val now: Msg.State?, val listenHere: Boolean, val inSync: Boolean,
        val step: PartyStep, val note: PartyNote, val people: List<Msg.Person> = emptyList(), val you: Int = 0, val older: Boolean = false,
    )

    /** The app this visit is made from. None of it is called once [leave] has returned. */
    interface Side {
        fun changed(v: View)
        /** It ended by itself: the host ended it ([byHost]), or the connection is gone for good. */
        fun over(news: String, byHost: Boolean)
        fun news(text: String)
    }

    /** For work that lasts as long as the visit. */
    val life = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    private val guard = Any()
    // Under [guard]:
    private var over = false
    private var view: View? = null
    private var listens = listenHere
    private var link: Link? = null
    private var linkJobs = Job()
    private var followJobs = Job()
    private var following: PartyFollowing? = null
    private var old: Old? = null
    /** Telling the host goodbye and closing, once [leave] was called. */
    private var leaving: Thread? = null

    /** Version 1's way, over one connection. */
    private inner class Old {
        val clock = ClockSync()
        /** [steer] only. */
        var way = older()
    }

    /** What the listener says goes out in the order said. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val saying = Dispatchers.IO.limitedParallelism(1)
    @Volatile private var dialing: Socket? = null
    private lateinit var target: Triple<String, Int, String>

    private val ended: Boolean get() = synchronized(guard) { over }
    private fun update(change: (View) -> View) = synchronized(guard) {
        val v = view
        if (!over && v != null) change(v).let { if (it != v) { view = it; side.changed(it) } }
    }

    // ------------------------------------------------------------ Coming in

    /** Joins the session at [host]:[port] with its [code]. Returns why not; null once in, or when left meanwhile. Blocks. */
    fun enter(host: String, port: Int, code: String, label: String): String? {
        target = Triple(host, port, code)
        val (l, reply) = reach()
        if (ended) { l?.close(); return null }
        return when (reply) {
            is Msg.Welcome -> { if (seated(l!!, reply)) life.launch(Dispatchers.IO) { stay(l) }; null }
            is Msg.Denied -> reply.reason.take(200)
            null -> tr(R.string.couldn_t_reach_make_sure_both, label)
            else -> tr(R.string.didn_t_answer, label)
        }
    }

    private fun reach(): Pair<Link?, Msg?> {
        val (host, port, code) = target
        val socket = dial(host, port) ?: return null to null
        dialing = socket
        if (ended) { runCatching { socket.close() }; return null to null }
        val link = Link(socket, now)
        // (As version 1, which every host lets in; [Msg.Hello.speaks] says the rest.)
        link.send(Msg.Hello(myName(), code.trim(), speaks = Msg.VERSION, device = device))
        val reply = link.first(ANSWER_MS)
        dialing = null
        if (reply !is Msg.Welcome) link.close()
        return (if (reply is Msg.Welcome) link else null) to reply
    }

    /** In by [l] (again). False when the visit is over: [l] is closed then. */
    private fun seated(l: Link, w: Msg.Welcome): Boolean = synchronized(guard) {
        if (over) { l.close(); return false }
        link = l
        linkJobs.cancel()
        linkJobs = Job(life.coroutineContext[Job])
        val work = CoroutineScope(life.coroutineContext + linkJobs)
        val name = w.hostName.take(32)
        val party = w.party.take(64)
        val was = view
        val before = following
        val same = before != null && before.party == party && w.version >= 2
        // (Back in the same session, the listener who had gone their own way still has.)
        val inSync = !same || was?.inSync != false
        if (w.version < 2 || party.isEmpty()) {
            stopFollowing()
            val o = Old().also { old = it }
            view = View(name, was?.now, listens, inSync, PartyStep.IN_STEP, PartyNote.ROUGH, older = true)
            work.launch(Dispatchers.IO) { while (isActive && l.send(Msg.Ping(now() / 1_000_000))) delay(if (o.clock.samples < 5) 300 else 5_000) }
        } else {
            old = null
            view = View(name, was?.now, listens, inSync, was?.step ?: PartyStep.CATCHING_UP, was?.note ?: PartyNote.LOADING, was?.people.orEmpty(), w.you)
            val f = if (same) before!! else {
                stopFollowing()
                val on = listens
                PartyFollowing(
                    party, steer, now, player, leads,
                    said = { s, n -> update { it.copy(step = s, note = n) } },
                    away = { update { it.copy(inSync = false) } },
                ).also { f ->
                    following = f
                    followJobs = Job(life.coroutineContext[Job])
                    life.launch(steer + followJobs) { f.listen(on); f.run() }
                }
            }
            f.connected(l)
            work.launch(Dispatchers.IO) { f.ask(l) }
            work.launch(Dispatchers.IO) { f.tell(l) }
        }
        side.changed(view!!)
        true
    }

    private fun stopFollowing() { followJobs.cancel(); following = null }

    // ------------------------------------------------------------ Being there

    private suspend fun stay(first: Link) {
        var l = first
        while (true) {
            val bye = listen(l)
            if (ended) return
            if (bye) return end(tr(R.string.ended_the_session, hostName), byHost = true)
            l.close()
            synchronized(guard) { following }?.dropped(l)
            l = again() ?: return
        }
    }

    private val hostName: String get() = synchronized(guard) { view?.hostName.orEmpty() }

    /** Dropped (a Wi-Fi blip, the host's screen went off…): tries to get back in. The music plays on meanwhile. Null: it's over. */
    private suspend fun again(): Link? {
        repeat(RETRIES) { n ->
            delay(retryMs * (n + 1))
            if (ended) return null
            val (l, reply) = reach()
            if (l != null && reply is Msg.Welcome) return if (seated(l, reply)) l else null
            // The host is there and says no: another session by now.
            if (reply is Msg.Denied) { end(tr(R.string.lost_the_connection_to, hostName)); return null }
        }
        end(tr(R.string.lost_the_connection_to, hostName))
        return null
    }

    /** Takes what the host says over [l] until it's closed. True: the host said goodbye. */
    private suspend fun listen(l: Link): Boolean {
        while (true) {
            when (val m = l.read() ?: return false) {
                is Msg.Pong -> synchronized(guard) { old }?.clock?.onPong(m, now() / 1_000_000)
                is Msg.Pong2 -> synchronized(guard) { following }?.onPong(m, l.arrivedNs)
                is Msg.State -> {
                    val s = m.cleaned()
                    update { it.copy(now = s) }
                    val (f, o) = synchronized(guard) { following to old }
                    if (o != null) awaitReady()
                    withContext(steer) { if (f != null) f.onState(s.songs) else if (o != null) byState(o, s) }
                }
                is Msg.Schedule -> synchronized(guard) { following }?.let { f ->
                    withContext(steer) { f.onSchedule(m) }
                    // (What the host's play button shows.)
                    update { it.copy(now = it.now?.copy(playing = m.playing || m.loading)) }
                }
                is Msg.People -> update { it.copy(people = m.cleaned()) }
                is Msg.Added -> if (m.by != calledHere()) side.news(tr(R.string.added_2, m.by.take(32), m.song.title.take(120)))
                is Msg.Bye -> return true
                else -> Unit
            }
        }
    }

    /** What the host calls this device (a second "Sam" is "Sam 2"). */
    private fun calledHere(): String = synchronized(guard) { view?.let { v -> v.people.firstOrNull { it.id == v.you }?.name } } ?: myName()

    /** Until this device plays as a session does (a moment after coming in): what it loads before would go by the listener's settings. */
    private suspend fun awaitReady() {
        for (i in 0 until 100) {
            if (player.ready || synchronized(guard) { over || view?.let { it.listenHere && it.inSync } != true }) return
            delay(20)
        }
    }

    /** Version 1: what the host's State says is done at once, unless the listener has gone their own way ([steer]). */
    private fun byState(o: Old, s: Msg.State) {
        if (synchronized(guard) { over || old !== o || view?.let { it.listenHere && it.inSync } != true }) return
        if (o.way.strayed()) { update { it.copy(inSync = false) }; return }
        o.way.follow(s, o.clock.hostPosition(s, now() / 1_000_000), hostName)
    }

    // ------------------------------------------------------------ What the listener does

    /** Play along on this device ([on]), or only add songs to the host's queue. */
    fun listenHere(on: Boolean) {
        synchronized(guard) { listens = on }
        if (on) return resync()
        update { it.copy(listenHere = false) }
        life.launch(steer) { synchronized(guard) { following }?.listen(false) }
    }

    /** Back in step with the host. */
    fun resync() {
        update { it.copy(listenHere = listens, inSync = true) }
        life.launch(steer) {
            val (f, o, s) = synchronized(guard) { Triple(following, old, view?.now) }
            if (f != null) f.listen(synchronized(guard) { listens })
            else if (o != null) { o.way = older(); s?.let { byState(o, it) } }
        }
    }

    /** This device's output changed, or its delay was moved. */
    fun outputChanged() { life.launch(steer) { synchronized(guard) { following }?.outputChanged() } }

    fun say(m: Msg) {
        val l = synchronized(guard) { link } ?: return
        life.launch(saying) { l.send(m) }
    }

    // ------------------------------------------------------------ Its end

    /**
     * The listener leaves. The host is told on a thread of its own, not in [scope] (the app may be closing it this moment),
     * and the connection is closed within [BYE_MS] whatever happens: a host that takes nothing any more isn't waited for.
     * With [wait] it returns once that is done.
     */
    fun leave(wait: Boolean = false) {
        var first = false
        val going = synchronized(guard) {
            if (!over) {
                over = true
                first = true
                // (Made here, under the lock: a later leave(wait = true) finds it and waits for it.)
                leaving = link?.let { l ->
                    Thread({
                        val saying = Thread({ l.send(Msg.Bye()) }, "prism-party-bye").apply { isDaemon = true; start() }
                        saying.join(BYE_MS)
                        l.close()
                    }, "prism-party-leave").apply { isDaemon = true; start() }
                }
                link = null
            }
            leaving
        }
        if (first) stop()
        if (wait) going?.join(BYE_MS + 500)
    }

    private fun end(news: String, byHost: Boolean = false) {
        val l = synchronized(guard) { if (over) return; over = true; link.also { link = null } }
        l?.close()
        side.over(news, byHost)
        stop()
    }

    private fun stop() {
        runCatching { dialing?.close() }
        life.cancel()
    }

    private companion object {
        const val ANSWER_MS = 8_000L
        const val BYE_MS = 1_000L
        /** Getting back in: about half a minute in all. */
        const val RETRIES = 6
    }
}
