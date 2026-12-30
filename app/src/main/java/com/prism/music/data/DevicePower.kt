package com.prism.music.data

import android.app.ActivityManager
import android.content.Context
import android.os.Build

/** What kind of phone Prism is on, for offering Performance mode (1.7.6). Nothing here leaves the phone. */
object DevicePower {
    /** 4 GB phones report a little under 4 GB to apps; this takes them in. */
    private const val SMALL_MEMORY = 4_400_000_000L

    /**
     * Android 9 or older, a phone that calls itself low on memory, or one with 4 GB or less: the phones GitHub's
     * slowness reports since 1.7 came from (a Galaxy Note 8 on Android 9, an Honor X6a).
     */
    fun mayBeSlow(context: Context): Boolean {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) return true
        return littleMemory(context)
    }

    /** Calls itself low on memory, or has 4 GB or less. */
    private fun littleMemory(context: Context): Boolean {
        val am = context.getSystemService(ActivityManager::class.java) ?: return false
        if (am.isLowRamDevice) return true
        val info = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        return info.totalMem in 1 until SMALL_MEMORY
    }

    /** A phone (not a tablet or a TV, whose screens hold more and larger covers) with 4 GB or less, like the Galaxy A16. */
    fun smallPhone(context: Context): Boolean =
        !com.prism.music.ui.tv.TvDevice.isTv(context) && context.resources.configuration.smallestScreenWidthDp < 600 && littleMemory(context)
}
