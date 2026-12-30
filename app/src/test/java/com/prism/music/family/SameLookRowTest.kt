package com.prism.music.family

import android.content.ComponentName
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ProviderInfo
import android.content.pm.Signature
import android.os.Bundle
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.prism.family.FamilyCard
import com.prism.family.FamilyDoor
import com.prism.family.FamilyDoorTest
import com.prism.music.R
import com.prism.music.ThemeLooksPageHarness
import com.prism.music.data.prefs.AppSettings
import com.prism.music.tr
import com.prism.music.ui.screens.SettingsIndex
import com.prism.music.ui.screens.settings.LooksPage
import com.prism.music.ui.screens.settings.SettingsSearchResults
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSigningInfo

/** "Same look in all Prism apps" is there, on the Looks page and in search, only with another Prism app on the phone. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h6000dp-xhdpi")
class SameLookRowTest : ThemeLooksPageHarness() {
    private val app = RuntimeEnvironment.getApplication()
    private val title get() = tr(R.string.same_look_in_all_prism_apps)

    @Before fun forget() = FamilyCard.forget()
    @After fun forgetAfter() = FamilyCard.forget()

    private fun install(pkg: String, card: String) {
        val info = PackageInfo().apply {
            packageName = pkg
            applicationInfo = ApplicationInfo().apply { packageName = pkg; metaData = Bundle().apply { putString(FamilyCard.META, card) } }
            signingInfo = Shadow.newInstanceOf(android.content.pm.SigningInfo::class.java).also {
                Shadow.extract<ShadowSigningInfo>(it).setSignatures(arrayOf(Signature(FamilyDoorTest.DEBUG_CERT)))
            }
        }
        shadowOf(app.packageManager).installPackage(info)
    }

    private fun otherPrismApp() {
        install(app.packageName, FamilyDoorTest.OWN_CARD)
        install(FamilyDoorTest.DEV, FamilyDoorTest.DEV_CARD)
        val door = ProviderInfo().apply {
            packageName = FamilyDoorTest.DEV
            name = "Door"
            authority = FamilyDoor.authority(FamilyDoorTest.DEV)
            exported = true
            applicationInfo = ApplicationInfo().apply { packageName = FamilyDoorTest.DEV }
        }
        shadowOf(app.packageManager).addOrUpdateProvider(door)
        shadowOf(app.packageManager).addIntentFilterForProvider(ComponentName(FamilyDoorTest.DEV, "Door"), IntentFilter(FamilyDoor.ACTION))
    }

    @Test fun aloneThereIsNoRow() {
        show { LooksPage(0.dp, onSearch = {}) }
        Thread.sleep(300)
        compose.waitForIdle()
        assertFalse(hasRow(title))
    }

    @Test fun withAnotherPrismAppTheRowShowsAndSwitches() {
        otherPrismApp()
        show { LooksPage(0.dp, onSearch = {}) }
        await("the row") { hasRow(title) }
        assertBudgets()
        tap(title)
        await("on") { container.familyLooks.on.value }
        tap(title)
        await("off") { !container.familyLooks.on.value }
    }

    private fun search() = show { SettingsSearchResults(title, SettingsIndex.search(title), AppSettings()) {} }

    private fun found() = compose.onAllNodes(androidx.compose.ui.test.hasText(title), useUnmergedTree = true).fetchSemanticsNodes().size

    @Test fun aloneSearchDoesNotFindIt() {
        assertTrue(SettingsIndex.search(title).isNotEmpty())
        search()
        assertTrue(found() == 0)
    }

    @Test fun withAnotherPrismAppSearchFindsIt() {
        otherPrismApp()
        search()
        kotlinx.coroutines.runBlocking { container.familyLooks.look().join() }
        await("the line") { found() > 0 }
        compose.onNodeWithText(title, useUnmergedTree = true).assertExists()
    }
}
