package com.prism.music

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.prism.music.data.lastfm.LastFm
import com.prism.music.sync.LookKinds
import com.prism.music.sync.OnceSettings
import com.prism.music.sync.control.PendingSyncControl
import com.prism.music.sync.control.SyncPeer
import com.prism.music.sync.once.OnceOffers
import com.prism.music.sync.once.OnceResult
import com.prism.music.sync.once.OnceSender
import com.prism.music.ui.screens.SettingsIndex
import com.prism.music.ui.screens.settings.LAST_FM
import com.prism.music.ui.screens.settings.OnceContent
import com.prism.music.ui.screens.settings.OnceTags
import com.prism.music.ui.screens.settings.SettingsPageId
import com.prism.music.ui.screens.settings.SettingsTags
import com.prism.music.ui.screens.settings.onceLines
import com.prism.music.ui.screens.settings.onceTitle
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * I378 on the phone: which settings "Copy the rest of my settings once" may send, the Last.fm connection handed over,
 * the sheet (nothing ticked, Send off until something is, who would be replaced, how it went) and its row in Settings →
 * Sync. Made-up names and keys only.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h4000dp-xhdpi", application = android.app.Application::class)
class OncePhoneTest : ListeningPageHarness(SettingsPageId.SPEAKERS_TVS_BROWSER) {
    private val pc = SyncPeer("pc-1", "Prism on DESK")

    // ---------------------------------------------------------------- What may go

    /**
     * The whole list of what may be sent, written out: a setting added to [LookKinds.PER_DEVICE] fails here until
     * someone decides whether it may leave the phone, and a name added to the list has to be added here too.
     */
    @Test fun theSettingsThatMayBeSentAreExactlyThese() {
        assertEquals(
            setOf(
                "performance_mode", "audio_diagnostics", "eq", "offline_gb", "sing_cache_mb", "smart_downloads", "download_likes", "download_quality",
                "lossless_local", "own_lossy_files", "history_paused_until", "library_view", "library_views", "library_subtitles",
                "library_start_tab", "library_tiles", "library_playlists_first", "library_hidden_tabs", "library_folders_last",
            ),
            OnceSettings.SENT.keys,
        )
        assertEquals(setOf("sync_look_settings", "playlist_mirror", "queue_locked", "handoff_available", "web_remote", "app_volume", "offline_mode", "live_view", "party_delays"), OnceSettings.KEPT)
        assertEquals("every per-device setting is in SENT or in KEPT", LookKinds.PER_DEVICE, OnceSettings.SENT.keys + OnceSettings.KEPT)
        assertTrue((OnceSettings.SENT.keys intersect OnceSettings.KEPT).isEmpty())
        // Nothing that looks like an account, a key, a folder, an address or a device.
        val no = listOf("cookie", "token", "account", "session", "secret", "key", "folder_uri", "uri", "path", "address", "host", "device", "user", "lastfm", "spotify", "discord")
        assertEquals(emptyList<String>(), OnceSettings.SENT.keys.filter { n -> no.any { it in n } })
    }

    @Test fun eachOnesKindIsTheOneItsStoredWith() {
        val text = File("src/main/java/com/prism/music/data/prefs/Settings.kt").readText()
        val letter = mapOf("boolean" to "b", "int" to "i", "long" to "l", "float" to "f", "double" to "d", "string" to "s", "stringSet" to "S")
        val declared = Regex("""(\w+?)PreferencesKey\("(\w+)"\)""").findAll(text).associate { it.groupValues[2] to letter[it.groupValues[1]] }
        assertEquals(OnceSettings.SENT.toSortedMap(), OnceSettings.SENT.keys.associateWith { declared[it] }.toSortedMap())
    }

