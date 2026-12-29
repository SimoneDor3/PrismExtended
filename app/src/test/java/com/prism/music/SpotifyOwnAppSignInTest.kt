package com.prism.music

import android.content.Context
import android.os.Looper
import com.prism.music.data.spotify.Spotify
import com.prism.music.data.spotify.SpotifyError
import com.prism.music.data.spotify.SpotifyProfile
import com.prism.music.data.spotify.SpotifyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Connecting the listener's own developer app while signed in on Spotify's page: only success ends that sign-in. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SpotifyOwnAppSignInTest {
    /** Connecting schedules the refresh. */
    @get:org.junit.Rule val workManager = OwnWorkManager()

    private val app = RuntimeEnvironment.getApplication()
    private val auth = app.getSharedPreferences(SpotifyStore.AUTH_PREFS, Context.MODE_PRIVATE)
    private val prefs = app.getSharedPreferences(SpotifyStore.PREFS, Context.MODE_PRIVATE)
    private val made = lazy { AppContainer(app) }
    private val spotify get() = made.value.spotify

    @Before fun signedIn() {
        prefs.edit().clear().commit()
        // Plain values: a unit test has no Keystore to seal a token with, and nothing here opens one.
        auth.edit().clear().putBoolean("session_on", true).putString("session_access", "kept")
            .putLong("session_expires_at", 5L).putString("user_id", "s").putString("user_name", "Session").commit()
    }

    @After fun close() {
        made.closeAfterTest()
        auth.edit().clear().commit()
        prefs.edit().clear().commit()
    }

    /** The developer app's code coming back: [then] is what Spotify's answer does. Off the main thread, as in the app. */
    private fun finish(then: () -> SpotifyProfile) {
        val job = made.value.scope.launch(Dispatchers.IO) {
            spotify.finish("id", "code", "redirect", "verifier") {
                auth.edit().putString("access", "a").putString("refresh", "r").putLong("expires_at", 9L)
                    .putString("user_id", "o").putString("user_name", "Own").commit()
                then()
            }
        }
        val end = System.currentTimeMillis() + 10_000
        while (!job.isCompleted && System.currentTimeMillis() < end) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
        assert(job.isCompleted)
    }

    @Test fun successGivesUpTheSignInForTheOwnApp() {
        assertEquals(true, spotify.bySession)
        finish { SpotifyProfile("o", "Own") }
        assertEquals(false, spotify.bySession)
        assertNull(auth.getString("session_access", null))
        assertEquals("a", auth.getString("access", null))
        assertEquals(Spotify.Connection.Connected("Own"), spotify.connection.value)
    }

    @Test fun aFailureLeavesTheSignInAsItWas() {
        val before = HashMap(auth.all)
        assertEquals(true, spotify.bySession)
        finish { throw SpotifyError.Forbidden("not on the list") }
        assertEquals(before, auth.all)
        assertEquals(Spotify.Connection.Connected("Session"), spotify.connection.value)
        assertEquals(tr(R.string.spot_failed_forbidden), spotify.connectError.value)
    }

    @Test fun aRefusalLeavesTheSignInAsItWas() {
        val before = HashMap(auth.all)
        spotify.refused("access_denied")
        assertEquals(before, auth.all)
        assertEquals(Spotify.Connection.Connected("Session"), spotify.connection.value)
        assertEquals(tr(R.string.spot_failed_denied), spotify.connectError.value)
    }
}
