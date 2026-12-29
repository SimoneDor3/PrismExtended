package com.prism.music.ui.screens

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.ActivityCompat

/**
 * After two refusals Android answers "no" at once, without asking, and a button that asks would do nothing: Prism's
 * page in Android's settings is where it can still be allowed. [asking] goes right before the request, [answered] with
 * its result.
 */
internal class PermissionAsk(private val permission: String) {
    private var activity: Activity? = null
    private var explained = false
    private var at = 0L

    /** Only for a tap on a button: a page that asks by itself passes no [activity], and never jumps to settings. */
    fun asking(activity: Activity?) {
        this.activity = activity
        explained = activity != null && ActivityCompat.shouldShowRequestPermissionRationale(activity, permission)
        at = SystemClock.elapsedRealtime()
    }

    fun answered(granted: Boolean) {
        val from = activity ?: return
        activity = null
        val explains = ActivityCompat.shouldShowRequestPermissionRationale(from, permission)
        if (granted || !refusedForGood(explained, explains, SystemClock.elapsedRealtime() - at)) return
        runCatching { from.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${from.packageName}"))) }
    }
}

/**
 * Android has no reason to explain both before and after only when it never asks (also before the very first ask, so
 * the answer's speed counts too: a question that was on screen and dismissed took longer to close).
 */
internal fun refusedForGood(explainedBefore: Boolean, explainsAfter: Boolean, answeredInMs: Long): Boolean =
    !explainedBefore && !explainsAfter && answeredInMs < 600