    @Test fun onlyTheListedOnesSetHereAreSentAndNoAccountEver() = runBlocking {
        container.settings.editNow { p ->
            p[stringPreferencesKey("eq")] = "{}"; p[floatPreferencesKey("offline_gb")] = 8f; p[booleanPreferencesKey("library_subtitles")] = false
            for (n in OnceSettings.KEPT) when (n) {
                "app_volume" -> p[floatPreferencesKey(n)] = 0.5f
                "party_delays" -> p[stringPreferencesKey(n)] = "made-up earbuds=120"
                else -> p[booleanPreferencesKey(n)] = true
            }
            p[stringPreferencesKey("cookie")] = "SAPISID=made-up"; p[stringPreferencesKey("account_name")] = "Made-up Name"
            p[intPreferencesKey("accent")] = 7
            // One added later, that nobody decided about.
            p[stringPreferencesKey("a_new_setting")] = "x"
        }
        assertEquals(mapOf("eq" to "s:{}", "offline_gb" to "f:8.0", "library_subtitles" to "b:false"), OnceSettings.of(container.settings))
    }

    @Test fun whatComesInIsCheckedLikeARestore() = runBlocking {
        val before = mapOf("accent" to null, "cookie" to null, "web_remote" to null, "library_tiles" to null)
        val n = OnceSettings.put(
            container.settings,
            mapOf(
                "offline_gb" to "f:8.0", "smart_downloads" to "b:true",
                // Not a float, not its kind, no kind at all, too long.
                "sing_cache_mb" to "i:lots", "library_view" to "i:3", "eq" to "", "library_tiles" to "s:" + "x".repeat(200_000),
                // Known here, but never part of this; and one this Prism doesn't know.
                "accent" to "i:7", "cookie" to "s:SAPISID=made-up", "web_remote" to "b:true", "from_a_newer_prism" to "b:true",
            ),
        )
        assertEquals(2, n)
        val now = container.settings.prefsLatest().asMap().entries.associate { it.key.name to it.value }
        assertEquals(8f, now["offline_gb"])
        assertEquals(true, now["smart_downloads"])
        for (k in before.keys + listOf("sing_cache_mb", "library_view", "eq", "from_a_newer_prism")) assertFalse(k, k in now)
        assertEquals(0, OnceSettings.put(container.settings, emptyMap()))
    }

