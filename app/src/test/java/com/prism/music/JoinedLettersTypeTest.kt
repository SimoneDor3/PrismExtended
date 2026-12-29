package com.prism.music

import androidx.compose.material3.Typography
import androidx.compose.ui.unit.em
import com.prism.music.data.prefs.AppSettings
import com.prism.music.ui.theme.appTypography
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 1.9.1 check: on Android 17 every large Arabic title dropped its last letter to a second line, its letters squeezed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class JoinedLettersTypeTest {
    private fun Typography.all() = listOf(displayLarge, displayMedium, displaySmall, headlineLarge, headlineMedium, headlineSmall, titleLarge, titleMedium, titleSmall, bodyLarge, bodyMedium, bodySmall, labelLarge, labelMedium, labelSmall)

    @Test fun joinedLettersAreNeverSqueezed() {
        val s = AppSettings()
        for (look in listOf(s, s.copy(type = s.type.copy(classic = true)))) for (l in listOf("ar", "fa", "ur"))
            appTypography(look, l).all().forEach { assertEquals(0.em, it.letterSpacing) }
    }

    @Test fun otherLanguagesKeepTheirTitlesTight() {
        for (l in listOf("en", "he", "de")) assertTrue(appTypography(AppSettings(), l).headlineLarge.letterSpacing.value < 0f)
    }
}
