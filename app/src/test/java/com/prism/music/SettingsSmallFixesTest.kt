package com.prism.music

import androidx.test.core.app.ApplicationProvider
import com.prism.music.ui.Routes
import com.prism.music.ui.screens.SettingsIndex
import com.prism.music.ui.screens.settings.countryChoices
import com.prism.music.ui.screens.settings.sendDiagnostics
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
class SettingsSmallFixesTest {
    @Test fun countriesWithAnAccentedFirstLetterAreNotListedAfterZ() {
        val before = Locale.getDefault()
        Locale.setDefault(Locale.GERMANY)
        try {
            val list = countryChoices()
            // Österreich before Simbabwe.
            assertTrue(list.indexOf("AT") < list.indexOf("ZW"))
        } finally {
            Locale.setDefault(before)
        }
    }

    @Test fun diagnosticsThatCantBeWrittenShareNothing() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<PrismApp>()
        sendDiagnostics(app) { throw java.io.IOException("No space left on device") }
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun rowsDrawnOnBringYourHistoryOpenThatScreen() {
        for (id in listOf(R.string.imp_remind, R.string.ytlive_title)) {
            assertEquals(Routes.BRING_HISTORY, SettingsIndex.entries.single { it.title == tr(id) }.opens)
        }
    }
}
