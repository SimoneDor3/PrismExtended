package com.prism.music.ui.components

import android.content.Context

/** The phone's own time picker, light or dark as Prism is (the app's window theme is a dark one, so it always came dark). */
fun pickTimeOfDay(context: Context, dark: Boolean, hour: Int, minute: Int, done: (hour: Int, minute: Int) -> Unit) {
    val look = if (dark) android.R.style.Theme_DeviceDefault_Dialog_Alert else android.R.style.Theme_DeviceDefault_Light_Dialog_Alert
    android.app.TimePickerDialog(context, look, { _, h, m -> done(h, m) }, hour, minute, android.text.format.DateFormat.is24HourFormat(context)).show()
}
