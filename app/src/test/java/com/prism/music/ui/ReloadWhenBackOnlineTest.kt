package com.prism.music.ui

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 1.9.1 (A16 round 8): an album link opened with no connection said "You're offline" and stayed so after Wi-Fi came back,
 * until Try again was tapped. A page that didn't load now loads again by itself when the phone is back online.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReloadWhenBackOnlineTest {
    @get:Rule val compose = createComposeRule()

    private fun run(state: Load<String>): Int {
        var reloads = 0
        var online by mutableStateOf(false)
        val page = Loaded(state, refreshing = false) { silent -> assertEquals("shown as loading, not silently", false, silent); reloads++ }
        compose.setContent { page.reloadWhenBackOnline(online) }
        compose.waitForIdle()
        assertEquals("nothing while offline", 0, reloads)
        online = true
        compose.waitForIdle()
        return reloads
    }

    @Test fun aPageThatFailedLoadsAgainWhenTheConnectionIsBack() = assertEquals(1, run(Load.Err("You're offline")))

    @Test fun aPageThatLoadedIsLeftAlone() = assertEquals(0, run(Load.Ok("album")))

    @Test fun aPageStillLoadingIsLeftAlone() = assertEquals(0, run(Load.Loading))
}
