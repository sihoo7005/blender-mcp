package com.sihoo.blendermcp

import org.junit.Assert.*
import org.junit.Test

class RemoteCommandTest {
    @Test fun executeAndUndo() {
        val c = SceneController(); val h = RemoteCommandHandler(c)
        val obj = h.execute(RemoteCommand.Create(Primitive.CUBE)).objects.single()
        h.execute(RemoteCommand.Transform(obj.id, Vec3(2.0, 0.0, 0.0), Vec3(), Vec3(1.0, 1.0, 1.0)))
        assertEquals(2.0, c.getScene().objects.single().position.x, 0.0)
        c.undo(); assertEquals(0.0, c.getScene().objects.single().position.x, 0.0)
        h.execute(RemoteCommand.Delete(obj.id)); assertTrue(c.getScene().objects.isEmpty()); c.undo(); assertEquals(1, c.getScene().objects.size)
    }
}
