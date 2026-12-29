package com.prism.music

import android.media.AudioDeviceInfo
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import com.prism.music.connect.Renderer
import com.prism.music.connect.RendererKind
import com.prism.music.data.prefs.AppSettings
import com.prism.music.ui.player.OutputKind
import com.prism.music.ui.player.OutputKindIcon
import com.prism.music.ui.player.outputKindOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** #846: the icon for the output device in place of its name. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class OutputIconTest {
    @get:Rule val compose = createComposeRule()

    private fun kind(type: Int, name: String? = null, inCar: Boolean = false) = outputKindOf(type, name, inCar)

    @Test fun theNameShowsAsBeforeByDefault() {
        assertFalse(AppSettings().view.outputIcon)
    }

    @Test fun eachDeviceTypeHasItsIcon() {
        assertEquals(OutputKind.PHONE, kind(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, "Pixel 10"))
        assertEquals(OutputKind.HEADPHONES, kind(AudioDeviceInfo.TYPE_WIRED_HEADPHONES))
        assertEquals(OutputKind.HEADPHONES, kind(AudioDeviceInfo.TYPE_WIRED_HEADSET))
        assertEquals(OutputKind.HEADPHONES, kind(AudioDeviceInfo.TYPE_USB_HEADSET, "USB-C earphones"))
        assertEquals(OutputKind.HEADPHONES, kind(AudioDeviceInfo.TYPE_USB_DEVICE, "USB audio"))
        assertEquals(OutputKind.HEADPHONES, kind(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "Galaxy Buds2 Pro"))
        assertEquals(OutputKind.HEADPHONES, kind(AudioDeviceInfo.TYPE_BLE_HEADSET, "WH-1000XM5"))
        assertEquals(OutputKind.HEADPHONES, kind(AudioDeviceInfo.TYPE_HEARING_AID, "Hearing aids"))
        assertEquals(OutputKind.SPEAKER, kind(AudioDeviceInfo.TYPE_BLE_SPEAKER, "Living room"))
        assertEquals(OutputKind.SPEAKER, kind(AudioDeviceInfo.TYPE_DOCK))
        assertEquals(OutputKind.SPEAKER, kind(AudioDeviceInfo.TYPE_LINE_ANALOG))
        assertEquals(OutputKind.TV, kind(AudioDeviceInfo.TYPE_HDMI, "HDMI"))
    }

    @Test fun aBluetoothDeviceSaysWhatItIsByItsName() {
        fun bt(name: String) = kind(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, name)
        for (n in listOf("JBL Flip 6", "JBL Charge 5", "Bose SoundLink Flex", "UE MEGABOOM 3", "Echo Speaker", "Samsung Soundbar K360"))
            assertEquals(n, OutputKind.SPEAKER, bt(n))
        for (n in listOf("My Car", "CAR MULTIMEDIA", "Toyota Car Audio", "CarKit")) assertEquals(n, OutputKind.CAR, bt(n))
        for (n in listOf("[TV] Samsung 55", "BRAVIA 4K GB")) assertEquals(n, OutputKind.TV, bt(n))
        // A word inside another one is not it.
        for (n in listOf("Carla's AirPods", "JBL Tune 510BT", "OnePlus Buds", "Scarlett")) assertEquals(n, OutputKind.HEADPHONES, bt(n))
    }

    @Test fun inACarEverythingIsTheCar() {
        assertEquals(OutputKind.CAR, kind(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, inCar = true))
        assertEquals(OutputKind.CAR, kind(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "Handsfree", inCar = true))
    }

    @Test fun aCastTargetIsATvOrASpeaker() {
        fun renderer(name: String, kind: RendererKind, model: String = "") =
            Renderer("id", name, "", model, "", null, kind = kind)
        assertEquals(OutputKind.TV, outputKindOf(renderer("Living room", RendererKind.PRISM_TV)))
        assertEquals(OutputKind.TV, outputKindOf(renderer("Bedroom TV", RendererKind.GOOGLE_CAST)))
        assertEquals(OutputKind.TV, outputKindOf(renderer("Den", RendererKind.UPNP, model = "BRAVIA")))
        assertEquals(OutputKind.SPEAKER, outputKindOf(renderer("Kitchen speaker", RendererKind.GOOGLE_CAST)))
    }

    @Test fun talkBackStillReadsTheName() {
        compose.setContent { OutputKindIcon(OutputKind.HEADPHONES, "Sam's Buds Pro", Color.White) }
        compose.onNodeWithContentDescription("Sam's Buds Pro").assertContentDescriptionEquals("Sam's Buds Pro")
    }
}
