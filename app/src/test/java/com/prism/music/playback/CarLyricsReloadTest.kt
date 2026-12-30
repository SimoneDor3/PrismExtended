package com.prism.music.playback

import android.os.Looper
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.prism.music.AppContainer
import com.prism.music.closeAfterTest
import com.prism.music.data.db.LyricsEntity
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.LyricsSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The car's lyrics ask again for what they couldn't get, and follow the source picked on the phone. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class)
class CarLyricsReloadTest {
    private val app get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val made = lazy { AppContainer(app) }
    private val c get() = made.value
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val song = Song("reload-song", "The title", durationSec = 200)
    private lateinit var player: ExoPlayer
    private lateinit var shown: LyricsOverlayPlayer
    private lateinit var car: CarLyrics

    @Before fun inTheCar() {
        c.settings.setOfflineMode(true)
        c.settings.setCarLyricsOnPhone(true)
        c.settings.setCarLyricsKeepTitle(false)
        waitFor { c.settings.current.let { it.carLyricsOnPhone && !it.carLyricsKeepTitle && c.network.isOfflineMode() } }
        player = ExoPlayer.Builder(app).build()
        player.setMediaItem(song.toMediaItem())
        shown = LyricsOverlayPlayer(player)
        car = CarLyrics(app, c, player, shown, scope)
    }

    @After fun end() {
        scope.cancel()
        player.release()
        made.closeAfterTest()
    }

    private fun waitFor(what: () -> Boolean) {
        val until = System.currentTimeMillis() + 15_000
        while (!what() && System.currentTimeMillis() < until) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100))
            Thread.sleep(20)
        }
        check(what()) { "not in time: the car shows ${title()}" }
    }

    private fun title() = if (::shown.isInitialized) shown.mediaMetadata.title?.toString() else null

    private fun field(name: String): Any? = CarLyrics::class.java.getDeclaredField(name).apply { isAccessible = true }.get(car)

    private fun loaded() = (field("loadJob") as kotlinx.coroutines.Job?)?.isCompleted == true

    private fun save(line: String) = runBlocking { c.lyrics.saveUserLyrics(song, "[00:00.00]$line") }

    @Test fun lyricsNotHadThenAreLookedUpAgain() {
        car.refresh()
        waitFor { loaded() }
        save("Now they are here")
        car.refresh()
        waitFor { title() == "Now they are here" }
    }

    @Test fun anotherSourcePickedOnThePhoneShowsInTheCar() {
        save("My own words")
        car.refresh()
        waitFor { title() == "My own words" }
        runBlocking { c.db.lyrics().put(LyricsEntity(song.id, LyricsSource.LRCLIB.name, true, "[00:00.00]Their words", System.currentTimeMillis())) }
        c.lyrics.choose(song, LyricsSource.LRCLIB)
        waitFor { title() == "Their words" }
        assertEquals("Their words", title())
    }

    @Test fun aTranslationThatFailedIsAskedForAgain() {
        c.settings.setLyricsTranslate(true)
        c.settings.setLyricsTranslateTo("de")
        c.settings.setCarLyricsTranslation(true)
        waitFor { c.settings.current.let { it.lyrics.translate && it.behavior.carTranslation } }
        save("A line to translate")
        car.refresh()
        waitFor { (field("translateJob") as kotlinx.coroutines.Job?)?.isCompleted == true }
        assertNull("nothing is kept of a failed try", field("translationKey"))
    }
}
