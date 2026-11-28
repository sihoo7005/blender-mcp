package com.sihoo.blendermcp

import com.dokar.quickjs.QuickJsException
import org.json.JSONObject
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ScriptSafetyTest {
    @Test fun javascriptAndSafetyFailuresAreDistinct() {
        val error = assertThrows(ScriptReportedException::class.java) { runBlocking { ScriptRuntime.execute("throw Error('test');") } }
        assertEquals("JavaScript Error", error.detail.message)
        assertEquals("runtime", error.detail.stage)
        assertEquals("script_error", ScriptSafety.runtimeFailure(error))
        assertEquals("script_error", ScriptSafety.runtimeFailure(error))
        val syntax = assertThrows(ScriptReportedException::class.java) { runBlocking { ScriptRuntime.execute("const = ;") } }
        assertEquals("script_error", ScriptSafety.runtimeFailure(syntax))
        val thrownString = assertThrows(ScriptReportedException::class.java) { runBlocking { ScriptRuntime.execute("throw 'ordinary';") } }
        assertEquals("script_error", ScriptSafety.runtimeFailure(thrownString))
        assertFalse(ScriptSafety.disables("script_error"))
        assertFalse(ScriptSafety.disables("invalid_result"))
        assertFalse(ScriptSafety.disables("cancelled"))
        assertFalse(ScriptSafety.disables("scene_conflict_or_invalid_result"))
        assertTrue(ScriptSafety.disables("sandbox_timeout"))
        assertTrue(ScriptSafety.disables("sandbox_terminated"))
        assertTrue(ScriptSafety.disables("sandbox_failure"))
        assertEquals("sandbox_failure", ScriptSafety.runtimeFailure(QuickJsException("InternalError: out of memory")))
        assertEquals("sandbox_failure", ScriptSafety.runtimeFailure(IllegalStateException("unexpected")))
        assertEquals("sandbox_failure", ScriptSafety.runtimeFailure(QuickJsException("")))
    }

    @Test fun validationErrorsAreLocatedAndRedacted() {
        val error = assertThrows(ScriptReportedException::class.java) {
            runBlocking { ScriptRuntime.execute("model.mesh('bad', [[0,0,0],[1,0,0],[0,1,0]], [0,1,9]);") }
        }
        assertEquals("invalid_index", error.detail.message)
        assertEquals("validation", error.detail.stage)
        assertEquals(2, error.detail.indexIndex)
        val safe = ScriptSafety.safeMessage("token=abcd1234 secret password")
        assertFalse(safe.contains("abcd1234"))
        assertFalse(safe.contains("\n"))
        val runtime = ScriptSafety.fromRuntimeJson(JSONObject("""{"kind":"TypeError","message":"Bearer abcdef123456789012345678901234567890","script_index":2,"line":3,"column":8,"stack_frames":1}"""))
        assertEquals(2, runtime.codeIndex)
        assertEquals(3, runtime.line)
        assertFalse(runtime.message.contains("abcdef"))
    }
}
