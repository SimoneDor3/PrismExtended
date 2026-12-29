package com.prism.family

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ProviderInfo
import android.content.pm.Signature
import android.net.Uri
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.Base64
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowSigningInfo

/** Who the family door opens for: apps whose card fits their name and key, and nobody else. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FamilyDoorTest {
    private val app: Context = ApplicationProvider.getApplicationContext()
    private val asked = mutableListOf<String>()
    private val door = object : FamilyDoorProvider() {
        override fun answer(context: Context, method: String, arg: String?): Bundle? {
            asked += "$method:${arg.orEmpty().length}"
            if (method == "crash") error("no")
            return if (method == FamilyDoor.HELLO) Bundle() else null
        }
    }

    @Before fun set() {
        FamilyCard.forget()
        install(app.packageName, OWN_CARD, DEBUG_CERT)
        door.attachInfo(app, ProviderInfo().apply { authority = FamilyDoor.authority(app.packageName); packageName = app.packageName; exported = true })
    }

    @After fun clear() { FamilyCard.forget(); ShadowBinder.reset() }

    /** An app on the phone: its package name, the card it shows and the certificates Android says it is signed with. */
    private fun install(pkg: String, card: String?, vararg certs: ByteArray) {
        val info = PackageInfo().apply {
            packageName = pkg
            applicationInfo = ApplicationInfo().apply { packageName = pkg; metaData = Bundle().apply { card?.let { putString(FamilyCard.META, it) } } }
            signingInfo = Shadow.newInstanceOf(android.content.pm.SigningInfo::class.java).also { s ->
                Shadow.extract<ShadowSigningInfo>(s).setSignatures(certs.map { Signature(it) }.toTypedArray())
            }
        }
        shadowOf(app.packageManager).installPackage(info)
    }

    private fun knock(pkg: String?, method: String = FamilyDoor.HELLO, arg: String? = null): Bundle? {
        ShadowBinder.setCallingUid(android.os.Process.myUid() + 1)
        if (pkg != null) shadowOf(app.packageManager).setPackagesForUid(android.os.Process.myUid() + 1, pkg)
        // What Android fills in for a call from another app.
        android.content.ContentProvider::class.java.getDeclaredMethod("setCallingAttributionSource", android.content.AttributionSource::class.java)
            .apply { isAccessible = true }.invoke(door, pkg?.let(::attribution))
        return door.call(method, arg, null)
    }

    private fun attribution(pkg: String) = android.content.AttributionSource.Builder(android.os.Process.myUid() + 1).setPackageName(pkg).build()

    @Test fun aFamilyAppIsAnswered() {
        install(DEV, DEV_CARD, DEBUG_CERT)
        assertEquals(FamilyDoor.VERSION, knock(DEV)!!.getInt(FamilyDoor.V))
    }

    @Test fun strangersGetNothingAndTheAppIsNeverAsked() {
        install("com.example.music", null, DEBUG_CERT)
        install("com.example.copied", DEV_CARD, DEBUG_CERT) // Another app's card.
        install(DEV, DEV_CARD, "someone else's key".toByteArray()) // The right name, signed by someone else.
        for (pkg in listOf("com.example.music", "com.example.copied", DEV, "com.example.notinstalled", null)) assertNull("$pkg", knock(pkg))
        assertEquals(emptyList<String>(), asked)
    }

    @Test fun anAppWithTwoSignersIsNotFamily() {
        install(DEV, DEV_CARD, DEBUG_CERT, "another".toByteArray())
        assertNull(knock(DEV))
    }

    @Test fun aRealAppNeverAnswersATestCopy() {
        val real = FamilyCard.kindOf(gradleCards().first(), "com.prism.music", RELEASE_CERT)
        assertEquals(FamilyCard.Kind.REAL, real)
        assertEquals(FamilyCard.Kind.TEST, FamilyCard.kindOf(DEV_CARD, DEV, DEBUG_SHA))
        // This app with no card (or one that doesn't fit): its door stays shut to everyone.
        FamilyCard.forget()
        install(app.packageName, null, DEBUG_CERT)
        install(DEV, DEV_CARD, DEBUG_CERT)
        assertNull(knock(DEV))
    }

    @Test fun brokenCardsAreNoCards() {
        for (card in listOf("", "x", "%%%", DEV_CARD.dropLast(4), DEV_CARD.reversed(), DEV_CARD + DEV_CARD)) assertNull(card, FamilyCard.kindOf(card, DEV, DEBUG_SHA))
        assertNull(FamilyCard.kindOf(DEV_CARD, "com.prism.musi", DEBUG_SHA))
    }

    @Test fun nothingElseOpensIt() {
        install(DEV, DEV_CARD, DEBUG_CERT)
        val uri = Uri.parse("content://${FamilyDoor.authority(app.packageName)}/now")
        knock(DEV)
        assertNull(door.query(uri, null, null, null, null))
        assertNull(door.getType(uri))
        assertNull(door.insert(uri, null))
        assertEquals(0, door.delete(uri, null, null))
        assertEquals(0, door.update(uri, null, null, null))
        assertNull(door.openFile(uri, "r"))
    }

    @Test fun aFaultInsideIsNoAnswerAndLongWordsAreCut() {
        install(DEV, DEV_CARD, DEBUG_CERT)
        assertNull(knock(DEV, "crash"))
        assertNull(knock(DEV, "something from a newer app"))
        knock(DEV, FamilyDoor.FIND, "a".repeat(5_000))
        assertEquals("find:${FamilyDoor.MAX_WORDS}", asked.last())
    }

    @Test fun theOthersAreFoundByTheirDoorAndCard() {
        assertFalse(FamilyCard.isFamily(app, DEV))
        install(DEV, DEV_CARD, DEBUG_CERT)
        assertTrue(FamilyCard.isFamily(app, DEV))
        assertTrue(FamilyCard.isFamily(app, app.packageName))
        assertEquals(emptyList<String>(), FamilyCaller.others(app))
        assertNull(FamilyCaller.ask(app, "com.example.music", FamilyDoor.HELLO))
    }

    /** Another family app whose door takes [ms] to answer. */
    private fun otherDoor(ms: Long) {
        install(DEV, DEV_CARD, DEBUG_CERT)
        val slow = object : FamilyDoorProvider() {
            override fun answer(context: Context, method: String, arg: String?): Bundle { Thread.sleep(ms); return Bundle().apply { putString(FamilyDoor.TITLE, method) } }
        }
        slow.attachInfo(app, ProviderInfo().apply { authority = FamilyDoor.authority(DEV); packageName = DEV })
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(FamilyDoor.authority(DEV), slow)
    }

    @Test fun severalQuestionsAtOnceAreAllAnswered() {
        otherDoor(100)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(3)
        val answers = listOf(FamilyDoor.NOW, FamilyDoor.NEWS, FamilyDoor.SHELF).map { m -> pool.submit<String?> { FamilyCaller.ask(app, DEV, m)?.getString(FamilyDoor.TITLE) } }.map { it.get() }
        pool.shutdown()
        assertEquals(listOf(FamilyDoor.NOW, FamilyDoor.NEWS, FamilyDoor.SHELF), answers)
    }

    @Test fun anAppThatHangsIsLeftAloneUntilItAnswers() {
        otherDoor(1500)
        assertNull(FamilyCaller.ask(app, DEV, FamilyDoor.NOW))
        val before = System.nanoTime()
        assertNull(FamilyCaller.ask(app, DEV, FamilyDoor.NEWS))
        assertTrue("asked again while hung", System.nanoTime() - before < 300_000_000)
        otherDoor(0)
        val until = System.nanoTime() + 5_000_000_000
        var answer: Bundle? = null
        while (answer == null && System.nanoTime() < until) { Thread.sleep(50); answer = FamilyCaller.ask(app, DEV, FamilyDoor.NEWS) }
        assertEquals(FamilyDoor.NEWS, answer?.getString(FamilyDoor.TITLE))
    }

    @Test fun aTapIsSentOnlyWhenTheAppItselfMadeIt() {
        install(DEV, DEV_CARD, DEBUG_CERT)
        val tap = android.app.PendingIntent.getBroadcast(app, 1, android.content.Intent("tapped").setPackage(app.packageName), android.app.PendingIntent.FLAG_IMMUTABLE)
        fun sent(pkg: String): Boolean {
            val answer = java.util.concurrent.LinkedBlockingQueue<Boolean>()
            FamilyCaller.tap(app, pkg, tap) { answer += it }
            return answer.poll(5, java.util.concurrent.TimeUnit.SECONDS)!!
        }
        assertFalse("another app's name on it", sent(DEV))
        assertFalse(sent("com.example.music"))
        assertTrue(sent(app.packageName))
        assertTrue(shadowOf(app as Application).broadcastIntents.any { it.action == "tapped" })
    }

    @Test fun theLookThatWasChangedLastWins() {
        val a = FamilyLook().changed("a", now = 1_000, on = true, values = mapOf(FamilyLook.MODE to "dark", FamilyLook.CORNERS to "round"))
        // Changed after it, on a clock that had been set back: still later.
        val b = a.changed("b", now = 5, values = a.values + (FamilyLook.MODE to "light"))
        assertTrue(b.isNewerThan(a))
        assertEquals(b, FamilyLook.newest(listOf(a, b, a)))
        assertEquals(b, FamilyLook.fromJson(b.toJson()))
        val tie = a.copy(by = "z")
        assertTrue(tie.isNewerThan(a) && !a.isNewerThan(tie) && !a.isNewerThan(a))
    }

    @Test fun onlyWhatALookMayHoldIsKept() {
        val v = mapOf(
            FamilyLook.MODE to "purple", FamilyLook.ACCENT to "red", FamilyLook.TEXT to "90", FamilyLook.FONT to "../x", "unknown" to "1",
            FamilyLook.STOPS to "#112233", FamilyLook.GLASS to "clear",
        )
        assertEquals(mapOf(FamilyLook.GLASS to "clear"), FamilyLook.fromJson(FamilyLook(true, 3, "x", v).toJson())!!.values)
        assertNull(FamilyLook.fromJson("not one"))
        assertNull(FamilyLook.fromJson(null))
        assertNotNull(FamilyLook.fromJson("{\"on\":false,\"at\":1}"))
    }

    /** The cards in the build file fit: the release's its own key, the test ones the debug key. */
    @Test fun theBuildFilesCardsFit() {
        val (real, test, dev) = gradleCards()
        assertEquals(FamilyCard.Kind.REAL, FamilyCard.kindOf(real, "com.prism.music", RELEASE_CERT))
        assertEquals(FamilyCard.Kind.TEST, FamilyCard.kindOf(test, "com.prism.music", DEBUG_SHA))
        assertEquals(FamilyCard.Kind.TEST, FamilyCard.kindOf(dev, DEV, DEBUG_SHA))
    }

    private fun gradleCards() = Regex("\"(ME[A-Za-z0-9_-]{80,})\"").findAll(listOf(File("build.gradle.kts"), File("app/build.gradle.kts")).first { it.exists() && "familyCard" in it.readText() }.readText()).map { it.groupValues[1] }.toList()

    companion object {
        const val DEV = "com.prism.music.dev"
        const val DEV_CARD = "MEUCIQCqhOPBH-41TqaFNPAJ9MOZ-QwXoZu8ElQy5xMz46Dh1gIgXwNjpYBlIP-l9voPV6CNuKt5tVZiErH4o00tqGtBAvw"
        const val OWN_CARD = "MEUCIDunp6OEdYIGJ0HNwqUIMdc5m8-m0t94isuPkEitmj-MAiEA_FybS1OGyy0KnESacbMaBO9qkEeJnzeZMqs3_Jo8pU4"
        const val DEBUG_SHA = "1d9dc589c451202da51dcf4a7831e86df26199b496bb3331e13bd3a2afdd7346"
        const val RELEASE_CERT = "cbc462bc32f2a6bb6d4bf37dd928d8d89379e0832fe7284cd375b05d8718d657"
        /** The (public) debug certificate the test cards are for. */
        val DEBUG_CERT: ByteArray = Base64.getDecoder().decode(
            "MIIC5DCCAcwCAQEwDQYJKoZIhvcNAQELBQAwNzEWMBQGA1UEAwwNQW5kcm9pZCBEZWJ1ZzEQMA4GA1UECgwHQW5kcm9pZDELMAkGA1UEBhMCVVMwIBcNMjYxMDE4MTM0MzUwWhgPMjA1NjEwMTAxMzQzNTBaMDcxFjAUBgNVBAMMDUFuZHJvaWQgRGVidWcxEDAOBgNVBAoMB0FuZHJvaWQxCzAJBgNVBAYTAlVTMIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAyTr8D6NYIT0s9U7nFWDcP07gYQwa/W+IkhEB3831WyMCrAmwxEd8otChcb7jisKkuQ2wUSlbcZssEioYFdxF1gx8mjbpH5FC9405c5qVwHH51xEueSL/7yyOF8/UCGsVGqurJhFxECgwrktRI8rgJPXxYsP+8b5nEyMPxcL9JLpuUoS2OMnO0h6n17hUecdLj2UYcrytfMECKHHFwcxccb1Ub8oMRNUzmkiOwYA6ltW8AVSw9vOXapID90ji504wFlUrGNEqqa4O6WJJmfT1dxQM3pny0K9y5rownUJAUOU8zV/7TG7s3THTUtGg46nJ+gsyOUp0re/wO1MhGyhhmwIDAQABMA0GCSqGSIb3DQEBCwUAA4IBAQDFDngNnmjdwuKdPgbx4HBCFzfXFBb8UiIgfBlhc9O1BKYK9M55AscBPu9mf4bVhGrY1Jw8n4sgYg/gXQDg5KPZsOv8ptIQAvmAA2NoWw1rB43Ahjb0yVKb7t2fuBlPW3/npkzaXrjDE/DQ6plitcDuYy9LHcXKkyQs9wbV/5mXJUIHGFM1RlXuJxhtlUHlmuiTIFKJAd6ewpe9pEuDUrwNt9ezkry8OSvY+L8kHTKC2wbQAG+pOtq9knIeFmR4B3hyrcIr43l/7GUu97xksdJkSq0aVda1hJHVfFk4TVCWUjkib8qBPzG0eykH+a5O8uno5HLYbW99Vs2qiYCnwRl2",
        )
    }
}
