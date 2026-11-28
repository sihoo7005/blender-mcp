package com.sihoo.blendermcp

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

class SceneBinaryTest {
    private fun triangle() = TriangleMesh(listOf(Vec3(), Vec3(1.0,0.0,0.0), Vec3(0.0,1.0,0.0)), listOf(0,1,2))

    @Test fun packedSceneRoundTripsMeshesAndSavedScripts() {
        val mesh = triangle()
        val objectId = "object-1"
        val scene = Scene(
            listOf(SceneObject(id = "parent", primitive = Primitive.CUBE), SceneObject(id = objectId, primitive = Primitive.MESH, meshId = "mesh-1", parentId = "parent", visible = false)),
            mapOf("mesh-1" to mesh),
            listOf(SavedScript("script-1", listOf(ScriptRevision(1, "model.output(model.list())")), listOf(ScriptRun(1, listOf(objectId)))))
        )
        val bytes = ByteArrayOutputStream().use { output -> SceneBinary.write(scene, output); output.toByteArray() }
        val loaded = SceneBinary.read(ByteArrayInputStream(bytes), bytes.size.toLong())
        assertEquals(scene, loaded)
        assertNotSame(mesh, loaded.meshes.getValue("mesh-1"))
    }

    @Test fun rejectsTruncatedPayloadWrongLengthAndChecksum() {
        val scene = SceneController().also { it.createMesh(triangle()) }.getScene()
        val bytes = ByteArrayOutputStream().use { output -> SceneBinary.write(scene, output); output.toByteArray() }
        assertFails { SceneBinary.read(ByteArrayInputStream(bytes.copyOf(bytes.size - 1)), (bytes.size - 1).toLong()) }
        assertFails { SceneBinary.read(ByteArrayInputStream(bytes), bytes.size.toLong() - 1) }
        val corrupt = bytes.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        assertFails { SceneBinary.read(ByteArrayInputStream(corrupt), corrupt.size.toLong()) }
    }

    @Test fun rejectsDeclaredHugeMeshBeforeAllocatingItsArrays() {
        val metadata = SceneJson.encodeMetadata(Scene()).toByteArray(Charsets.UTF_8)
        val hostile = ByteArrayOutputStream().use { output ->
            DataOutputStream(output).apply {
                write(byteArrayOf(0x42,0x4d,0x43,0x50,0x4d,0x53,0x48,0x33)); writeInt(1)
                writeInt(metadata.size); write(metadata); writeInt(1)
                writeInt(1); writeByte('m'.code); writeInt(1_000_000); writeInt(3_000_000); writeBoolean(false)
            }
            output.toByteArray()
        }
        assertFails { SceneBinary.read(ByteArrayInputStream(hostile), hostile.size.toLong()) }
    }

    @Test fun legacyJsonV1AndV2RemainReadable() {
        val v1 = """{"version":1,"objects":[{"id":"old-cube","primitive":"CUBE","position":[0,0,0],"rotation":[0,0,0],"scale":[1,1,1]}]}"""
        assertEquals(Primitive.CUBE, SceneJson.decode(v1).objects.single().primitive)
        val v2 = """{"version":2,"objects":[{"id":"old-mesh","primitive":"MESH","meshId":"m","position":[0,0,0],"rotation":[0,0,0],"scale":[1,1,1]}],"meshes":{"m":{"vertices":[[0,0,0],[1,0,0],[0,1,0]],"indices":[0,1,2]}}}"""
        assertEquals(triangle(), SceneJson.decode(v2).meshes.getValue("m"))
    }

    private fun assertFails(block: () -> Unit) {
        try { block(); fail("Expected invalid packed scene") } catch (_: Exception) { }
    }
}
