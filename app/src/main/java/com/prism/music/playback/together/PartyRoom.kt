package com.prism.music.playback.together

import com.prism.music.R
import com.prism.music.connect.LinkGate
import com.prism.music.data.model.Song
import com.prism.music.tr
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Who may come in: the session's four-digit [code], and what guessing it costs. Until it has said its hello a connection
 * only waits, [WAITING] of them at once and [PER_ADDRESS] from one address; when all places are taken the one that has
 * waited longest gives its place up, so idle connections never keep out someone who says hello. A wrong code is answered
 * a moment later, to make guessing slow: [ANSWERING] connections at most wait for that, one from each address, and the
 * rest are answered at once. So no place or thread is ever held by a guesser that a newcomer can't have.
 *
 * After [MAX_WRONG] wrong codes an address is refused, whatever it says, for a minute, then for two, four… up to an hour.
 * After [MAX_WRONG_ALL] from anyone there is a new code and everyone new is refused for half a minute, then for one, two…
 * up to half an hour (the host's screen says so, [changed]). So however many addresses a guesser has, it gets ten guesses
 * per half hour in the long run: ninety in a party of two hours, a chance of 1 in 100, and as many guesses as there are
 * codes take over two weeks. A device that was let in before is let in again with the code it came in with, and only
 * that one, whatever the lockouts: a stranger's guessing never costs a guest its place, and a device's name (said in plain
 * text) is no way round them.
 */
class PartyDoor(
    private val now: () -> Long,
    private val newCode: () -> String = { (1000 + RANDOM.nextInt(9000)).toString() },
    /** A new code, and how long everyone new is refused from now, in ms. */
    private val changed: (code: String, refusedMs: Long) -> Unit = { _, _ -> },
) {
    private class Tries { var wrong = 0; var refusedUntil = Long.MIN_VALUE }
    private class Waiter(val who: String, val close: () -> Unit)

    @Volatile var code: String = newCode()
        private set
    /** The code each device let in came in with. */
    private val known = LinkedHashMap<String, String>()
    private val tries = LinkedHashMap<String, Tries>()
    private var wrongAll = 0
    private var refusedUntil = Long.MIN_VALUE
    /** Oldest first: they haven't said their hello. */
    private val waiting = ArrayList<Waiter>()
    /** They said a wrong code, and are answered a moment later. */
    private val answering = ArrayList<Waiter>()

    /**
     * A connection from [who] (see [placeOf]) may wait here until it has said hello: its place, to give back with [leave];
     * null when it may not. To make room, the one that has waited longest is let go ([close], called here).
     */
    fun enter(who: String, close: () -> Unit): Any? {
        val (mine, out) = synchronized(this) {
            if (waiting.count { it.who == who } >= PER_ADDRESS) return null
            val out = if (waiting.size >= WAITING) waiting.removeAt(0) else null
            Waiter(who, close).also { waiting += it } to out
        }
        out?.let { runCatching { it.close() } }
        return mine
    }

    /**
     * [place] said a wrong code: whether it may wait for its answer (no one else from its address does, and there is room),
     * keeping its place till then. Either way it has said its hello and isn't let go to make room any more.
     */
    @Synchronized fun answerLater(place: Any?): Boolean {
        val w = place as? Waiter ?: return false
        if (!waiting.remove(w)) return false
        if (answering.size >= ANSWERING || answering.any { it.who == w.who }) return false
        answering += w
        return true
    }

    /** It waits no longer: it is in, or gone. */
    @Synchronized fun leave(place: Any?) { waiting.remove(place); answering.remove(place) }

    /** Whether [typed] lets [who] in, as [device] (made up by each Prism as it starts; empty when it doesn't say). */
    fun knock(who: String, typed: String, device: String): Boolean {
        val (fresh, refusedMs) = synchronized(this) {
            if (device.isNotEmpty() && known[device] == typed) return true
            val t = now()
            if (t < refusedUntil) return false
            val mine = tries.getOrPut(who) { Tries() }
            while (tries.size > KEPT) tries.remove(tries.keys.first())
            if (t < mine.refusedUntil) return false
            if (typed == code) {
                if (device.isNotEmpty()) { known.remove(device); known[device] = typed; while (known.size > KEPT) known.remove(known.keys.first()) }
                return true
            }
            mine.wrong++
            if (mine.wrong % MAX_WRONG == 0) mine.refusedUntil = t + wait(MINUTE, mine.wrong / MAX_WRONG, 60 * MINUTE)
            wrongAll++
            if (wrongAll % MAX_WRONG_ALL != 0) return false
            val ms = wait(MINUTE / 2, wrongAll / MAX_WRONG_ALL, 30 * MINUTE)
            refusedUntil = t + ms
            newCode().also { code = it } to ms / 1_000_000
        }
        changed(fresh, refusedMs)
        return false
    }

    /** [first], doubled each time ([time] counts from 1), [most] at most. */
    private fun wait(first: Long, time: Int, most: Long): Long = (first shl (time - 1).coerceAtMost(12)).coerceAtMost(most)

    companion object {
        const val WAITING = 6
        const val ANSWERING = 6
        const val PER_ADDRESS = 3
        const val MAX_WRONG = 5
        const val MAX_WRONG_ALL = 10
        private const val KEPT = 300
        private const val MINUTE = 60_000_000_000L
        private val RANDOM = java.security.SecureRandom()

        /**
         * [a] as guesses are counted: the whole address. (Not an IPv6 /64: on a home network every device has its address
         * in the same one, so one stranger would use up the places and the lockouts of every IPv6 guest. One with many
         * addresses is held back by the limits for everyone.)
         */
        fun placeOf(a: InetAddress?): String = a?.hostAddress ?: "?"
    }
}

/**
 * A session from the host's side, from the first connection to the last goodbye (phone and Windows): it listens on [server],
 * lets in whoever has the code ([door]), gives them their seats in [party] and takes what they say. Each connection is
 * served on a thread of its own ([LinkGate]). Once [close]d nothing of it is left, and none of what comes in late counts.
 */
class PartyRoom(
    val party: PartyHosting,
    private val server: ServerSocket,
    private val maxGuests: Int,
    /** Which addresses may connect at all. */
    private val admits: (InetAddress) -> Boolean,
    private val now: () -> Long,
    private val host: Host,
    /** A wrong code is answered this much later. */
    private val wrongDelayMs: Long = 700,
) {
    /** The device that hosts; called from the connections' threads. */
    interface Host {
        /** Who is in, after someone came or left. */
        fun guests(names: List<String>)
        /** A new [code], after guessing: everyone new is refused for [refusedMs] from now. */
        fun code(code: String, refusedMs: Long)
        fun news(text: String)
        val guestsControl: Boolean
        /** [by] wants [song] in the queue, right after the current one ([next]) or at its end. */
        fun add(by: String, song: Song, next: Boolean)
        fun control(m: Msg.Control)
    }

    val door = PartyDoor(now) { code, refusedMs -> host.code(code, refusedMs) }
    val port: Int get() = server.localPort
    private val guard = Any()
    private var over = false
    /** Connections that aren't in (yet). */
    private val outside = HashSet<Socket>()
    /** (How many may wait from one address is the [door]'s to say; guests that are in may share one, behind a router.) */
    // (One more than may be in, wait or be answered: there is always a thread to let in a newcomer, and the longest waiting one go.)
    private val threads = maxGuests + PartyDoor.WAITING + PartyDoor.ANSWERING + 1
    private val gate = LinkGate(threads, threads) { s ->
        synchronized(guard) { if (over) return@LinkGate; outside += s }
        try { serve(s) } finally { synchronized(guard) { outside -= s } }
    }

    fun open() {
        Thread({
            while (!server.isClosed) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                if (runCatching { admits(s.inetAddress) }.getOrDefault(false)) gate.take(s) else runCatching { s.close() }
            }
        }, "prism-party-accept").apply { isDaemon = true }.start()
    }

    private fun serve(socket: Socket) {
        val who = PartyDoor.placeOf(socket.inetAddress)
        val place = door.enter(who) { runCatching { socket.close() } } ?: return
        val asked = try { atTheDoor(socket, who, place) } finally { door.leave(place) }
        val (link, hello) = asked ?: return
        val version = hello.common ?: return
        val device = hello.device.take(64)
        link.shortLines(MAX_LINE)
        val (seat, before) = synchronized(guard) {
            // Back after its connection dropped, before this side noticed: in its own place again, with no "left" and "joined".
            val before = party.before(device)
            if (over || before == null && party.seats.size >= maxGuests) return
            if (before != null) party.seats.remove(before)
            val name = before?.name ?: party.nameFor(guestName(hello.name).ifEmpty { tr(R.string.a_guest) })
            val seat = party.Seat(link, name, version, device)
            seat.send(if (version >= 2) Msg.Welcome(party.hostName, version, party.id, seat.id) else Msg.Welcome(party.hostName))
            party.seats += seat
            outside -= socket
            seat to before
        }
        before?.close()
        came(if (before == null) tr(R.string.joined, seat.name) else null)
        try {
            while (true) {
                val m = link.read() ?: break
                if (seat.take(m)) continue
                when (m) {
                    is Msg.Ping -> link.send(Msg.Pong(m.t0, now() / 1_000_000))
                    is Msg.Add -> if (seat.mayAdd()) m.song.fromPeer()?.let { add(seat, it, m.next) }
                    is Msg.Control -> if (host.guestsControl && seat.mayControl()) host.control(m)
                    is Msg.Bye -> break
                    else -> Unit
                }
            }
        } finally {
            val was = synchronized(guard) { party.seats.remove(seat) }
            seat.close()
            if (was) came(tr(R.string.left_2, seat.name))
        }
    }

    /** The hello of a connection with the right code, and the connection; null (answered, where there's an answer) without. */
    private fun atTheDoor(socket: Socket, who: String, place: Any): Pair<Link, Msg.Hello>? {
        socket.tcpNoDelay = true
        val link = Link(socket, now)
        val hello = link.first(HELLO_MS) as? Msg.Hello ?: return null
        if (hello.common == null) { link.send(Msg.Denied(tr(R.string.both_phones_need_the_latest_prism))); return null }
        if (!door.knock(who, hello.code.trim(), hello.device.take(64))) {
            if (door.answerLater(place)) Thread.sleep(wrongDelayMs) // makes guessing codes slow
            link.send(Msg.Denied(tr(R.string.that_code_doesn_t_match_check)))
            return null
        }
        return link to hello
    }

    private fun came(news: String?) {
        host.guests(party.here().map { it.name })
        if (news != null) host.news(news)
        party.seatsChanged()
    }

    private fun add(seat: PartyHosting.Seat, song: Song, next: Boolean) {
        host.add(seat.name, song, next)
        added(seat.name, song)
    }

    /** [by] added [song] to the host's queue: everyone is told. */
    fun added(by: String, song: Song) {
        host.news(tr(R.string.added_2, by, song.title))
        val added = Msg.Added(song, by)
        party.here().forEach { it.send(added) }
        party.changed()
    }

    /**
     * Ends the session, telling every guest [reason]: all at once, on threads of their own. With [wait] it returns once they
     * have been told, or have had a second (the app may be closing).
     */
    fun close(reason: String, wait: Boolean = false) {
        val (guests, others) = synchronized(guard) {
            if (over) return
            over = true
            val all = party.here() to outside.toList()
            party.seats.clear()
            all
        }
        others.forEach { runCatching { it.close() } }
        val telling = guests.map { g -> Thread({ g.bye(Msg.Bye(reason)) }, "prism-party-bye").apply { isDaemon = true; start() } }
        // The listening socket last: on Windows closing it closes every connection it took as well.
        val end = {
            val until = System.nanoTime() + BYE_MS * 1_000_000
            telling.forEach { it.join(((until - System.nanoTime()) / 1_000_000).coerceAtLeast(1)) }
            guests.forEach { it.close() }
            runCatching { server.close() }
        }
        if (wait) end() else Thread({ end() }, "prism-party-end").apply { isDaemon = true; start() }
    }

    private companion object {
        const val HELLO_MS = 8_000L
        const val BYE_MS = 1_000L
        /** The longest line taken from a guest (a song, far longer than any is). */
        const val MAX_LINE = 64 * 1024
    }
}
