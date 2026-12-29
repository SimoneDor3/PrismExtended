package com.prism.music

import com.prism.music.playback.together.PartyDoor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Review 13: who may come into a Listen together session, and what guessing its four-digit code costs ([PartyDoor]), by a
 * clock the test moves.
 */
class PartyDoorTest {
    private var ns = 0L
    private var codes = 0
    private val changes = ArrayList<String>()
    private val refusedFor = ArrayList<Long>()
    private val door = PartyDoor({ ns }, { (1000 + codes++).toString() }) { code, ms -> changes += code; refusedFor += ms }
    private fun minutes(m: Double) { ns += (m * 60_000_000_000L).toLong() }
    private fun wrong() = if (door.code == "9999") "9998" else "9999"

    @Test fun anAddressThatKeepsGuessingIsRefusedForAWhileThenLonger() {
        repeat(PartyDoor.MAX_WRONG) { assertFalse(door.knock("a", wrong(), "")) }
        assertFalse("refused, with the right code too", door.knock("a", door.code, ""))
        assertTrue("another address isn't", door.knock("b", door.code, ""))
        minutes(1.01)
        assertTrue("a minute later it may try again", door.knock("a", door.code, ""))
        repeat(PartyDoor.MAX_WRONG) { door.knock("a", wrong(), "") }
        minutes(1.01)
        assertFalse("two minutes the second time", door.knock("a", door.code, ""))
        minutes(1.0)
        assertTrue(door.knock("a", door.code, ""))
        // (Its wrong ones count toward everyone's ten too: no address guesses for nothing.)
        assertEquals(1, changes.size)
    }

    @Test fun guessesFromManyAddressesChangeTheCodeAndHoldEveryoneNewBack() {
        val first = door.code
        assertTrue(door.knock("guest", first, "phone-1"))
        repeat(PartyDoor.MAX_WRONG_ALL) { assertFalse(door.knock("x$it", wrong(), "")) }
        assertEquals(listOf(door.code), changes)
        val second = door.code
        assertTrue(first != second)
        assertFalse("everyone new waits half a minute, with the new code too", door.knock("new", second, ""))
        assertTrue("a guest that was in comes back with the code it had", door.knock("guest", first, "phone-1"))
        assertFalse("not with a device it makes up", door.knock("guest", first, "phone-2"))
        minutes(0.51)
        assertFalse("the old code is no use to anyone else", door.knock("new", first, ""))
        assertTrue(door.knock("new", second, ""))
    }

    /** The arithmetic in [PartyDoor]: ten guesses per half hour in the long run, however many addresses there are. */
    @Test fun aGuesserWithEndlessAddressesGetsNinetyGuessesInTwoHours() {
        val until = ns + 120 * 60_000_000_000L
        var n = 0
        while (ns < until) {
            // A new address each time, as fast as the door answers (a wrong code is answered 0.7 s later).
            assertFalse(door.knock("addr${n++}", "0000", ""))
            ns += 700_000_000L
        }
        // Every round of ten wrong ones changes the code: nine rounds, 90 guesses at a code of 9,000, a chance of 1 in 100.
        assertEquals(9, changes.size)
        // As many guesses as there are codes: 900 rounds, all but the first few half an hour apart, over 18 days.
        val waitMinutes = (1..900).sumOf { r -> minOf(0.5 * (1 shl minOf(r - 1, 12)), 30.0) }
        assertEquals(18.7, waitMinutes / 60 / 24, 0.1)
    }

    @Test fun aFewMayWaitAtTheDoorAndTheLongestWaitingMakesRoom() {
        val closed = ArrayList<String>()
        fun enter(who: String, name: String) = door.enter(who) { closed += name }
        val first = enter("a", "a0")
        repeat(PartyDoor.PER_ADDRESS - 1) { assertNotNull(enter("a", "a${it + 1}")) }
        assertNull("no more from one address", enter("a", "a9"))
        assertTrue("and no one made room for it", closed.isEmpty())
        repeat(PartyDoor.WAITING - PartyDoor.PER_ADDRESS) { assertNotNull(enter("b$it", "b$it")) }
        // Review 2nd round, 3: all places taken by connections that say nothing: a newcomer still gets in, the longest waiting goes.
        assertNotNull(enter("guest", "guest"))
        assertEquals(listOf("a0"), closed)
        door.leave(first)
        assertNotNull(enter("c", "c"))
        assertEquals(listOf("a0", "a1"), closed)
    }

    /** Review 2nd round, 1: a device let in before comes back with its own code only; its name is no way round a lockout. */
    @Test fun aKnownDeviceComesBackWithItsOwnCodeOnly() {
        val first = door.code
        assertTrue(door.knock("guest", first, "phone-1"))
        repeat(PartyDoor.MAX_WRONG_ALL) { door.knock("x$it", wrong(), "") }
        val second = door.code
        assertTrue("its own code, during the lockout", door.knock("guest", first, "phone-1"))
        assertFalse("the new code is anyone's: refused for now", door.knock("guest", second, "phone-1"))
        assertFalse(door.knock("other", second, "phone-1"))
        minutes(0.51)
        assertTrue(door.knock("guest", second, "phone-1"))
        assertTrue("and now that one is its own", door.knock("guest", second, "phone-1"))
        assertFalse("the old one isn't any more", door.knock("guest", first, "phone-1"))
    }

    /** Review 2nd round, 4: how long everyone new waits is said, for the host's screen. */
    @Test fun theLockoutsLengthIsSaid() {
        repeat(PartyDoor.MAX_WRONG_ALL) { door.knock("x$it", wrong(), "") }
        assertEquals(listOf(30_000L), refusedFor)
        minutes(0.51)
        repeat(PartyDoor.MAX_WRONG_ALL) { door.knock("y$it", wrong(), "") }
        assertEquals(listOf(30_000L, 60_000L), refusedFor)
    }

    /** Review 2nd round, 2: IPv6 guests on one home network share a /64; each is counted by its own address. */
    @Test fun eachIpv6AddressIsItsOwn() {
        val a = java.net.InetAddress.getByName("2001:db8:1:2::10")
        val b = java.net.InetAddress.getByName("2001:db8:1:2::20")
        assertNotEquals(PartyDoor.placeOf(a), PartyDoor.placeOf(b))
        assertEquals(PartyDoor.placeOf(a), PartyDoor.placeOf(java.net.InetAddress.getByName("2001:db8:1:2:0:0:0:10")))
    }
}
