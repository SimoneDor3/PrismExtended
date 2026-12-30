package com.prism.music

import androidx.javascriptengine.EvaluationFailedException
import androidx.javascriptengine.EvaluationResultSizeLimitExceededException
import androidx.javascriptengine.IsolateTerminatedException
import androidx.javascriptengine.MemoryLimitExceededException
import androidx.javascriptengine.SandboxDeadException
import com.prism.music.data.stream.JsContextGoneException
import com.prism.music.data.stream.JsScriptException
import com.prism.music.data.stream.jsFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** I419 (1.9.1): only a sandbox Android ended is worth a fresh one at once ([jsFailure]). */
class JsFailureTest {
    @Test fun onlyAnEndedSandboxIsTriedAgain() {
        assertTrue(jsFailure(SandboxDeadException("sandbox dead")) is JsContextGoneException)
        assertTrue(jsFailure(IsolateTerminatedException("isolate closed")) is JsContextGoneException)
        assertTrue(jsFailure(EvaluationFailedException("ReferenceError")) is JsScriptException)
        for (other in listOf(MemoryLimitExceededException("heap"), EvaluationResultSizeLimitExceededException("20 MB"), RuntimeException("?"), null)) {
            val e = jsFailure(other)
            assertFalse("$other", e is JsContextGoneException || e is JsScriptException)
            assertEquals(other, e.cause)
        }
    }
}
