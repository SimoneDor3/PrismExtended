package desktop.sync

import com.prism.music.data.prefs.SettingsRepository
import com.prism.music.sync.OnceSettings
import com.prism.music.sync.control.SyncPeer
import com.prism.music.sync.once.OnceAbout
import com.prism.music.sync.once.OnceLastFm
import com.prism.music.sync.once.OnceResult
import com.prism.music.sync.once.OnceSpotify
import com.prism.music.sync.once.OnceTaker
import desktop.services.DesktopLastFm
import desktop.spotify.DesktopSpotify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

/**
 * What a paired phone hands this computer once, on the listener's yes there (I378): its Last.fm connection, kept where
 * this computer keeps its own (sealed, desktop.services.SealedPrefs); that it uses Spotify, for which this computer offers
 * its own sign-in; and the settings sync keeps on each device. [note] says here what came (desktop.ui.sync.OnceOverlay).
 */
class OnceHere(
    private val lastFm: DesktopLastFm?,
    private val spotify: DesktopSpotify?,
    private val settings: SettingsRepository,
) : OnceTaker {
    /** What the phone [from] just set up here; each part null when it didn't come. */
    data class Note(val from: String, val lastFm: String? = null, val spotify: DesktopSpotify.PhoneOffer? = null, val settings: Int? = null)

    private val _note = MutableStateFlow<Note?>(null)
    val note: StateFlow<Note?> = _note.asStateFlow()

    fun dismiss() { _note.value = null }

    /** The card's "Sign in": Settings → Accounts & sharing → Spotify opens, with the phone's Client ID filled in. */
    fun openSpotify() {
        _note.getAndUpdate { null }?.spotify?.let { spotify?.openFor(it) }
    }

    private fun add(from: SyncPeer, change: (Note) -> Note) {
        _note.update { now -> change(now?.takeIf { it.from == from.name } ?: Note(from.name)) }
    }

    override fun about() = OnceAbout(
        lastFmApp = lastFm?.client?.appTag,
        lastFmUser = lastFm?.client?.user?.value,
        spotifyApp = spotify != null,
        spotifyWeb = spotify?.canSignIn == true,
        spotifyUser = spotify?.takeIf { it.connected }?.let { it.store.userName.orEmpty() },
        settings = true,
    )

    override suspend fun lastFm(from: SyncPeer, sent: OnceLastFm): OnceResult {
        val service = lastFm ?: return OnceResult.NO
        if (sent.app != service.client.appTag) return OnceResult.NO
        val here = service.client.user.value
        // Someone is connected here whom the listener wasn't told about: theirs stays.
        if (here != null && !here.equals(sent.user, ignoreCase = true) && !here.equals(sent.over, ignoreCase = true)) return OnceResult.TAKEN
        if (!service.adopt(sent.user, sent.key)) return OnceResult.NO
        add(from) { it.copy(lastFm = sent.user) }
        return OnceResult.DONE
    }

    override suspend fun spotify(from: SyncPeer, sent: OnceSpotify): OnceResult {
        val service = spotify ?: return OnceResult.NO
        if (service.connected) return OnceResult.TAKEN
        val offer = service.phoneOffer(sent.clientId) ?: return OnceResult.NO
        add(from) { it.copy(spotify = offer) }
        return OnceResult.DONE
    }

    override suspend fun settings(from: SyncPeer, sent: Map<String, String>): Int =
        OnceSettings.put(settings, sent).also { n -> if (n > 0) add(from) { it.copy(settings = n) } }
}
