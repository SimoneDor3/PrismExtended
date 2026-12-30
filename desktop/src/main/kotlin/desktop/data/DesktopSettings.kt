package desktop.data

import android.content.Context
import androidx.datastore.preferences.DesktopDataStores
import com.prism.music.data.prefs.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import androidx.datastore.preferences.core.booleanPreferencesKey
import java.io.File

/**
 * Prism's settings on this computer: the phone's own model (Settings.kt: AppSettings, its groups, the key names,
 * SettingsRepository), in the phone's DataStore file (`datastore/prism_settings.preferences_pb` in the data folder).
 * So a Look or a backup's settings move between the phone and the computer as they are, and values the desktop doesn't
 * use yet are kept. The YouTube sign-in is not in that file: it stays sealed in `sign-in.bin` (desktop.signin.SignInStore)
 * and is held in memory only.
 */
object DesktopSettings {
    /** The store's name, the phone's (Settings.kt: `preferencesDataStore("prism_settings")`). */
    const val STORE = "prism_settings"

    /**
     * A [Context] rooted at [dataDir] (for DataStore) whose SharedPreferences persist in `<dataDir>/prefs/<name>.json`
     * so synchronous flags like [com.prism.music.data.OfflineMode] survive restarts before DataStore finishes loading.
     */
    fun prefsContext(dataDir: File = DesktopPaths.dataDir): Context {
        val prefs = android.content.FilePrefsContext.shared(File(dataDir, "prefs"))
        return object : Context(dataDir) {
            override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences =
                prefs.getSharedPreferences(name, mode)
        }
    }

    /**
     * Reads the persisted Offline mode flag synchronously at cold start (before any network client or DataStore read)
     * and mirrors it into [com.prism.music.data.OfflineMode.active].
     */
    fun initOfflineMode(dataDir: File = DesktopPaths.dataDir): Boolean =
        com.prism.music.data.OfflineMode.saved(prefsContext(dataDir)).also {
            com.prism.music.data.OfflineMode.active = it
        }

    /** The settings in [dataDir] (the data folder, [DesktopPaths]). Writes run in [scope], one at a time. */
    fun open(
        dataDir: File = DesktopPaths.dataDir,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    ): SettingsRepository {
        desktop.app.DesktopDefaults.install()
        initOfflineMode(dataDir)
        return SettingsRepository(prefsContext(dataDir), scope)
    }

    /** The settings' file in [dataDir]. */
    fun file(dataDir: File = DesktopPaths.dataDir): File = DesktopDataStores.fileOf(dataDir, STORE)

    /**
     * The desktop's own choices, in the same file under `desktop_` names (the phone ignores them). "Keep playing in the
     * tray" is one: the phone's "stop when swiped away" means something else (on the phone, off keeps playing), so it
     * keeps its own meaning and stays the phone's.
     */
    val keepPlayingInTray = booleanPreferencesKey("desktop_keep_playing_in_tray")
    /** 1.9.1 (owner, 2026-12-20): with the main window minimized or in the tray, no Canvas is looked up or downloaded. Off by default. */
    val pauseCanvasHidden = booleanPreferencesKey("desktop_pause_canvas_hidden")
    /** #895: the full player's side panel (Up next, Related, About) was put away with its button. */
    val queuePanelHidden = booleanPreferencesKey("desktop_queue_panel_hidden")
}

/** Closing the main window keeps Prism playing in the tray (off by default: closing quits). */
val SettingsRepository.keepPlayingInTray: Boolean get() = prefsNow.value[DesktopSettings.keepPlayingInTray] == true

/** Writes "Keep playing in the tray" (waits for it to land). */
fun SettingsRepository.setKeepPlayingInTray(on: Boolean) = runBlocking { editNow { it[DesktopSettings.keepPlayingInTray] = on } }

/** The full player's side panel is put away (shown until its button is used). */
val SettingsRepository.queuePanelHidden: Boolean get() = prefsNow.value[DesktopSettings.queuePanelHidden] == true

/** Remembers that the side panel is put away or back. */
fun SettingsRepository.setQueuePanelHidden(hidden: Boolean) = runBlocking { editNow { it[DesktopSettings.queuePanelHidden] = hidden } }

/** Writes "Pause Canvas while hidden" (waits for it to land). */
fun SettingsRepository.setPauseCanvasHidden(on: Boolean) = runBlocking { editNow { it[DesktopSettings.pauseCanvasHidden] = on } }
