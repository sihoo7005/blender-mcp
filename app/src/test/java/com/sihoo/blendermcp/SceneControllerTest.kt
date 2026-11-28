package com.sihoo.blendermcp

import org.junit.Assert.*
import org.junit.Test

class SceneControllerTest {
    @Test fun editsUndoRedoAndBranch() {
        val c = SceneController()
        c.create(Primitive.CUBE)
        val id = c.state.selected!!
        c.setTransform(id, Vec3(2.0, 0.0, 0.0), Vec3(), Vec3(1.0, 1.0, 1.0))
        c.delete(id)
        assertNull(c.state.selected)
        c.undo(); assertEquals(id, c.state.selected); assertEquals(2.0, c.getScene().objects.single().position.x, 0.0)
        c.undo(); assertEquals(0.0, c.getScene().objects.single().position.x, 0.0)
        c.redo(); assertEquals(2.0, c.getScene().objects.single().position.x, 0.0)
        c.create(Primitive.SPHERE); assertFalse(c.canRedo)
        c.undo(); assertEquals(id, c.state.selected)
    }
    @Test fun restoreHistoryAndLoadUndo() {
        val a = SceneController(); a.create(Primitive.CUBE); a.create(Primitive.SPHERE); a.undo()
        val b = SceneController(); b.restore(a.state, a.history(), a.redoHistory())
        assertTrue(b.canRedo); b.redo(); assertEquals(2, b.getScene().objects.size)
        b.load(Scene()); assertTrue(b.getScene().objects.isEmpty())
        b.undo(); assertEquals(2, b.getScene().objects.size)
    }
    @Test(expected = IllegalArgumentException::class) fun rejectInvalidScale() {
        val c = SceneController(); c.create(Primitive.CUBE)
        c.setTransform(c.state.selected!!, Vec3(), Vec3(), Vec3(0.0, 1.0, 1.0))
    }
}
