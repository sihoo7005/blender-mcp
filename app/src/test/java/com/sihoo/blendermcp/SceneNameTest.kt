package com.sihoo.blendermcp

import org.junit.Assert.*
import org.junit.Test

class SceneNameTest {
    @Test fun legacyAndNamedJsonRoundTrip() {
        val old = """{"version":1,"objects":[{"id":"abc123456","primitive":"CUBE","position":[1,2,3],"rotation":[0,0,0],"scale":[1,1,1]}]}"""
        val scene = SceneJson.decode(old)
        assertEquals("큐브 abc123", scene.objects.single().name)
        val changed = scene.copy(objects=listOf(scene.objects.single().copy(name="머리")))
        assertEquals(changed, SceneJson.decode(SceneJson.encode(changed)))
    }
    @Test fun renameUndoRedoAndValidation() {
        val c = SceneController(); c.create(Primitive.SPHERE); val id = c.state.selected!!
        val original = c.getScene().objects.single().name
        c.rename(id, "  몸  "); assertEquals("몸", c.getScene().objects.single().name)
        c.undo(); assertEquals(original, c.getScene().objects.single().name)
        c.redo(); assertEquals("몸", c.getScene().objects.single().name)
        assertThrows(IllegalArgumentException::class.java) { c.rename(id, "  ") }
        assertThrows(IllegalArgumentException::class.java) { c.rename(id, "x".repeat(61)) }
        assertEquals("몸", c.getScene().objects.single().name)
    }
}
