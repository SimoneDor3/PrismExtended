package com.prism.music.family

import android.app.Application
import android.app.PendingIntent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.offline.Download
import com.prism.family.FamilyDoor
import com.prism.music.AppContainer
import com.prism.music.R
import com.prism.music.TestHooks
import com.prism.music.closeAfterTest
import com.prism.music.data.LibrarySearch
import com.prism.music.data.SavedAlbum
import com.prism.music.data.local.LocalMusic
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.download.DownloadInfo
import com.prism.music.tr
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities

/** The family door's rows, actions, search and single items ([DoorLists]), and their taps. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DoorListsTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val made = lazy { AppContainer(app) }
    private val c by made
    private val asked = java.util.Collections.synchronizedList(mutableListOf<String>())

    @Before fun start() {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        TestHooks.network = okhttp3.Interceptor { chain ->
            asked += chain.request().url.toString()
            throw java.io.IOException("no network in this test")
        }
        DoorLists.waitMs = 10_000
    }

    @After fun close() {
        if (made.isInitialized()) c.network.setOfflineMode(false)
        DoorLists.waitMs = 350
        TestHooks.network = null
        made.closeAfterTest()
    }

    private fun song(id: String, title: String = "Song $id", artist: String = "Someone") =
        Song(id, title, listOf(ArtistRef(artist)), durationSec = 200)

    private fun keep(song: Song, liked: Boolean = false, played: Long = 0) = runBlocking {
        c.db.songs().put(song) { it.copy(liked = liked, likedAt = if (liked) 1 else 0, lastPlayed = played) }
        // The list the app shows follows the database a moment later.
        if (liked) withTimeout(10_000) { c.library.likedShown.first { list -> list.any { it.id == song.id } } }
    }

    private var downloadsRead = false

    private fun downloaded(vararg songs: Song) {
        // The first touch reads the saved downloads in the background: let that finish, or it lands on top of these.
        c.downloads
        if (!downloadsRead) {
            Thread.sleep(1_500)
            shadowOf(Looper.getMainLooper()).idle()
            downloadsRead = true
        }
        // Newest first.
        val map = songs.withIndex().associate { (i, s) -> s.id to DownloadInfo(s, Download.STATE_COMPLETED, 100f, 1L, addedAt = 10_000L - i) }
        for (name in listOf("_media", "_downloads")) {
            val field = c.downloads.javaClass.getDeclaredField(name).apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            (field.get(c.downloads) as MutableStateFlow<Map<String, DownloadInfo>>).value = map
        }
    }

    private fun mix(id: String, title: String, songs: List<Song>) = runBlocking {
        c.forYou.saveMix(id, title, "A mix", emptyList(), 0, songs)
        withTimeout(10_000) { c.forYou.mixes.first { list -> list.orEmpty().any { it.id == id } } }
    }

    @Suppress("DEPRECATION")
    private fun Bundle.list(key: String): List<Bundle> = getParcelableArrayList<Bundle>(key).orEmpty()
    private fun rows() = DoorLists.shelf(c)!!.list(FamilyDoor.ROWS)
    private fun row(id: String) = rows().firstOrNull { it.getString(FamilyDoor.ID) == id }?.list(FamilyDoor.ITEMS).orEmpty()
    private fun find(words: String) = DoorLists.find(c, words)!!.list(FamilyDoor.ITEMS)
    private fun List<Bundle>.ids() = map { it.getString(FamilyDoor.ID) }
    private fun List<Bundle>.titles() = map { it.getString(FamilyDoor.TITLE) }

    @Suppress("DEPRECATION")
    private fun Bundle.tap(): PendingIntent = getParcelable(FamilyDoor.TAP)!!

    private fun fill(): String {
        keep(song("recent000001", "Recent one"), played = 100)
        val list = c.prismLibrary.create("Road trip", listOf(song("inlist00001")))
        c.prismLibrary.saveAlbum(SavedAlbum("MPREalbum1", "Blue Album", "Someone", savedAt = 1))
        mix("daily1", "Daily Mix 1", listOf(song("mixsong0001")))
        downloaded(song("down0000001", "Kept one"))
        return list
    }

    @Test fun rowsComeInOrderAndEmptyOnesAreLeftOut() {
        assertEquals(emptyList<String>(), rows().ids())
        val list = fill()
        assertEquals(listOf("recent", "foryou", "playlists", "albums", "downloads"), rows().ids())
        assertEquals(
            listOf(tr(R.string.recently_played), tr(R.string.made_for_you), tr(R.string.playlists), tr(R.string.albums), tr(R.string.downloads)),
            rows().titles(),
        )
        assertEquals(listOf("song:recent000001"), row("recent").ids())
        assertEquals(listOf("mix:daily1"), row("foryou").ids())
        assertEquals("playlist", row("foryou").single().getString(FamilyDoor.KIND))
        assertEquals(listOf("playlist:$list"), row("playlists").ids())
        assertEquals(listOf("album:MPREalbum1"), row("albums").ids())
        assertEquals("Someone", row("albums").single().getString(FamilyDoor.SUBTITLE))
        assertEquals(listOf("song:down0000001"), row("downloads").ids())
        rows().flatMap { it.list(FamilyDoor.ITEMS) }.forEach {
            assertTrue(it.getString(FamilyDoor.PICTURE)!!.startsWith("content://"))
        }
        assertEquals("the door never asks the network", emptyList<String>(), asked.toList())
    }

    @Test fun aRowHoldsTwelveAndLongWordsAreCut() {
        repeat(20) { keep(song("many%07d".format(it), "x".repeat(500), "y".repeat(500)), played = 100L + it) }
        val recent = row("recent")
        assertEquals(FamilyDoor.MAX_ITEMS, recent.size)
        assertEquals("song:many0000019", recent.first().getString(FamilyDoor.ID))
        assertEquals(200, recent.first().getString(FamilyDoor.TITLE)!!.length)
        assertEquals(200, recent.first().getString(FamilyDoor.SUBTITLE)!!.length)
    }

    @Test fun hiddenPlaylistsAreNotListed() {
        val shown = c.prismLibrary.create("Shown", listOf(song("a0000000001")))
        val hidden = c.prismLibrary.create("Hidden", listOf(song("b0000000001")))
        c.library.setHidden(hidden, true)
        assertEquals(listOf("playlist:$shown"), row("playlists").ids())
        assertTrue(find("hidden").isEmpty())
        // Still there for a Home that kept it: hidden isn't deleted.
        assertTrue(DoorLists.item(c, "playlist:$hidden")!!.getBoolean(FamilyDoor.ITEM_FOUND))
    }

    @Test fun offlineOnlyWhatPlaysOffline() {
        keep(song("recent000001"), played = 100)
        keep(song("down0000001", "Kept one"), played = 50)
        c.prismLibrary.create("Held", listOf(song("down0000001")))
        c.prismLibrary.create("Not held", listOf(song("away0000001")))
        mix("daily1", "Daily Mix 1", listOf(song("mixsong0001")))
        downloaded(song("down0000001", "Kept one"))
        c.network.setOfflineMode(true)
        assertEquals(listOf("recent", "playlists", "downloads"), rows().ids())
        assertEquals(listOf("song:down0000001"), row("recent").ids())
        assertEquals(listOf("Held"), row("playlists").titles())
        assertEquals(listOf("song:down0000001"), find("song").ids() + find("kept").ids())
    }

    @Test fun actionsAreTheThreeThatHaveAWayIn() {
        val items = DoorLists.actions(c)!!.list(FamilyDoor.ITEMS)
        assertEquals(listOf("action:likes", "action:name_song", "action:downloads"), items.ids())
        assertEquals(listOf("shuffle", "mic", "download"), items.map { it.getString(FamilyDoor.ICON) })
        assertEquals(listOf("action", "action", "action"), items.map { it.getString(FamilyDoor.KIND) })
        assertEquals(
            listOf(tr(R.string.liked_songs), tr(R.string.widget_recognize_empty), tr(R.string.downloads)), items.titles(),
        )
    }

    @Test fun findMatchesEveryWordWhateverTheCaseAndAccents() {
        keep(song("cafe0000001", "Café del Mar", "Ibiza"), liked = true)
        keep(song("other000001", "Another one"), liked = true)
        assertEquals(listOf("song:cafe0000001"), find("CAFE mar").ids())
        assertEquals(listOf("song:cafe0000001"), find("ibiza café").ids())
        assertTrue(find("cafe nothing").isEmpty())
        assertTrue(find("").isEmpty())
        assertTrue(find("c").isEmpty())
        assertTrue(find("   ").isEmpty())
    }

    @Test fun findPutsTheBestFirstAndKeepsToItsLimits() {
        keep(song("holds000001", "Under the sun"), liked = true)
        keep(song("starts00001", "Sun is up"), liked = true)
        keep(song("artist00001", "Elsewhere", "Sun Band"), liked = true)
        assertEquals(listOf("song:starts00001", "song:holds000001", "song:artist00001"), find("sun").ids())

        repeat(8) {
            keep(song("moon%07d".format(it), "Moon $it"), liked = true)
            c.prismLibrary.create("Moon list $it", listOf(song("moon%07d".format(it))))
            c.prismLibrary.saveAlbum(SavedAlbum("MPREmoon$it", "Moon album $it", "Someone", savedAt = it.toLong()))
        }
        val found = find("moon")
        assertEquals(15, found.size)
        assertEquals(mapOf("song" to 5, "playlist" to 5, "album" to 5), found.groupingBy { it.getString(FamilyDoor.KIND) }.eachCount())
        assertEquals("no doubles", found.size, found.ids().toSet().size)
    }

    /** Audit B4: a big library's index took longer than the door waits, and every ask began it again. */
    @Test fun theLibraryIsIndexedAgainOnlyOnceItChanged() = runBlocking {
        fun entries(vararg titles: String) = LibrarySearch.songEntries(titles.map { song("id$it", it) }, emptyList(), emptyList(), emptyList())
        val first = DoorLists.indexOf(entries("One", "Two"), emptyMap())
        assertSame("the same library, read again", first, DoorLists.indexOf(entries("One", "Two"), emptyMap()))
        val more = DoorLists.indexOf(entries("One", "Two", "Three"), emptyMap())
        assertNotSame(first, more)
        assertEquals(3, more.entries.size)
        assertNotSame("a spelling worked out since", more, DoorLists.indexOf(entries("One", "Two", "Three"), mapOf("One" to "Wan")))
    }

    @Test fun aSongKeptSinceTheLastSearchIsFound() {
        keep(song("first000001", "Lantern one"), liked = true)
        assertEquals(listOf("song:first000001"), find("lantern").ids())
        keep(song("later000001", "Lantern two"), liked = true)
        assertEquals(setOf("song:first000001", "song:later000001"), find("lantern").ids().toSet())
    }

    @Test fun findKeepsAndSendsNothing() {
        keep(song("quiet000001", "Quiet words"), liked = true)
        fun prefs() = java.io.File(app.applicationInfo.dataDir, "shared_prefs").listFiles().orEmpty().joinToString { it.readText() }
        assertEquals(listOf("song:quiet000001"), find("quiet words").ids())
        find("zebrawordsnobodysaved")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("zebrawordsnobodysaved" !in prefs())
        assertEquals(emptyList<String>(), asked.toList())
    }

    @Test fun everyTapIsImmutableAndItsOwn() {
        keep(song("liked000001"), liked = true)
        val list = fill()
        val items = rows().flatMap { it.list(FamilyDoor.ITEMS) } + DoorLists.actions(c)!!.list(FamilyDoor.ITEMS)
        val taps = items.map { it.tap() }
        assertTrue(taps.all { shadowOf(it).flags and PendingIntent.FLAG_IMMUTABLE != 0 })
        assertEquals("one tap each", items.size, taps.map { shadowOf(it).savedIntent.filterHashCode() to shadowOf(it).isActivityIntent }.toSet().size)
        items.zip(taps).forEach { (item, tap) ->
            val id = item.getString(FamilyDoor.ID)!!
            val intent = shadowOf(tap).savedIntent
            if (id == "action:name_song" || id == "action:downloads") {
                assertTrue(shadowOf(tap).isActivityIntent)
                assertEquals(Uri.parse(if (id == "action:downloads") "prism://downloads" else "prism://recognize"), intent.data)
                assertEquals("com.prism.music.PrismActivity", intent.component!!.className)
            } else {
                assertTrue(shadowOf(tap).isBroadcastIntent)
                assertEquals(DoorTapReceiver::class.java.name, intent.component!!.className)
                assertEquals(id, DoorTapReceiver.read(intent)!!.first)
            }
        }
        assertTrue("playlist:$list" in items.ids())
    }

    @Test fun everyIdGivenIsAnsweredWithTheSameTitle() {
        keep(song("liked000001", "Loved"), liked = true)
        keep(song("gonefromrows", "Once played"), played = 1)
        fill()
        val items = rows().flatMap { it.list(FamilyDoor.ITEMS) } + DoorLists.actions(c)!!.list(FamilyDoor.ITEMS) + find("loved")
        items.forEach {
            val again = DoorLists.item(c, it.getString(FamilyDoor.ID)!!)
            assertNotNull(it.getString(FamilyDoor.ID), again)
            assertTrue(again!!.getBoolean(FamilyDoor.ITEM_FOUND))
            assertEquals(it.getString(FamilyDoor.TITLE), again.getString(FamilyDoor.TITLE))
            assertNotNull(again.tap())
        }
        // A song in no row any more is still answered from what the database holds.
        runBlocking { c.db.songs().touch("gonefromrows", 0) }
        assertEquals("Once played", DoorLists.item(c, "song:gonefromrows")!!.getString(FamilyDoor.TITLE))
    }

    @Test fun onlyWhatIsSurelyGoneIsSaidToBeGone() {
        val list = c.prismLibrary.create("Short lived", listOf(song("a0000000001")))
        c.prismLibrary.delete(list)
        assertEquals(false, DoorLists.item(c, "playlist:$list")!!.getBoolean(FamilyDoor.ITEM_FOUND, true))
        // A YouTube playlist, album or song the phone doesn't know may well exist.
        assertNull(DoorLists.item(c, "playlist:PLsomewhere"))
        assertNull(DoorLists.item(c, "album:MPREsomewhere"))
        assertNull(DoorLists.item(c, "song:nowhere0001"))
        assertNull(DoorLists.item(c, "nonsense"))
        assertNull(DoorLists.item(c, "what:ever"))
    }

    @Test fun aRemovedPhoneFileIsGone() {
        fun field(name: String) = LocalMusic::class.java.getDeclaredField(name).apply { isAccessible = true }.get(c.localMusic)
        val kept = song(Song.LOCAL_PREFIX + "1", "Still here")
        @Suppress("UNCHECKED_CAST")
        (field("_tracks") as MutableStateFlow<List<LocalMusic.Track>>).value =
            listOf(LocalMusic.Track(kept, Uri.parse("content://media/external/audio/media/1"), 1, 1, 2000, 1, "audio/mpeg", 1))
        @Suppress("UNCHECKED_CAST")
        (field("_scanned") as MutableStateFlow<Boolean>).value = true
        assertTrue(DoorLists.item(c, "song:${kept.id}")!!.getBoolean(FamilyDoor.ITEM_FOUND))
        assertEquals(false, DoorLists.item(c, "song:${Song.LOCAL_PREFIX}2")!!.getBoolean(FamilyDoor.ITEM_FOUND, true))
    }

    /** Sends a tap to the receiver and waits until what it starts has been handed to the player. */
    private fun handOver(id: String, row: String = "") {
        var done = false
        val job = DoorLists.play(c, app, id, row) { done = true }
        val end = System.currentTimeMillis() + 15_000
        while (!job.isCompleted) {
            check(System.currentTimeMillis() < end) { "$id was never handed over" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(done)
        c.player.refreshForTest()
    }

    private fun withPlayer(check: (ExoPlayer) -> Unit) {
        val player = ExoPlayer.Builder(app).build()
        c.player.testPlayer = player
        try {
            check(player)
        } finally {
            c.player.testPlayer = null
            player.release()
        }
    }

    private fun ExoPlayer.ids() = (0 until mediaItemCount).map { getMediaItemAt(it).mediaId }

    @Test fun aTapPlaysWhatItNames() = withPlayer { player ->
        keep(song("liked000001"), liked = true)
        keep(song("liked000002"), liked = true)
        val list = c.prismLibrary.create("Two", listOf(song("inlist00001"), song("inlist00002")))
        mix("daily1", "Daily Mix 1", listOf(song("mixsong0001"), song("mixsong0002")))
        downloaded(song("down0000001"), song("down0000002"), song("down0000003"))

        handOver("playlist:$list")
        assertEquals(listOf("inlist00001", "inlist00002"), player.ids())
        handOver("action:likes")
        assertEquals(setOf("liked000001", "liked000002"), player.ids().toSet())
        handOver("mix:daily1")
        assertEquals(listOf("mixsong0001", "mixsong0002"), player.ids())
        // A song plays on from its own row.
        handOver("song:down0000002", "downloads")
        assertEquals("down0000002", player.currentMediaItem!!.mediaId)
        assertTrue("down0000003" in player.ids())

        val before = player.ids()
        handOver("song:nowhere0001")
        handOver("playlist:PLsomewhere")
        handOver("what:ever")
        handOver("action:downloads")
        assertEquals("an unknown id does nothing", before, player.ids())
    }

    @Test fun theReceiverTakesOnlyItsOwnTaps() {
        keep(song("liked000001"), liked = true)
        val tap = shadowOf(DoorLists.actions(c)!!.list(FamilyDoor.ITEMS).first().tap()).savedIntent
        assertEquals("action:likes" to "", DoorTapReceiver.read(tap))
        assertNull(DoorTapReceiver.read(android.content.Intent("something.else").setData(tap.data)))
        assertNull(DoorTapReceiver.read(android.content.Intent(DoorTapReceiver.ACTION)))
    }

    @Test fun theReceiverIsClosedToOtherApps() {
        val info = app.packageManager.getReceiverInfo(android.content.ComponentName(app, DoorTapReceiver::class.java), 0)
        assertEquals(false, info.exported)
    }

    @Test fun aChangeToTheRowsIsToldAndWhatIsThereAlreadyIsNot() = runBlocking {
        var told = 0
        val job = c.scope.launch { DoorLists.changes(c).collect { told++ } }
        // Let what's saved arrive first.
        Thread.sleep(500)
        shadowOf(Looper.getMainLooper()).idle()
        val before = told
        c.library.setHidden("PLsomething", true)
        val end = System.currentTimeMillis() + 10_000
        while (told == before && System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        job.cancel()
        c.library.setHidden("PLsomething", false)
        assertTrue(told > before)
    }
}
