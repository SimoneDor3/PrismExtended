package com.prism.music

import java.io.IOException
import coil3.request.SuccessResult
import coil3.request.ErrorResult
import coil3.intercept.Interceptor
import coil3.asImage
import coil3.SingletonImageLoader
import coil3.ImageLoader
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Looper
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.db.SongEntity
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.model.Song
import com.prism.music.widget.PrismWidget
import com.prism.music.widget.WidgetActionReceiver
import com.prism.music.widget.WidgetStyle
import com.prism.music.widget.Widgets
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode

/** The widgets just after Prism's process starts, before anything has played. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WidgetStateTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private val c get() = ApplicationProvider.getApplicationContext<PrismApp>().container

    /** As in a new process: the widgets' own state is kept in the object. */
    @Before fun fresh() {
        listOf("state", "art", "artLoad").forEach { set(it, null) }
    }

    private fun field(name: String) = Widgets::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun set(name: String, value: Any?) = field(name).set(Widgets, value)

    private fun last(song: Song) =
        context.getSharedPreferences("widget_state", Context.MODE_PRIVATE).edit()
            .putString("song", InnerTube.json.encodeToString(Song.serializer(), song)).commit()

    private fun likedRow(song: Song) = runBlocking {
        c.db.songs().upsert(SongEntity(song.id, song.title, "Made-up Artist", null, null, null, 200, null, liked = true, likedAt = 5))
    }

    private fun heart(): Int {
        val view = runBlocking { Widgets.preview(context, WidgetStyle.PRISM, com.prism.music.widget.WidgetOptions()) }.apply(context, FrameLayout(context))
        return shadowOf(view.findViewById<ImageView>(R.id.widget_like).drawable).createdFromResId
    }

    private fun tapHeart() = WidgetActionReceiver().onReceive(context, Intent(Widgets.ACTION_LIKE))

    private fun waitFor(what: String, done: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!done()) {
            assertTrue(what, System.currentTimeMillis() < until)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    @Test fun theHeartIsFilledForALikedSongAndATapUnlikesIt() {
        val song = Song("vid_widgetheart", "Made-up Heart")
        last(song)
        val empty = heart()
        likedRow(song)
        assertTrue("the heart shows the like", heart() != empty)
        tapHeart()
        waitFor("unliked") { runBlocking { c.db.songs().get(song.id)?.liked == false } }
    }

    @Test fun aFeedEpisodesHeartDoesNothing() {
        val episode = Song(Song.RSS_PREFIX + "made-up", "Made-up Episode")
        last(episode)
        // A widget on screen, so a change would be kept in its state.
        shadowOf(AppWidgetManager.getInstance(context)).createWidget(PrismWidget::class.java, R.layout.widget_prism)
        shadowOf(Looper.getMainLooper()).idle()
        tapHeart()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull("nothing was drawn for the tap", field("state").get(Widgets))
    }

    @OptIn(coil3.annotation.DelicateCoilApi::class)
    @Test fun aCoverThatFailedToLoadIsTriedAgain() {
        var reachable = false
        val cover = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        SingletonImageLoader.setUnsafe(ImageLoader.Builder(context).components {
            add(Interceptor { chain ->
                if (reachable) SuccessResult(cover.asImage(), chain.request) else ErrorResult(null, chain.request, IOException("made up"))
            })
        }.build())
        try {
            last(Song("vid_widgetcover", "Made-up Cover", thumbnail = "https://example.invalid/cover.png"))
            shadowOf(AppWidgetManager.getInstance(context)).createWidget(PrismWidget::class.java, R.layout.widget_prism)
            fun draw() {
                Widgets.refresh(context)
                val job = field("job").get(Widgets) as kotlinx.coroutines.Job
                waitFor("drawn") { job.isCompleted }
            }
            draw()
            assertNull("no cover yet", field("art").get(Widgets))
            reachable = true
            draw()
            assertNotNull("the cover loads now", field("art").get(Widgets))
        } finally {
            SingletonImageLoader.reset()
        }
    }
}
