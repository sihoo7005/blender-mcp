package com.sihoo.blendermcp

import org.junit.Assert.*
import org.junit.Test

class MeshBatchTest {
    private fun triangle() = TriangleMesh(listOf(Vec3(), Vec3(1.0,0.0,0.0), Vec3(0.0,1.0,0.0)), listOf(0,1,2))
    @Test fun atomicBatchUndoRedoAndSave() {
        val c = SceneController(); c.create(Primitive.CUBE)
        val before = c.getScene()
        val ids = c.createMeshBatch(before, listOf(MeshDraft("첫째", triangle()), MeshDraft("둘째", triangle(), position=Vec3(2.0,0.0,0.0))))
        assertEquals(2, ids.size); assertEquals(2, ids.toSet().size)
        assertEquals(3, c.getScene().objects.size)
        val after = c.getScene()
        assertEquals(after, SceneJson.decode(SceneJson.encode(after)))
        c.undo(); assertEquals(before, c.getScene())
        c.redo(); assertEquals(after, c.getScene())
    }
    @Test fun invalidOrConflictingBatchDoesNotMutate() {
        val c = SceneController(); c.create(Primitive.CUBE)
        val before = c.getScene()
        val bad = listOf(MeshDraft("정상", triangle()), MeshDraft("", triangle()))
        assertThrows(IllegalArgumentException::class.java) { c.createMeshBatch(before, bad) }
        assertSame(before, c.getScene())
        assertThrows(IllegalArgumentException::class.java) { c.createMeshBatch(before, List(17) { MeshDraft("객체", triangle()) }) }
        assertSame(before, c.getScene())
        c.create(Primitive.SPHERE); val changed = c.getScene()
        assertThrows(IllegalArgumentException::class.java) { c.createMeshBatch(before, listOf(MeshDraft("객체", triangle()))) }
        assertSame(changed, c.getScene())
        assertThrows(IllegalArgumentException::class.java) { c.createMeshBatch(changed, listOf(MeshDraft("객체", triangle(), scale=Vec3(1.0,0.0,1.0)))) }
        assertSame(changed, c.getScene())
    }
}
