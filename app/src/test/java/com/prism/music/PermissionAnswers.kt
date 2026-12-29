package com.prism.music

import android.content.pm.PackageManager
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.robolectric.Shadows.shadowOf

/** Answers the permission the shown screen just asked for with "no". */
fun refuseFileAccess() = InstrumentationRegistry.getInstrumentation().runOnMainSync {
    val activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).first()
    val asked = shadowOf(activity).lastRequestedPermission
    activity.onRequestPermissionsResult(asked.requestCode, asked.requestedPermissions, IntArray(asked.requestedPermissions.size) { PackageManager.PERMISSION_DENIED })
}
