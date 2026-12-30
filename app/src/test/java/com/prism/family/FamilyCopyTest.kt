package com.prism.family

import java.io.File
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The `com.prism.family` folder is copied into every Prism app as it is. This fails when it was changed here: raise
 * [FamilyDoor.CODE_VERSION], put the new sum below, and copy the folder and this test to the other apps.
 */
class FamilyCopyTest {
    @Test fun theSameInEveryPrismApp() {
        val dir = listOf("src/main/java", "app/src/main/java", "src/main/kotlin", "app/src/main/kotlin").map { File(it, "com/prism/family") }.first { it.isDirectory }
        val sum = MessageDigest.getInstance("SHA-256")
        dir.listFiles()!!.sortedBy { it.name }.forEach { f ->
            sum.update(f.name.toByteArray())
            sum.update(f.readText().replace("\r\n", "\n").toByteArray())
        }
        assertEquals("1 71ff55dc88febb9c06f2464296ab8eed0f698de637ed725110f48f0ee6bc7f7c", "${FamilyDoor.CODE_VERSION} " + sum.digest().joinToString("") { "%02x".format(it) })
    }
}
