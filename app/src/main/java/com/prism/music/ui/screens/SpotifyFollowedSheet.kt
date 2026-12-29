package com.prism.music.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.spotify.SpotifyPlaylist
import com.prism.music.data.spotify.SpotifyPlaylists
import com.prism.music.tr
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Routes
import com.prism.music.ui.components.ActionGroup
import com.prism.music.ui.components.ActionHeader
import com.prism.music.ui.components.ActionItem
import com.prism.music.ui.components.ActionSheet
import com.prism.music.ui.components.runAction
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismIcons
import kotlinx.coroutines.launch

/**
 * A followed or saved Spotify playlist tapped in Library (1.8.1): Spotify doesn't share its songs with a developer app,
 * so the sheet says so in one line and gives the two ways to bring it: a copy of your own in Spotify (which "Your
 * playlists" then mirrors; "Refresh now" reads the list again at once), or TuneMyMusic through Library → Import
 * playlists. "Open in Spotify" hands the playlist's link to the Spotify app.
 */
@Composable
fun SpotifyFollowedSheet(p: SpotifyPlaylist, onDismiss: () -> Unit) {
    val c = LocalContainer.current
    val nav = LocalNavigator.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var refreshing by remember { mutableStateOf(false) }
    var refreshed by remember { mutableStateOf(false) }
    // With the sign-in on Spotify's page (1.8.7.5) its songs can be read: one action brings it in as a Prism playlist.
    if (c.spotify.canBringFollowed) {
        // From the app, not this sheet: opened again while it's being read, it still says so.
        val bringingNow by c.spotify.followedBringing.collectAsState()
        val bringing = p.id in bringingNow
        var failed by remember { mutableStateOf(false) }
        ActionSheet(p.image, onDismiss) { close ->
            ActionHeader(p.image, p.name, p.ownerName.ifBlank { null }, placeholderIcon = PrismIcons.QueueMusic)
            Text(tr(R.string.spot_session_followed_why), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(horizontal = 20.dp))
            ActionGroup(null, listOf(
                ActionItem(
                    PrismIcons.PlaylistAdd, tr(R.string.spot_session_bring), keepOpen = true,
                    value = when { bringing -> tr(R.string.spot_session_bringing); failed -> tr(R.string.spot_session_bring_failed); else -> null },
                ) {
                    if (!bringing) {
                        failed = false
                        // In the app's scope: closing the sheet doesn't stop a playlist half read.
                        c.scope.launch(kotlinx.coroutines.Dispatchers.Main) {
                            val made = c.spotify.bringFollowed(p.id)
                            if (made != null) close {} else failed = true
                        }
                    }
                },
                ActionItem(PrismIcons.OpenInNew, tr(R.string.spot_open_in_spotify)) {
                    val view = Intent(Intent.ACTION_VIEW, Uri.parse(SpotifyPlaylists.openLink(p.id)))
                    runCatching { context.startActivity(view) }.onFailure { runCatching { context.startActivity(view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
                },
            )) { runAction(it, close) }
            ActionGroup(null, listOf(
                ActionItem(PrismIcons.PlaylistRemove, tr(R.string.spot_hide_from_library)) { c.spotify.hideFollowed(p.id) },
            )) { runAction(it, close) }
        }
        return
    }
    ActionSheet(p.image, onDismiss) { close ->
        ActionHeader(p.image, p.name, p.ownerName.ifBlank { null }, placeholderIcon = PrismIcons.QueueMusic)
        Text(tr(R.string.spot_followed_why), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(horizontal = 20.dp))
        Spacer(Modifier.height(8.dp))
        Text(
            tr(R.string.spot_followed_steps), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 20.dp),
        )
        ActionGroup(null, listOf(
            ActionItem(PrismIcons.OpenInNew, tr(R.string.spot_open_in_spotify)) {
                val view = Intent(Intent.ACTION_VIEW, Uri.parse(SpotifyPlaylists.openLink(p.id)))
                runCatching { context.startActivity(view) }.onFailure { runCatching { context.startActivity(view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
            },
            ActionItem(
                PrismIcons.Sync, tr(R.string.spot_refresh_now), keepOpen = true,
                value = when { refreshing -> tr(R.string.spot_refreshing); refreshed == true -> tr(R.string.spot_refreshed); refreshed == false -> tr(R.string.spot_session_bring_failed); else -> null },
            ) {
                if (!refreshing) {
                    refreshing = true
                    scope.launch { refreshed = c.spotify.refreshPlaylistsNow().await(); refreshing = false }
                }
            },
        )) { runAction(it, close) }
        Spacer(Modifier.height(14.dp))
        Text(
            tr(R.string.spot_followed_tunemymusic), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 20.dp),
        )
        ActionGroup(null, listOf(
            ActionItem(PrismIcons.PlaylistAdd, tr(R.string.import_playlists)) { nav.go(Routes.IMPORT) },
        )) { runAction(it, close) }
        ActionGroup(null, listOf(
            ActionItem(PrismIcons.PlaylistRemove, tr(R.string.spot_hide_from_library)) { c.spotify.hideFollowed(p.id) },
        )) { runAction(it, close) }
    }
}
