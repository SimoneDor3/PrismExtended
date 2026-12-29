package desktop.app

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * I405 (#877): Windows fails to launch the packaged JVM when Java Access Bridge is enabled unless the jlink runtime
 * includes `jdk.accessibility`.
 */
class NativeModulesTest {
    @Test
    fun nativeDistributionsIncludeJdkAccessibility() {
        val buildFile = listOf(File("build.gradle.kts"), File("desktop/build.gradle.kts")).firstOrNull { it.isFile }
            ?: error("desktop/build.gradle.kts not found")
        val modulesCall = Regex("""modules\(([^)]+)\)""").find(buildFile.readText())?.groupValues?.get(1)
            ?: error("modules(...) declaration not found in ${buildFile.path}")
        val modules = Regex(""""([^"]+)"""").findAll(modulesCall).map { it.groupValues[1] }.toSet()
        assertTrue(
            "Expected jdk.accessibility in desktop/build.gradle.kts modules(...), found: $modules",
            "jdk.accessibility" in modules,
        )
    }
}
