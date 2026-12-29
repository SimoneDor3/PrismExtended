package desktop.ui.theme

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #885 (I429): Library → Playlists closed the app for anyone with a smart playlist, because it asked for an icon
 * ("AutoAwesome") that has no drawing in design/icons, and a missing drawing fails loudly when it is first drawn.
 * Every icon the Windows app asks for by name has to have its drawing.
 */
class EveryNamedIconIsDrawnTest {
    @Test fun everyIconAskedForByNameHasItsDrawing() {
        val src = File(System.getProperty("user.dir"), "src/main/kotlin")
        assertTrue("no sources at $src", src.isDirectory)
        val asked = Regex("""\bnamed\("([A-Za-z0-9_]+)"""")
        val missing = src.walkTopDown().filter { it.extension == "kt" }.flatMap { f ->
            asked.findAll(f.readText()).map { it.groupValues[1] to f.name }
        }.filter { (name, _) -> javaClass.getResource("/icons/prism/$name.svg") == null }.toList()
        assertTrue("icons with no drawing in design/icons: $missing", missing.isEmpty())
    }
}
