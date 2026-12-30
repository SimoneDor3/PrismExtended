package com.prism.music.ui.player

import android.app.Activity
import android.os.Build
import android.view.View
import android.view.Window
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.tappableElement
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalDensity
import androidx.core.view.WindowCompat
import java.util.WeakHashMap

/**
 * The system bars under a full player. Two players can be up for a moment (1.9.1: "Play here" fades the other device's
 * into this phone's), so what the bars were before is kept by the first and put back by the last.
 */
private class HeldBars(
    var statusLight: Boolean,
    var navLight: Boolean,
    private val navColor: Int,
    private val navEnforced: Boolean?,
) {
    var players = 0
    /** Of those, the ones on the White background. */
    var dark = 0
    var colorUnderDark = 0

    fun putBack(window: Window, view: View) {
        val ctl = WindowCompat.getInsetsController(window, view)
        ctl.isAppearanceLightStatusBars = statusLight
        ctl.isAppearanceLightNavigationBars = navLight
        @Suppress("DEPRECATION")
        window.navigationBarColor = navColor
        if (Build.VERSION.SDK_INT >= 29 && navEnforced != null) window.isNavigationBarContrastEnforced = navEnforced
    }

    companion object {
        private val held = WeakHashMap<Window, HeldBars>()

        fun of(window: Window, view: View): HeldBars = held.getOrPut(window) {
            val ctl = WindowCompat.getInsetsController(window, view)
            @Suppress("DEPRECATION")
            HeldBars(
                ctl.isAppearanceLightStatusBars, ctl.isAppearanceLightNavigationBars, window.navigationBarColor,
                if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced else null,
            )
        }

        fun now(window: Window): HeldBars? = held[window]
        fun gone(window: Window) { held.remove(window) }
    }
}

/**
 * The theme's or a page's icons ([statusLight] true: dark ones, for a light page; [navLight] null: the navigation bar's
 * stay). While a player holds the window they're what it puts back when it closes, not the window's now.
 */
internal fun setBarIcons(window: Window, view: View, statusLight: Boolean, navLight: Boolean? = null) {
    val held = HeldBars.now(window)?.takeIf { it.players > 0 }
    if (held != null) {
        held.statusLight = statusLight
        navLight?.let { held.navLight = it }
        return
    }
    val ctl = WindowCompat.getInsetsController(window, view)
    ctl.isAppearanceLightStatusBars = statusLight
    navLight?.let { ctl.isAppearanceLightNavigationBars = it }
}

/**
 * The player is always dark, so it owns light system-bar icons, and the navigation bar's scrim (three-button navigation)
 * is a dark one: in light mode a light grey strip sat under the player. [navBand]: Player → Show on the player → "Band
 * behind the navigation buttons" (#250, 1.7.9.1); off, the player shows through.
 */
@Composable
internal fun PlayerSystemBars(view: View, navBand: Boolean) {
    val navButtons = hasNavButtons()
    DisposableEffect(navBand, navButtons) {
        val window = (view.context as? Activity)?.window ?: return@DisposableEffect onDispose {}
        val bars = HeldBars.of(window, view)
        bars.players++
        val ctl = WindowCompat.getInsetsController(window, view)
        if (bars.dark == 0) {
            ctl.isAppearanceLightStatusBars = false
            ctl.isAppearanceLightNavigationBars = false
            @Suppress("DEPRECATION")
            window.navigationBarColor = windowNavBarColor(navBand, navButtons, light = false)
        }
        // Android's own scrim behind three buttons (10+) would put a band back. On 15+ the color above isn't drawn (edge to
        // edge is enforced) and the player draws its band itself ([PlayerNavBand]), so the system's scrim stays off there.
        if (clearsNavContrastScrim(Build.VERSION.SDK_INT, navBand, navButtons)) window.isNavigationBarContrastEnforced = false
        onDispose {
            if (--bars.players == 0) { bars.putBack(window, view); HeldBars.gone(window) }
        }
    }
}

/** The status bar's and the navigation bar's icons dark, while the player shows its White background (#320). */
@Composable
internal fun PlayerSystemBarsDark(view: View, navBand: Boolean) {
    val navButtons = hasNavButtons()
    DisposableEffect(navBand, navButtons) {
        val window = (view.context as? Activity)?.window ?: return@DisposableEffect onDispose {}
        val bars = HeldBars.of(window, view)
        @Suppress("DEPRECATION")
        if (bars.dark++ == 0) bars.colorUnderDark = window.navigationBarColor
        val ctl = WindowCompat.getInsetsController(window, view)
        ctl.isAppearanceLightStatusBars = true
        ctl.isAppearanceLightNavigationBars = true
        @Suppress("DEPRECATION")
        if (navBand && navButtons) window.navigationBarColor = windowNavBarColor(navBand = true, navButtons = true, light = true)
        onDispose {
            if (--bars.dark == 0 && HeldBars.now(window) === bars) {
                ctl.isAppearanceLightStatusBars = false
                ctl.isAppearanceLightNavigationBars = false
                @Suppress("DEPRECATION")
                window.navigationBarColor = bars.colorUnderDark
            }
        }
    }
}

/** Three buttons at the bottom, not a gesture handle: only those can be tapped, so only they have a band behind them (I385). */
@Composable
private fun hasNavButtons(): Boolean = WindowInsets.tappableElement.getBottom(LocalDensity.current) > 0
