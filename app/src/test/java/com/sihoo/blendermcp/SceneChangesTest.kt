package com.sihoo.blendermcp

import org.junit.Assert.*
import org.junit.Test

class SceneChangesTest {
    @Test fun savedBaselineTracksUndoAndUnknownFile() {
        val c = SceneController(); val changes = SceneChanges(c.getScene())
        assertFalse(changes.dirty(c.getScene()))
        c.create(Primitive.CUBE); assertTrue(changes.dirty(c.getScene()))
        changes.saved = c.getScene(); assertFalse(changes.dirty(c.getScene()))
        c.undo(); assertTrue(changes.dirty(c.getScene()))
        c.redo(); assertFalse(changes.dirty(c.getScene()))
        changes.saved = null; assertTrue(changes.dirty(c.getScene()))
    }
}
