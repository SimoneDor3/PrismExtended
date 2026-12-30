package com.prism.music

import android.app.KeyguardManager
import android.os.Looper
import com.prism.music.ui.lockscreen.LockScreenActivity
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** #861: the lock screen brought back with no playback service behind it (Prism was swiped away) closes itself. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LockScreenNoServiceTest {
    @Test fun openedWithNoPlaybackServiceItCloses() {
        val app = RuntimeEnvironment.getApplication()
        val settings = app.container.settings
        settings.setLockScreen(true)
        val end = System.currentTimeMillis() + 10_000
        while (!settings.current.behavior.lockScreen && System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        assertTrue("the setting never took", settings.current.behavior.lockScreen)
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(true)
        val activity = Robolectric.buildActivity(LockScreenActivity::class.java).create().start().get()
        assertTrue("it stayed up with nothing playing", activity.isFinishing)
    }
}
