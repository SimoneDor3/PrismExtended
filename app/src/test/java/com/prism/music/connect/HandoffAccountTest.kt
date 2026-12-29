package com.prism.music.connect

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.prism.music.PrismApp
import com.prism.music.data.SyncState
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** 1.9.1: what another device's pairing and sign-in may change here. */
@RunWith(RobolectricTestRunner::class)
class HandoffAccountTest {
    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private val c get() = app.container

    private fun waitFor(what: String, ok: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!ok()) {
            assertTrue("timed out waiting for $what", System.currentTimeMillis() < until)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
    }

    /** The settings' store is shared by this process's tests: nobody stays signed in. */
    @After fun tearDown() {
        c.settings.logout()
        waitFor("signed out") { !c.settings.current.isLoggedIn }
    }

    /** B13: the code being typed stays the one that works when another device asks for one. */
    @Test fun anotherDeviceDoesntReplaceTheCodeOnShow() {
        val h = c.handoff
        val code = h.pairingCode("Tablet")
        assertNotNull(code)
        assertNull("one at a time", h.pairingCode("Someone else"))
        assertEquals(code, h.shownCode.value?.code)
        // The end of another pairing leaves it on show; the same device trying again gets a new one.
        h.codeDone("000000x", "Someone else")
        assertEquals(code, h.shownCode.value?.code)
        val again = h.pairingCode("Tablet")!!
        assertEquals(again, h.shownCode.value?.code)
        h.codeDone(again, "Tablet")
        assertNull(h.shownCode.value)
        assertNotNull("free again", h.pairingCode("Someone else")?.also { h.codeDone(it, "Someone else") })
    }

    /** A TV signed in to one account with a like still to be sent, and that sign-in's values. */
    private fun signedInTv(): Pair<Handoff, Map<String, String>> {
        shadowOf(app.getSystemService(UiModeManager::class.java)).setCurrentModeType(Configuration.UI_MODE_TYPE_TELEVISION)
        // Its own: the app's asked what this device is when it started, before it was a TV.
        val tv = Handoff(app, c)
        assertTrue(tv.isTv)
        // The library's own sync would go online: it stands back while one is running.
        c.library.syncState.value = SyncState.SYNCING
        runBlocking { c.settings.saveAccount("SAPISID=test; SID=test", "", "acct-a||") }
        waitFor("signed in") { c.settings.current.isLoggedIn && c.settings.current.dataSyncId == "acct-a||" }
        app.getSharedPreferences("like_waiting", Context.MODE_PRIVATE).edit()
            .putString("all", """{"aaaaaaaaaaa":{"liked":true,"at":${System.currentTimeMillis()}}}""").commit()
        assertEquals(setOf("aaaaaaaaaaa"), c.library.waitingLikes().keys)
        return tv to runBlocking { c.settings.forBackup(settings = false, accounts = true) }
    }

    /** B12: signing the TV in again with the same account keeps what it holds, likes not yet sent among it. */
    @Test fun theSameAccountSignedInAgainKeepsItsLikes() {
        val (tv, values) = signedInTv()
        assertNull(tv.signIn(values, "Me", "Phone"))
        assertEquals(setOf("aaaaaaaaaaa"), c.library.waitingLikes().keys)
    }

    /** B12: another account's sign-in: the last one's library goes first, so its likes aren't sent to the new one. */
    @Test fun anotherAccountStartsWithoutTheLastOnesLikes() {
        val (tv, values) = signedInTv()
        assertNull(tv.signIn(values + ("data_sync_id" to "s:acct-b||"), "Someone else", "Phone"))
        waitFor("the last account's likes gone") { c.library.waitingLikes().isEmpty() }
        waitFor("the new account") { c.settings.current.dataSyncId == "acct-b||" }
    }
}
