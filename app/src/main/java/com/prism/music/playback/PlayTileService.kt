package com.prism.music.playback

import com.prism.music.tr
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.prism.music.PrismActivity
import com.prism.music.R
import com.prism.music.container
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * The "Prism" Quick Settings tile (1.7.8, Reddit): play or pause what Prism has lined up, with the song under its
 * name; lit while it plays. With nothing lined up a tap plays on from the saved queue, or opens Prism without one.
 * Holding it opens Prism too (Android's tile long press, PrismActivity's QS_TILE_PREFERENCES filter).
 */
open class PlayTileService : TileService() {
    private val scope = CoroutineScope(Dispatchers.Main)
    private var following: Job? = null

    /** The panel is open: the tile follows the player until it closes. */
    override fun onStartListening() {
        refresh()
        val pc = applicationContext.container.player
        following?.cancel()
        following = scope.launch { combine(pc.isPlaying, pc.currentSong) { _, _ -> }.collect { refresh() } }
    }

    override fun onStopListening() {
        following?.cancel()
        following = null
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        val pc = applicationContext.container.player
        val ready = pc.player?.let { it.mediaItemCount > 0 } == true
        if (ready) {
            pc.togglePlay()
            // The state lands a moment later; the tile follows it then ([onStartListening]), this is a first guess.
            qsTile?.apply { state = if (state == Tile.STATE_ACTIVE) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE; updateTile() }
            return
        }
        // I412 (#868): after hours idle the player is gone or empty, while the last queue is still saved; resume it
        // instead of opening PrismActivity (and asking to unlock). Open the app only when nothing is saved.
        val saved = savedResumption(applicationContext)
        if (saved != null) {
            pc.resumeSaved(saved)
            qsTile?.apply {
                state = Tile.STATE_ACTIVE
                if (Build.VERSION.SDK_INT >= 29) subtitle = saved.songs[saved.index].title
                updateTile()
            }
            return
        }
        launchApp(Intent(this, PrismActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    internal open fun launchApp(intent: Intent) {
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun refresh() {
        val tile = qsTile ?: return
        val pc = applicationContext.container.player
        val song = pc.currentSong.value?.takeIf { pc.player != null }
        val playing = song != null && pc.isPlaying.value
        tile.label = tr(R.string.app_name)
        tile.state = if (playing) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.icon = Icon.createWithResource(this, if (playing) R.drawable.ic_w_pause else R.drawable.ic_w_play)
        if (Build.VERSION.SDK_INT >= 29) tile.subtitle = song?.title ?: tr(R.string.widget_open)
        tile.contentDescription = song?.let { "${tr(if (playing) R.string.widget_pause else R.string.widget_play)} ${it.title}" } ?: tr(R.string.widget_open)
        tile.updateTile()
    }
}