    /** Each value is held to what the settings screens offer; one out of place is left out and the rest goes on. */
    @Test fun aValueNoScreenCouldMakeIsLeftOut() = runBlocking {
        val now = System.currentTimeMillis()
        val hour = 3_600_000L
        val flat = List(10) { 0f }
        fun eq(bands: List<Any> = flat, rest: String = "") = """s:{"enabled":true,"bands":$bands$rest}"""
        val bad = mapOf(
            "offline_gb" to listOf("f:NaN", "f:Infinity", "f:-1.0", "f:0.0", "f:1000.0"),
            "sing_cache_mb" to listOf("i:-1", "i:0", "i:255", "i:4097", "i:2147483646"),
            "history_paused_until" to listOf("l:-1", "l:${now + 25 * hour}", "l:${Long.MAX_VALUE - 1}"),
            "eq" to listOf(
                "s:", "s:not json", eq(flat + 0f), eq(flat.drop(1)), eq(flat.drop(1) + 13f), eq(flat.drop(1) + "1e99"), eq(rest = ""","preampDb":6.5"""),
                eq(rest = ""","preampDb":-13"""), eq(rest = ""","bassBoost":1001"""), eq(rest = ""","virtualizer":-1"""), eq(rest = ""","loudnessGainMb":1501"""),
                eq(rest = ""","preset":"${"x".repeat(41)}""""),
            ),
            "download_quality" to listOf("s:", "s:ULTRA"),
            "library_view" to listOf("s:", "s:CAROUSEL"),
            "library_views" to listOf("s:PLAYLISTS", "s:PLAYLISTS=CAROUSEL", "s:SONGS=LIST", "s:PLAYLISTS=LIST|PLAYLISTS=GRID"),
            "library_start_tab" to listOf("s:", "s:TAGS", "s:SETTINGS"),
            "library_tiles" to listOf("s:LIKED,NOPE", "s:LIKED,LIKED", "s:LIKED,"),
            "library_hidden_tabs" to listOf("s:PLAYLISTS", "s:SONGS,NOPE"),
        )
        for ((name, values) in bad) for (v in values) {
            assertEquals("$name $v", 1, OnceSettings.put(container.settings, mapOf(name to v, "smart_downloads" to "b:true")))
            assertFalse("$name $v", container.settings.prefsLatest().asMap().keys.any { it.name == name })
        }
        val good = mapOf(
            "offline_gb" to listOf("f:0.25", "f:50.0"), "sing_cache_mb" to listOf("i:256", "i:4096", "i:${Int.MAX_VALUE}"),
            "history_paused_until" to listOf("l:0", "l:${now - hour}", "l:${now + 24 * hour}", "l:${Long.MAX_VALUE}"),
            "eq" to listOf("s:{}", eq(flat.drop(2) + 12f + -12f, ""","preampDb":-12,"bassBoost":1000,"loudnessGainMb":1500,"preset":"Flat"""")),
            "download_quality" to com.prism.music.data.prefs.DownloadQuality.entries.map { "s:" + it.name },
            "library_view" to listOf("s:GRID", "s:LIST"), "library_views" to listOf("s:", "s:PLAYLISTS=LIST|ALBUMS=GRID|ARTISTS=LIST"),
            "library_start_tab" to listOf("s:PLAYLISTS", "s:DOWNLOADS", "s:LAST"), "library_tiles" to listOf("s:", "s:LIKED,ARTISTS"),
            "library_hidden_tabs" to listOf("s:", "s:DOWNLOADS,SONGS"),
        )
        for ((name, values) in good) for (v in values) assertEquals("$name $v", 1, OnceSettings.put(container.settings, mapOf(name to v)))
    }

    /** Everything set through the app's own setters, at its fullest: all of it goes, and in a small message. */
    @Test fun whatTheScreensStoreAllGoesAndIsSmall() = runBlocking {
        val s = container.settings
        s.setEq(com.prism.music.data.prefs.EqSettings(true, "x".repeat(40), List(10) { -11.987654f }, 1000, 1000, 1500, -11.987654f))
        s.setOfflineGb(50f); s.setDownloadQuality(com.prism.music.data.prefs.DownloadQuality.entries.last()); s.setSingCacheMb(com.prism.music.data.prefs.SING_ROOM_UNLIMITED)
        s.setHistoryPausedUntil(com.prism.music.data.HistoryPause.until(com.prism.music.data.HistoryPause.Choice.DAY, System.currentTimeMillis()))
        s.setLibraryView(com.prism.music.data.prefs.LibraryView.LIST)
        for (t in listOf("PLAYLISTS", "ALBUMS", "ARTISTS")) s.setLibraryTabView(t, com.prism.music.data.prefs.LibraryView.GRID)
        s.setLibraryStartTab("LAST"); s.setLibraryTiles(com.prism.music.data.prefs.LibraryTile.entries)
        s.setLibraryHiddenTabs(setOf("PLAYLISTS", "SONGS", "ALBUMS", "ARTISTS", "HISTORY", "DOWNLOADS"))
        s.editNow { p -> OnceSettings.SENT.filterValues { it == "b" }.keys.forEach { p[booleanPreferencesKey(it)] = true } }
        val all = OnceSettings.of(s)
        assertEquals(OnceSettings.SENT.keys, all.keys)
        val size = kotlinx.serialization.json.Json.encodeToString(all).toByteArray().size
        assertTrue("$size bytes", size < 4 * 1024)
    }

    // ---------------------------------------------------------------- Last.fm's connection

    private fun lastFm(prefsName: String, scope: CoroutineScope, key: String = "k"): LastFm {
        val app = RuntimeEnvironment.getApplication()
        val ctx = object : android.content.ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int) = app.getSharedPreferences(prefsName, mode)
        }
        app.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit().clear().commit()
        val http = OkHttpClient.Builder().addInterceptor { throw java.io.IOException("offline (test)") }.build()
        return LastFm(ctx, http, scope, apiKey = key, apiSecret = "s")
    }

    @Test fun aConnectionHandedOverIsKeptAndAnotherUsersWaitingScrobblesGo() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val there = lastFm("once-there", scope)
            val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("once-there", Context.MODE_PRIVATE)
            assertNull(there.sessionKey())
            assertTrue(there.adopt("mina", "made-up-session-0001"))
            assertEquals("mina", there.user.value)
            assertEquals("made-up-session-0001", there.sessionKey())
            // What can't be a name and a key changes nothing.
            for ((u, k) in listOf("" to "made-up-session-0002", "noah" to "", "noah" to "short", "noah" to "made up session 0002", "noah" to "x".repeat(500))) assertFalse(there.adopt(u, k))
            assertEquals("mina", there.user.value)
            assertEquals("made-up-session-0001", there.sessionKey())
            // The same listener again keeps what waits; another's goes.
            prefs.edit().putString("queue", "[]x").commit()
            assertTrue(there.adopt("Mina", "made-up-session-0003"))
            assertEquals("[]x", prefs.getString("queue", null))
            assertTrue(there.adopt("noah", "made-up-session-0004"))
            assertNotEquals("[]x", prefs.getString("queue", null))
            there.signOut()
            assertNull(there.sessionKey())
            // The tag tells two Last.fm apps apart and isn't the key.
            assertNotEquals(there.appTag, lastFm("once-other", scope, key = "another").appTag)
            assertFalse(there.appTag == "k")
            assertNull(lastFm("once-none", scope, key = "").appTag)
        } finally { scope.cancel() }
    }

    // ---------------------------------------------------------------- The sheet

    private val yes = ArrayList<Triple<Boolean, Boolean, Boolean>>()
    private var shown by mutableStateOf<OnceOffers.State>(OnceOffers.State.Hidden)
    private fun sheet(state: OnceOffers.State) {
        shown = state
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(LocalContainer provides container) {
                PrismTheme(stored, artworkColor = null) {
                    androidx.compose.foundation.layout.Column { OnceContent(shown, { a, b, c -> yes += Triple(a, b, c) }, {}) }
                }
            }
        }
        compose.waitForIdle()
    }

    @Test fun nothingIsTickedAndSendWaitsForATick() {
        sheet(OnceOffers.State.Ask(pc, OnceOffers.LastFmLine("mina", null), OnceOffers.SpotifyLine(true, null), 3))
        val titles = listOf(LAST_FM, tr(R.string.spotify), tr(R.string.once_settings))
        for (t in titles) { assertEquals(SettingsTags.ROW_SWITCH, typeOf(t)); row(t).assertIsOff() }
        compose.onNodeWithTag(OnceTags.SEND).assertIsNotEnabled()
        assertEquals("mina", valueOf(LAST_FM))
        tap(tr(R.string.once_settings))
        compose.onNodeWithTag(OnceTags.SEND).assertIsEnabled().performClick()
        tap(LAST_FM)
        compose.onNodeWithTag(OnceTags.SEND).performClick()
        assertEquals(listOf(Triple(false, false, true), Triple(true, false, true)), yes)
        // The explanations are behind ⓘ, never on the sheet.
        for (id in listOf(R.string.once_lastfm_info, R.string.once_spotify_info_app, R.string.once_settings_info)) {
            assertTrue(compose.onAllNodes(hasText(tr(id), substring = true)).fetchSemanticsNodes().isEmpty())
        }
    }

    @Test fun onlyWhatThePhoneIsSignedInToIsListedAndReplacingIsSaid() {
        sheet(OnceOffers.State.Ask(pc, OnceOffers.LastFmLine("mina", "noah"), null, 0))
        assertEquals(tr(R.string.once_replaces, "noah"), valueOf(LAST_FM))
        assertFalse(hasRow(tr(R.string.spotify)))
        assertFalse(hasRow(tr(R.string.once_settings)))
        assertEquals(tr(R.string.once_title, pc.name, LAST_FM), onceTitle(shown))
        // Connected there already: said, and nothing to turn on.
        shown = OnceOffers.State.Ask(pc, OnceOffers.LastFmLine("mina", "Mina"), OnceOffers.SpotifyLine(false, ""), 0)
        compose.waitForIdle()
        for (t in listOf(LAST_FM, tr(R.string.spotify))) { assertEquals(tr(R.string.once_already), valueOf(t)); row(t).assertIsNotEnabled() }
        compose.onNode(hasText(tr(R.string.once_nothing))).assertExists()
        assertEquals(tr(R.string.once_title_settings, pc.name), onceTitle(shown))
    }

    /** The question counts as asked when the sheet is drawn, not when it was found. */
    @Test fun theQuestionCountsAsAskedOnceItIsOnTheScreen() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pairings = com.prism.music.sync.control.MemorySyncPairings().apply { pair(pc.id, "aa"); mark(pc) }
            val store = com.prism.music.core.MemoryStore()
            val about = """{"once":"ok","about":{"settings":true}}""".toByteArray()
            val sender = OnceSender(pairings, { com.prism.music.sync.SyncTransport { _, _ -> about } })
            val once = OnceOffers(store, pairings, sender, { OnceOffers.Mine() }, { mapOf("eq" to "s:{}") }, scope)
            once.paired(pc)
            once.open(pc)
            compose.waitUntil(5_000) { once.state.value is OnceOffers.State.Ask }
            fun waiting() = store.getString(OnceOffers.KEY + pc.id)!!.startsWith(OnceOffers.WAITING)
            assertTrue(waiting())
            compose.setContent {
                androidx.compose.runtime.CompositionLocalProvider(LocalContainer provides container) {
                    PrismTheme(stored, artworkColor = null) { com.prism.music.ui.screens.settings.OnceSheet(once) }
                }
            }
            compose.waitUntil(5_000) { !waiting() }
            assertEquals(OnceOffers.ASKED, store.getString(OnceOffers.KEY + pc.id))
        } finally { scope.cancel() }
    }

    @Test fun theTitleAsksAboutBoth() {
        val t = onceTitle(OnceOffers.State.Ask(pc, OnceOffers.LastFmLine("mina", null), OnceOffers.SpotifyLine(true, null), 3))
        assertEquals("Connect Prism on DESK to Last.fm and Spotify too?", t)
    }

    @Test fun howItWentIsSaidWithTheCount() {
        fun lines(sent: OnceSender.Sent) = onceLines(OnceOffers.State.Told(pc, sent))
        assertEquals(
            listOf("Last.fm is connected on Prism on DESK.", "Prism on DESK now asks you to sign in to Spotify.", "Settings copied to Prism on DESK: 12"),
            lines(OnceSender.Sent(OnceResult.DONE, OnceResult.DONE, 12)),
        )
        assertEquals(listOf("Last.fm wasn't set up on Prism on DESK. Try again."), lines(OnceSender.Sent(lastFm = OnceResult.TAKEN)))
        assertEquals(listOf(tr(R.string.once_old, pc.name)), lines(OnceSender.Sent(problem = OnceSender.Can.Old)))
        assertEquals(listOf(tr(R.string.couldn_t_reach_is_prism_open, pc.name)), lines(OnceSender.Sent(problem = OnceSender.Can.Unreached)))
        sheet(OnceOffers.State.Told(pc, OnceSender.Sent(settings = 4)))
        compose.onNode(hasText("Settings copied to Prism on DESK: 4")).assertExists()
        compose.onNodeWithTag(OnceTags.DONE).assertExists()
    }

    // ---------------------------------------------------------------- Settings → Sync, and the pairing

    private fun pair() {
        container.handoff.savePairing(pc.id, pc.name, "ab".repeat(32))
        container.handoff.syncSetup.paired(pc)
    }

    @Test fun theRowIsInEachDevicesPlaceAndInSearch() {
        container.sync = PendingSyncControl(container.handoff.syncPairings)
        pair()
        show()
        tap(tr(R.string.device_sync_devices))
        compose.onNode(hasText(tr(R.string.once_row)) and hasTestTag(SettingsTags.ROW_LINK)).performScrollTo().performClick()
        compose.waitUntil(10_000) { container.once.state.value.let { it is OnceOffers.State.Looking || it is OnceOffers.State.Told } }
        container.once.dismiss()
        assertTrue(SettingsIndex.search("last.fm computer").any { it.title == tr(R.string.once_row) })
    }

    @Test fun aPairedComputerIsToBeAskedAboutAndForgettingClearsThat() {
        container.sync = PendingSyncControl(container.handoff.syncPairings)
        pair()
        val store = container.handoff.pairingStore
        assertTrue(store.getString(OnceOffers.KEY + pc.id)!!.startsWith(OnceOffers.WAITING))
        // It isn't taken for a pairing, and nothing is asked before a sync has reached the computer.
        assertEquals(listOf(pc), container.handoff.syncPairings.peers.value)
        assertEquals(OnceOffers.State.Hidden, container.once.state.value)
        container.handoff.forget(pc.id)
        assertNull(store.getString(OnceOffers.KEY + pc.id))
    }
}
