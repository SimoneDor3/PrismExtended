package com.prism.music.family

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.prism.music.container

/** A tap on a song, list or "Liked songs" in another Prism app ([DoorLists]): it plays without opening Prism. */
class DoorTapReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val (id, row) = read(intent) ?: return
        val c = context.container
        // With Prism not running the player is reached a moment later, so the broadcast is held until the music has been
        // handed over (as the widgets' is). Android gives a receiver about ten seconds.
        val pending = goAsync()
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        var finished = false
        fun finish() { if (!finished) { finished = true; pending?.finish() } }
        handler.postDelayed(::finish, 9_000)
        DoorLists.play(c, context.applicationContext, id, row) { c.player.afterPending { handler.post(::finish) } }
    }

    companion object {
        const val ACTION = "com.prism.music.family.PLAY"
        const val ID = "id"
        const val ROW = "row"

        /** The thing a tap names and the row it was tapped in; null for anything else. */
        internal fun read(intent: Intent): Pair<String, String>? {
            if (intent.action != ACTION) return null
            val id = intent.data?.getQueryParameter(ID) ?: return null
            return id to intent.data?.getQueryParameter(ROW).orEmpty()
        }
    }
}
