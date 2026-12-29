package com.prism.music

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Navigator
import com.prism.music.ui.screens.FeedModel
import com.prism.music.ui.screens.FeedScreen
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * I400 (#878): "Not for me" on a swipe feed card crashed (IndexOutOfBoundsException): the list got shorter before the
 * pager's page count did. The real [FeedScreen] and [FeedModel], with the cards put in by hand (no network, no players).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class FeedNotForMeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = ApplicationProvider.getApplicationContext<PrismApp>().container
    private lateinit var model: FeedModel

    @After fun tearDown() {
        c.library.dislikedIds.value = emptySet()
    }

    private fun field(name: String) = FeedModel::class.java.getDeclaredField(name).apply { isAccessible = true }

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(name: String) = field(name).get(model) as MutableStateFlow<T>

    private fun feed(count: Int) {
        compose.runOnUiThread {
            model = ViewModelProvider(compose.activity)[FeedModel::class.java]
            model.viewModelScope.coroutineContext.cancelChildren() // the first fetch: these cards only
        }
        // The cancelled fetch still ends by itself; after it, hold the door shut so nothing goes to the network.
        val until = System.currentTimeMillis() + 30_000
        while (field("fetching").getBoolean(model)) {
            check(System.currentTimeMillis() < until) { "the first fetch never ended" }
            Thread.sleep(10)
            shadowOf(Looper.getMainLooper()).idle()
        }
        compose.runOnUiThread {
            field("fetching").setBoolean(model, true)
            field("released").setBoolean(model, true) // no players, no stream lookups
            flow<List<FeedModel.Card>>("_cards").value = (0 until count).map { FeedModel.Card(Song("s$it", "Song $it"), 0L) }
            flow<FeedModel.Loading>("_loading").value = FeedModel.Loading.READY
        }
        compose.setContent {
            val nav = Navigator(rememberNavController(), openPlayer = {})
            CompositionLocalProvider(LocalContainer provides c, LocalNavigator provides nav) {
                PrismTheme(AppSettings(), artworkColor = null) { FeedScreen() }
            }
        }
        compose.waitForIdle()
    }

    private fun swipe(times: Int) = repeat(times) {
        compose.onNodeWithTag("feedPager").performTouchInput { swipeUp() }
        compose.waitForIdle()
    }

    private fun notForMe() {
        compose.onNodeWithTag("feedNotForMe").performClick()
        compose.waitForIdle()
    }

    private fun shows(title: String) = compose.onNodeWithText(title).assertExists()

    private fun left() = model.cards.value.map { it.song.id }

    @Test fun theFirstCardGoesAndTheNextTakesItsPlace() {
        feed(3)
        notForMe()
        assertEquals(listOf("s1", "s2"), left())
        shows("Song 1")
    }

    @Test fun aMiddleCardGoesAndTheNextTakesItsPlace() {
        feed(3)
        swipe(1)
        notForMe()
        assertEquals(listOf("s0", "s2"), left())
        shows("Song 2")
    }

    @Test fun theLastCardGoesAndTheOneBeforeShows() {
        feed(3)
        swipe(2)
        notForMe()
        assertEquals(listOf("s0", "s1"), left())
        shows("Song 1")
    }

    @Test fun theOnlyCardGoesAndTheFeedSaysItIsEmpty() {
        feed(1)
        notForMe()
        assertEquals(emptyList<String>(), left())
        shows(tr(R.string.feed_empty))
    }

    @Test fun severalGoneBeforeTheNextFrame() {
        feed(5)
        swipe(4)
        compose.runOnUiThread { listOf(4, 3, 2).forEach { model.notForMe(Song("s$it", "Song $it")) } }
        compose.waitForIdle()
        assertEquals(listOf("s0", "s1"), left())
        shows("Song 1")
    }

    @Test fun thumbsDownAgainAndAgainDownToNothing() {
        feed(4)
        swipe(3)
        repeat(4) { notForMe() }
        assertEquals(emptyList<String>(), left())
    }
}
