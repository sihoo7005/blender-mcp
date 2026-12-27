package com.sihoo.blendermcp

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class VertexEditTest {
    @Test fun movingSharedVertexPreservesOtherObjectAndRoundTrips() {
        val mesh = TriangleMesh(listOf(Vec3(), Vec3(x = 1.0), Vec3(z = 1.0)), listOf(0, 1, 2))
        val first = SceneObject(id = "first", primitive = Primitive.MESH, meshId = "shared")
        val second = first.copy(id = "second")
        val original = Scene(listOf(first, second), mapOf("shared" to mesh))
        val controller = SceneController(original)
        val position = Vec3(y = 0.5)

        controller.moveVertex(first.id, 0, position, Long.MAX_VALUE)
        val edited = controller.getScene()
        val (objectAfter, meshAfter) = vertexMesh(edited, first.id)
        assertEquals(first, objectAfter.copy(meshId = first.meshId))
        assertEquals(position, vertexPosition(meshAfter, 0))
        assertEquals(mesh.indices, meshAfter.indices)
        assertSame(mesh, vertexMesh(edited, second.id).second)

        controller.undo()
        assertSame(original, controller.getScene())
        controller.redo()
        assertSame(edited, controller.getScene())
        val bytes = ByteArrayOutputStream().also { SceneBinary.write(edited, it) }.toByteArray()
        assertEquals(edited, SceneBinary.read(ByteArrayInputStream(bytes), bytes.size.toLong()))
    }

    @Test fun rejectedVertexEditPreservesScene() {
        val mesh = TriangleMesh(listOf(Vec3(), Vec3(x = 1.0), Vec3(z = 1.0)), listOf(0, 1, 2))
        val obj = SceneObject(primitive = Primitive.MESH, meshId = "mesh")
        val original = Scene(listOf(obj), mapOf("mesh" to mesh))
        val controller = SceneController(original)

        val invalidIndex = runCatching { controller.moveVertex(obj.id, 3, Vec3(), Long.MAX_VALUE) }
        val invalidPosition = runCatching { controller.moveVertex(obj.id, 1, Vec3(x = Double.NaN), Long.MAX_VALUE) }
        assertEquals("vertex_index_out_of_range", invalidIndex.exceptionOrNull()?.message)
        assertEquals("invalid_vertex_position", invalidPosition.exceptionOrNull()?.message)
        assertSame(original, controller.getScene())
    }
}
