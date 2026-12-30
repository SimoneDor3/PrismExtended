package com.prism.music

import com.prism.music.data.looks.LookLabels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Fault 8: boolean-stored Look choices whose settings rows show words (not On/Off) must show those words in
 * `LookLabels.value` and `LookLabels.change` ("Output → Icon", "Videos on Home → Square"), not "→ On".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class LookBooleanLabelsTest {
    @Test fun booleanWordChoicesShowTheirWordsInsteadOfOnOff() {
        val expected = listOf(
            Triple("output_icon", R.string.name, R.string.output_as_icon),
            Triple("home_square_videos", R.string.video_cards_wide, R.string.video_cards_square),
            Triple("player_cover_sharp", R.string.cover_picture_blurred, R.string.cover_picture_sharp),
            Triple("player_buttons_pill", R.string.apart, R.string.in_a_capsule),
            Triple("player_artist_links", R.string.one_tap_asks_which, R.string.each_name_opens_its_artist),
            Triple("canvas_fills_background", R.string.settings_player_on_the_cover, R.string.full_screen),
            Triple("replay_story_font", R.string.replay_story_font_poster, R.string.replay_story_font_own),
            Triple("type_classic", R.string.prism_s_own, R.string.classic),
            Triple("play_outlined", R.string.filled, R.string.outlined),
            Triple("controls_classic", R.string.prism_s_own, R.string.classic),
            Triple("spectrum_bands", R.string.smooth, R.string.bands),
            Triple("accent_exact", R.string.softened, R.string.exactly_as_picked),
            Triple("page_picture_accent", R.string.your_accent, R.string.picture_s_color),
            Triple("show_track_length", R.string.time_left, R.string.song_length),
        )
        val onWord = tr(R.string.on_2)
        val offWord = tr(R.string.off)
        for ((key, offRes, onRes) in expected) {
            assertEquals("$key false", tr(offRes), LookLabels.value(key, "b:0"))
            assertEquals("$key true", tr(onRes), LookLabels.value(key, "b:1"))
            assertNotEquals("$key true must not say On", onWord, LookLabels.value(key, "b:1"))
            assertNotEquals("$key false must not say Off", offWord, LookLabels.value(key, "b:0"))
        }
        // Regular boolean switch still says On / Off.
        assertEquals(onWord, LookLabels.value("pure_black", "b:1"))
        assertEquals(offWord, LookLabels.value("pure_black", "b:0"))

        // Change message reads with the choice's word.
        assertEquals(
            "${LookLabels.title("output_icon")} → ${tr(R.string.output_as_icon)}",
            LookLabels.change(mapOf("output_icon" to "b:0"), mapOf("output_icon" to "b:1"), listOf("output_icon")),
        )
        assertEquals(
            "${LookLabels.title("home_square_videos")} → ${tr(R.string.video_cards_square)}",
            LookLabels.change(mapOf("home_square_videos" to "b:0"), mapOf("home_square_videos" to "b:1"), listOf("home_square_videos")),
        )
    }
}
