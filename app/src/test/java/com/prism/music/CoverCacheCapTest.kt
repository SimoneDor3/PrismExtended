package com.prism.music

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import coil3.ImageLoader
import coil3.memory.MemoryCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * C23 (1.8.9.6 §4): Prism caps Coil's in-memory image cache at 12% of the app's memory class
 * instead of Coil's 20% default, cutting ~20 MB of hardware-bitmap graphics memory on a 256 MB
 * memory-class phone (such as the Galaxy A16) during cover-heavy album browsing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CoverCacheCapTest {

    @Test
    fun imageLoaderCapsMemoryCacheBelowCoilDefault() {
        val context = RuntimeEnvironment.getApplication()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(am).setMemoryClass(256)

        val defaultLoader = ImageLoader.Builder(context).build()
        val prismLoader = PrismApp().newImageLoader(context)
        try {
            val defaultMax = defaultLoader.memoryCache?.maxSize
            val prismMax = prismLoader.memoryCache?.maxSize
            assertNotNull("default memory cache", defaultMax)
            assertNotNull("prism memory cache", prismMax)

            val expectedCap = MemoryCache.Builder().maxSizePercent(context, 0.12).build().maxSize
            assertEquals("12% of 256 MB memory class", expectedCap, prismMax!!)
            assertTrue(
                "Prism cover cache ($prismMax) should be strictly below Coil's 20% default ($defaultMax)",
                prismMax < defaultMax!!,
            )
            // On a 256 MB memory class (A16), default is ~51.2 MB and capped is ~30.7 MB (>= 20 MB saved).
            val savedBytes = defaultMax - prismMax
            assertTrue(
                "Expected at least 20 MB saved on 256 MB memory class, got ${savedBytes / (1024 * 1024)} MB",
                savedBytes >= 20L * 1024 * 1024,
            )
        } finally {
            defaultLoader.shutdown()
            prismLoader.shutdown()
        }
    }

    /** The picture cache's most, in MB, on a device with a 256 MB memory class and [memGb] of memory. */
    private fun ceiling(memGb: Double, memoryClass: Int = 256, lowRam: Boolean = false, tv: Boolean = false): Double {
        val context = RuntimeEnvironment.getApplication()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(am).setMemoryClass(memoryClass)
        shadowOf(am).setIsLowRamDevice(lowRam)
        shadowOf(am).setMemoryInfo(ActivityManager.MemoryInfo().apply { totalMem = (memGb * 1e9).toLong() })
        if (tv) shadowOf(context.getSystemService(android.app.UiModeManager::class.java))
            .setCurrentModeType(android.content.res.Configuration.UI_MODE_TYPE_TELEVISION)
        val loader = PrismApp().newImageLoader(context)
        try {
            return loader.memoryCache!!.maxSize / (1024.0 * 1024)
        } finally {
            loader.shutdown()
        }
    }

    /** C23 (1.9.1): the A16 calls itself a 256 MB class like phones with 12 GB, and kept 30 MB of closed pages' covers. */
    @Test
    @Config(qualifiers = "w384dp-h832dp")
    fun aPhoneWithLittleMemoryKeepsSixteenMegabytes() {
        assertEquals("Galaxy A16 (3.6 GB)", 16.0, ceiling(3.618), 0.01)
        assertEquals("a 4 GB phone", 16.0, ceiling(4.29), 0.01)
        assertEquals("one that says it's low on memory", 16.0, ceiling(6.0, lowRam = true), 0.01)
    }

    /** Three full-width covers of a 1080-pixel phone fit, so going back a page or two never waits for one. */
    @Test
    fun theSmallPhonesCeilingHoldsThreeFullWidthCovers() {
        assertTrue(IMAGE_MEMORY_CACHE_SMALL_PHONE >= 3L * 1080 * 1080 * 4)
    }

    @Test
    @Config(qualifiers = "w384dp-h832dp")
    fun otherPhonesKeepTheirShare() {
        assertEquals("6 GB", 30.72, ceiling(5.8), 0.01)
        assertEquals("12 GB", 30.72, ceiling(11.6), 0.01)
        assertEquals("a small phone whose share is less already", 15.36, ceiling(2.9, memoryClass = 128), 0.01)
    }

    @Test
    @Config(qualifiers = "w800dp-h1280dp")
    fun aTabletKeepsItsShare() = assertEquals(30.72, ceiling(3.618), 0.01)

    @Test
    @Config(qualifiers = "w384dp-h832dp")
    fun aTvKeepsItsShare() = assertEquals(30.72, ceiling(1.9, tv = true), 0.01)

    @Test
    fun imageLoaderMemoryCacheScalesWithLowerMemoryClass() {
        val context = RuntimeEnvironment.getApplication()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(am).setMemoryClass(128)

        val prismLoader = PrismApp().newImageLoader(context)
        try {
            val prismMax = prismLoader.memoryCache?.maxSize
            assertNotNull("prism memory cache", prismMax)
            val expectedCap = MemoryCache.Builder().maxSizePercent(context, 0.12).build().maxSize
            assertEquals("12% of 128 MB memory class", expectedCap, prismMax!!)
            assertTrue("128 MB class cap should stay under 16 MB", prismMax <= 16L * 1024 * 1024)
        } finally {
            prismLoader.shutdown()
        }
    }
}
