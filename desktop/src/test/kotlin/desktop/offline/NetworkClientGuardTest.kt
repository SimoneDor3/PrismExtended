package desktop.offline

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Guards every desktop source file so a new HTTP client or URLConnection cannot slip past Offline mode.
 *
 * Any file in `desktop/src/main` that calls `OkHttpClient.Builder()`, `HttpURLConnection`, or `.openConnection(`
 * must be in the explicit allow-list below (meaning it has been audited to install [com.prism.music.data.OfflineMode.Interceptor]
 * as both an application and network interceptor, or is always-offline / non-shipping).
 */
class NetworkClientGuardTest {
    private val mainSrc = File("src/main/kotlin")

    /** Files allowed to construct an OkHttpClient.Builder() directly, with why. */
    private val allowedBuilders: Set<String> = setOf(
        // Main app HTTP & stream clients: both install OfflineMode.Interceptor (app + network).
        "desktop/net/StreamHttp.kt",
        // Always-offline test/preview stand-in: unconditionally throws IOException("offline").
        "com/prism/music/AppContainer.kt",
        // Local loopback WebSocket client for Edge/Chrome DevTools (127.0.0.1 only, also installs OfflineMode.Interceptor).
        "desktop/web/Cdp.kt",
    )

    /** Files allowed to use HttpURLConnection or URL.openConnection (none expected in desktop). */
    private val allowedUrlConnections: Set<String> = emptySet()

    private fun stripComments(text: String): String =
        text.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), " ")
            .replace(Regex("//[^\n]*"), " ")

    private fun relPath(file: File): String =
        file.relativeTo(mainSrc).path.replace('\\', '/')

    @Test
    fun noUnlistedOkHttpClientBuildersInDesktopMain() {
        assertTrue("expected desktop main sources at ${mainSrc.absolutePath}", mainSrc.isDirectory)
        val pattern = Regex("""OkHttpClient\s*\.\s*Builder\s*\(""")
        val found = mainSrc.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { pattern.containsMatchIn(stripComments(it.readText())) }
            .map(::relPath)
            .toSet()

        val unlisted = (found - allowedBuilders).sorted()
        assertTrue(
            "Found OkHttpClient.Builder() outside allow-list (wire OfflineMode.Interceptor app + network and add to allow-list): $unlisted",
            unlisted.isEmpty(),
        )
        val stale = (allowedBuilders - found).sorted()
        assertTrue("Stale allow-list entries (no longer call OkHttpClient.Builder()): $stale", stale.isEmpty())
    }

    @Test
    fun noUnlistedUrlConnectionsInDesktopMain() {
        assertTrue("expected desktop main sources at ${mainSrc.absolutePath}", mainSrc.isDirectory)
        val pattern = Regex("""\bHttpURLConnection\b|\.openConnection\s*\(""")
        val found = mainSrc.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { pattern.containsMatchIn(stripComments(it.readText())) }
            .map(::relPath)
            .toSet()

        val unlisted = (found - allowedUrlConnections).sorted()
        assertTrue("Found HttpURLConnection / openConnection outside allow-list: $unlisted", unlisted.isEmpty())
    }

    @Test
    fun everyAllowedBuilderThatShipsInstallsOfflineModeInterceptor() {
        val shippingBuilders = allowedBuilders - "com/prism/music/AppContainer.kt"
        val missing = shippingBuilders.filter { rel ->
            val text = stripComments(File(mainSrc, rel).readText())
            val hasApp = text.contains("addInterceptor") && text.contains("OfflineMode.Interceptor")
            val hasNet = text.contains("addNetworkInterceptor") && text.contains("OfflineMode.Interceptor")
            !(hasApp && hasNet)
        }.sorted()
        assertTrue(
            "These OkHttpClient.Builder() files must install OfflineMode.Interceptor as BOTH application and network interceptor: $missing",
            missing.isEmpty(),
        )
    }
}
