package com.sihoo.blendermcp

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ScriptBatchTest {
    @Test fun sequentialBatchGroupsAndUndo() = runBlocking {
        val c = SceneController(Scene(objects = listOf(SceneObject(primitive = Primitive.CUBE, groupId = "manual-group")))); val original = c.getScene()
        val codes = listOf(
            "model.mesh('one', [[0,0,0],[1,0,0],[0,1,0]], [0,1,2]);",
            "const a=model.list().find(x=>x.name==='one'); model.rename(a.id,'changed'); model.output(a.id); model.mesh('two', [[0,0,0],[1,0,0],[0,1,0]], [0,1,2]);"
        )
        val parsed = ScriptResultParser.parseChanges(ScriptRuntime.executeSources(codes, ScriptResultParser.snapshot(original), true), codes.size)
        val ids = c.applyScriptChanges(original, parsed.changes)
        assertEquals(2, ids.size); assertEquals("changed", c.getScene().objects[1].name)
        assertNotNull(c.getScene().objects[1].groupId); assertNotNull(c.getScene().objects[2].groupId)
        assertNotEquals(c.getScene().objects[1].groupId, c.getScene().objects[2].groupId)
        assertEquals("manual-group", c.getScene().objects[0].groupId)
        val after = c.getScene(); assertEquals(after, SceneJson.decode(SceneJson.encode(after)))
        c.undo(); assertEquals(original, c.getScene()); c.redo(); assertEquals(after, c.getScene())
    }
    @Test fun failureDoesNotApplyAndLimitsAreShared() = runBlocking {
        val c = SceneController(); val before = c.getScene()
        val bad = listOf("model.mesh('a',[[0,0,0],[1,0,0],[0,1,0]],[0,1,2]);", "throw Error('stop');")
        assertThrows(Exception::class.java) { runBlocking { ScriptRuntime.executeSources(bad, "[]", true) } }
        assertSame(before, c.getScene())
        assertThrows(Exception::class.java) { runBlocking { ScriptRuntime.executeSources(List(ScriptLimits.BATCH + 1) { "1" }, "[]", true) } }
        assertThrows(Exception::class.java) { runBlocking { ScriptRuntime.executeSources(listOf("x".repeat(ScriptLimits.CODE_BYTES + 1)), "[]", true) } }
        Unit
    }
}
