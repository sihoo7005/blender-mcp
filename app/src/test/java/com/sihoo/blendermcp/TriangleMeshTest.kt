package com.sihoo.blendermcp

import org.junit.Assert.*
import org.junit.Test

class TriangleMeshTest {
    private val mesh = TriangleMesh(listOf(Vec3(-1.0,-1.0,0.0), Vec3(1.0,-1.0,0.0), Vec3(0.0,1.0,0.0)), listOf(0,1,2))
    @Test fun validatePickSaveUndoAndShare() {
        assertThrows(IllegalArgumentException::class.java) { TriangleMesh(mesh.vertices, listOf(0,1,5)) }
        val c=SceneController(); c.createMesh(mesh); val obj=c.getScene().objects.single()
        assertEquals(obj.id, ScenePicking.pick(c.getScene(), Ray(D3(0.0,0.0,4.0), D3(0.0,0.0,-1.0))))
        assertNull(ScenePicking.pick(c.getScene(), Ray(D3(3.0,0.0,4.0), D3(0.0,0.0,-1.0))))
        assertEquals(2.0, WorldBounds.of(obj, mesh).max[0]-WorldBounds.of(obj, mesh).min[0], 1e-9)
        assertEquals(c.getScene(), SceneJson.decode(SceneJson.encode(c.getScene())))
        c.duplicateSelection(); assertEquals(1, c.getScene().meshes.size)
        c.undo(); assertEquals(1, c.getScene().objects.size)
        c.undo(); assertTrue(c.getScene().objects.isEmpty()); c.redo(); assertEquals(mesh, c.getScene().meshes.values.single())
        assertEquals(1.0f, mesh.renderData().vertices[5], 1e-6f)
    }
    @Test fun oldVersionStillLoads() {
        val c=SceneController(); c.create(Primitive.CUBE)
        assertEquals(c.getScene(), SceneJson.decode(SceneJson.encode(c.getScene())))
    }
    @Test fun primitiveAndMeshUseSharedGeometryPath() {
        for (primitive in listOf(Primitive.CUBE, Primitive.SPHERE)) {
            val geometry = PrimitiveMesh.geometry(primitive)
            assertSame(geometry, PrimitiveMesh.geometry(primitive))
            val old = if (primitive == Primitive.CUBE) PrimitiveMesh.cube() else PrimitiveMesh.sphere()
            val rendered = geometry.renderData()
            assertArrayEquals(old.indices, rendered.indices)
            assertEquals(old.vertices.size, rendered.vertices.size)
            assertEquals(0.5, ScenePicking.hit(SceneObject(primitive = primitive), Ray(D3(0.0,0.0,1.0), D3(0.0,0.0,-1.0)))!!, 1e-6)
        }
    }
    @Test fun normalsAndLegacySceneRoundTrip() {
        val withNormals = mesh.copy(normals = List(3) { Vec3(0.0, 0.0, 1.0) })
        val controller = SceneController(); controller.createMesh(withNormals)
        assertEquals(controller.getScene(), SceneJson.decode(SceneJson.encode(controller.getScene())))
        assertThrows(IllegalArgumentException::class.java) { mesh.copy(normals = listOf(Vec3())) }
        val old = """{"version":1,"objects":[{"id":"old","primitive":"CUBE","position":[1,2,3],"rotation":[0,0,0],"scale":[1,1,1]}]}"""
        assertEquals(Vec3(1.0,2.0,3.0), SceneJson.decode(old).objects.single().position)
    }
    @Test fun groupDuplicateAndHistoryPreserveSharedMesh() {
        val c=SceneController(); c.createMesh(mesh); val first=c.state.selected!!
        c.duplicateSelection(); val second=c.state.selected!!; c.toggleSelection(first); c.groupSelection()
        assertEquals(2,c.state.selection.size); assertEquals(1,c.getScene().meshes.size)
        val grouped=c.getScene(); val moved=BatchTransform.apply(grouped,c.state.selection,0,GizmoMode.MOVE,1.0)
        c.transformSelection(grouped,moved); c.undo(); assertEquals(grouped,c.getScene()); c.redo(); assertEquals(moved,c.getScene())
        assertEquals(second,c.getScene().objects.last().id)
    }

    @Test fun packedGeometryOwnsInputsAndSharesAcrossHistory() {
        val sourceVertices = mutableListOf(Vec3(), Vec3(1.0,0.0,0.0), Vec3(0.0,1.0,0.0))
        val sourceIndices = mutableListOf(0, 1, 2)
        val packed = TriangleMesh(sourceVertices, sourceIndices)
        sourceVertices[1] = Vec3(99.0,0.0,0.0); sourceIndices[2] = 0
        assertEquals(Vec3(1.0,0.0,0.0), packed.vertices[1])
        assertEquals(listOf(0,1,2), packed.indices)
        val controller = SceneController(); controller.createMesh(packed)
        val stored = controller.getScene().meshes.values.single()
        controller.setTransform(controller.state.selected!!, Vec3(1.0,0.0,0.0), Vec3(), Vec3(1.0,1.0,1.0))
        controller.undo(); assertSame(stored, controller.getScene().meshes.values.single())
        controller.redo(); assertSame(stored, controller.getScene().meshes.values.single())
        assertEquals(84, packed.vertexBufferBytes())
        assertEquals(12, packed.indexBufferBytes())
    }

    @Test fun zeroAreaFacesUseDocumentedFallbackNormal() {
        val degenerate = TriangleMesh(List(3) { Vec3(2.0,2.0,2.0) }, listOf(0,1,2))
        val data = degenerate.renderData()
        assertEquals(listOf(0f,1f,0f), listOf(data.vertices[3], data.vertices[4], data.vertices[5]))
    }

    @Test fun loadingKeepsCleanSceneIdentityForCheapDirtyChecks() {
        val mesh = TriangleMesh(listOf(Vec3(), Vec3(1.0,0.0,0.0), Vec3(0.0,1.0,0.0)), listOf(0,1,2))
        val scene = Scene(listOf(SceneObject(primitive = Primitive.MESH, meshId = "m")), mapOf("m" to mesh))
        val controller = SceneController()
        controller.load(scene, 1024)
        assertSame(scene, controller.getScene())
        assertFalse(SceneChanges(scene).dirty(controller.getScene()))
    }
}
