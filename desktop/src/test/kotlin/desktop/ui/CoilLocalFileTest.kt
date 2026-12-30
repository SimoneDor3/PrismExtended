package desktop.ui

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A cover on disk is found whether it is named by a file URI or by "file:" and a path. */
class CoilLocalFileTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun bothWaysOfNamingAFileReachIt() {
        val file = tmp.newFile("made up cover.jpg")
        assertEquals(file, coil3.localFile(file.toURI().toString()))
        assertEquals(file, coil3.localFile("file:${file.absolutePath}"))
    }
}
