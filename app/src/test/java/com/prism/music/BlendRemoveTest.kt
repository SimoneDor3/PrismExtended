package com.prism.music

import android.app.Application
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BlendRemoveTest {
    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    @After fun close() { made.closeAfterTest() }

    /** Removed and added again, a Blend is one this phone hasn't sent back yet. */
    @Test fun removingABlendForgetsItWasOnBothPhones() = runBlocking {
        val blends = made.value.blends
        blends.markOnBothPhones("who1")
        assertTrue(blends.onBothPhones("who1"))
        blends.remove("who1")
        assertFalse(blends.onBothPhones("who1"))
    }
}
