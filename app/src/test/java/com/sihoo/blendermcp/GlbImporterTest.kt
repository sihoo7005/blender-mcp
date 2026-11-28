package com.sihoo.blendermcp

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.io.ByteArrayOutputStream

class GlbImporterTest {
    private val fixture by lazy { javaClass.classLoader!!.getResourceAsStream("glb/hierarchy-material.glb")!!.use { it.readBytes() } }

    @Test fun importsIndexedTriangleWithParentAndChildTransformsAndPbr() {
        val drafts = GlbImporter.parse(fixture)
        assertEquals(1, drafts.size)
        val draft = drafts.single()
        assertEquals(listOf(Vec3(1.0,4.0,3.0), Vec3(2.0,4.0,3.0), Vec3(1.0,5.0,3.0)), draft.mesh.vertices)
        assertEquals(listOf(0,1,2), draft.mesh.indices)
        assertEquals(listOf(Vec3(0.0,0.0,1.0), Vec3(0.0,0.0,1.0), Vec3(0.0,0.0,1.0)), draft.mesh.normals)
        assertEquals(.75, draft.material.metallic, 0.0)
        assertEquals(.25, draft.material.roughness, 0.0)
        assertEquals(.4, draft.material.baseColor.y, 0.0)
        assertNotNull(draft.groupId)
    }

    @Test fun rejectsExternalBuffersAndOutOfBoundsAccessors() {
        val external = rewriteJson(fixture) { it.getJSONArray("buffers").getJSONObject(0).put("uri", "https://invalid.example/model.bin") }
        assertFails { GlbImporter.parse(external) }
        val outOfBounds = rewriteJson(fixture) { it.getJSONArray("accessors").getJSONObject(2).put("count", 4) }
        assertFails { GlbImporter.parse(outOfBounds) }
        val countOverflow = rewriteJson(fixture) { it.getJSONArray("accessors").getJSONObject(0).put("count", Int.MAX_VALUE) }
        assertFails { GlbImporter.parse(countOverflow) }
    }

    @Test fun supportsNonIndexedPrimitivesAndExplicitNodeMatrix() {
        val transformed = rewriteJson(fixture) { json ->
            val node = json.getJSONArray("nodes").getJSONObject(1)
            node.remove("translation")
            node.put("matrix", org.json.JSONArray("[1,0,0,0,0,1,0,0,0,0,1,0,0,2,0,1]"))
            val primitive = json.getJSONArray("meshes").getJSONObject(0).getJSONArray("primitives").getJSONObject(0)
            primitive.remove("indices")
            json.getJSONArray("meshes").getJSONObject(0).getJSONArray("primitives").put(JSONObject(primitive.toString()))
        }
        val drafts = GlbImporter.parse(transformed)
        assertEquals(2, drafts.size)
        assertEquals(listOf(0,1,2), drafts.first().mesh.indices)
        assertEquals(Vec3(1.0,4.0,3.0), drafts.first().mesh.vertices.first())
        assertEquals(drafts[0].groupId, drafts[1].groupId)
    }

    @Test fun sceneBatchIsUndoableAndRejectsStaleSceneWithoutPartialApply() {
        val drafts = GlbImporter.parse(fixture)
        val controller = SceneController()
        val original = controller.getScene()
        val ids = controller.createMeshBatch(original, drafts)
        assertEquals(1, ids.size)
        assertEquals(drafts.single().groupId, controller.getScene().objects.single().groupId)
        assertEquals(.75, controller.getScene().objects.single().material.metallic, 0.0)
        controller.undo()
        assertTrue(controller.getScene().objects.isEmpty())

        val stale = controller.getScene()
        controller.create(Primitive.CUBE)
        val before = controller.getScene()
        assertFails { controller.createMeshBatch(stale, drafts) }
        assertSame(before, controller.getScene())
        assertEquals(1, controller.getScene().objects.size)
    }

    @Test fun rejectsBadMagicAndExternalImageReferences() {
        val corrupt = fixture.copyOf().also { it[0] = 0 }
        assertFails { GlbImporter.parse(corrupt) }
        val externalImage = rewriteJson(fixture) { it.put("images", org.json.JSONArray().put(JSONObject().put("uri", "file:///private.png"))) }
        assertFails { GlbImporter.parse(externalImage) }
    }

    @Test fun cancellationDoesNotReturnPartialDraftsAndProgressIsBounded() {
        var progress = 0
        val drafts = GlbImporter.parse(fixture, progress = { current, maximum ->
            assertTrue(current in 0..maximum)
            progress++
        })
        assertEquals(1, drafts.size)
        assertTrue(progress >= 1)
        try {
            GlbImporter.parse(fixture, cancelled = { true })
            fail("Expected cancellation")
        } catch (_: IllegalStateException) { }
    }

    @Test fun importsUint32IndicesAbove65535AndRoundTripsUndoWithSharedGeometry() {
        val bytes = largeIndexedGlb(100_000)
        val drafts = GlbImporter.parse(bytes)
        val mesh = drafts.single().mesh
        assertEquals(100_000, mesh.vertexCount)
        assertEquals(99_999, mesh.indices.last())
        assertEquals(99_999, mesh.renderData().indices.last())
        assertEquals(100_000 * 28, mesh.vertexBufferBytes())
        assertEquals(3 * 4, mesh.indexBufferBytes())

        val controller = SceneController()
        val ids = controller.createImportedMeshBatch(controller.getScene(), drafts, 100_000_000L)
        val scene = controller.getScene()
        val stored = scene.meshes.values.single()
        val packed = ByteArrayOutputStream().use { output -> SceneBinary.write(scene, output); output.toByteArray() }
        assertEquals(scene, SceneBinary.read(ByteBufferInput(packed), packed.size.toLong()))
        controller.undo(); assertTrue(controller.getScene().objects.isEmpty())
        controller.redo(); assertSame(stored, controller.getScene().meshes.values.single())
        assertEquals(1, ids.size)
    }

    @Test fun structuralCeilingsStillHaveDynamicOperationBudget() {
        val snapshot = MeshMemorySnapshot(30L * 1024 * 1024, 1024L * 1024 * 1024)
        assertFails { MeshMemoryBudget.requireFits(snapshot, 1_000_000, 65_537, 3) }
        assertTrue(MeshMemoryBudget.requiredPeakBytes(0, 65_537, 3) > MeshMemoryBudget.requiredPackedReadBytes(1_000_000))
        assertFails { TriangleMesh(listOf(Vec3(), Vec3(1.0,0.0,0.0), Vec3(0.0,1.0,0.0)), listOf(0,1,Int.MAX_VALUE)) }
    }

    private fun rewriteJson(source: ByteArray, edit: (JSONObject) -> Unit): ByteArray {
        val input = ByteBuffer.wrap(source).order(ByteOrder.LITTLE_ENDIAN)
        input.position(12); val jsonLength = input.int; input.int
        val json = JSONObject(ByteArray(jsonLength).also(input::get).toString(Charsets.UTF_8).trim())
        val binLength = input.int; input.int; val bin = ByteArray(binLength).also(input::get)
        edit(json)
        var encoded = json.toString().toByteArray(Charsets.UTF_8)
        encoded += ByteArray((4 - encoded.size % 4) % 4) { 0x20 }
        val total = 12 + 8 + encoded.size + 8 + bin.size
        return ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x46546C67); putInt(2); putInt(total)
            putInt(encoded.size); putInt(0x4E4F534A); put(encoded)
            putInt(bin.size); putInt(0x004E4942); put(bin)
        }.array()
    }
    private fun largeIndexedGlb(vertexCount: Int): ByteArray {
        val positionBytes = Math.multiplyExact(vertexCount, 12)
        val bin = ByteBuffer.allocate(positionBytes + 12).order(ByteOrder.LITTLE_ENDIAN)
        bin.putFloat((vertexCount - 3) * 12, 0f); bin.putFloat((vertexCount - 3) * 12 + 4, 0f); bin.putFloat((vertexCount - 3) * 12 + 8, 0f)
        bin.putFloat((vertexCount - 2) * 12, 1f); bin.putFloat((vertexCount - 2) * 12 + 4, 0f); bin.putFloat((vertexCount - 2) * 12 + 8, 0f)
        bin.putFloat((vertexCount - 1) * 12, 0f); bin.putFloat((vertexCount - 1) * 12 + 4, 1f); bin.putFloat((vertexCount - 1) * 12 + 8, 0f)
        bin.position(positionBytes); bin.putInt(vertexCount - 3); bin.putInt(vertexCount - 2); bin.putInt(vertexCount - 1)
        val json = JSONObject()
            .put("asset", JSONObject().put("version", "2.0"))
            .put("scene", 0)
            .put("scenes", org.json.JSONArray().put(JSONObject().put("nodes", org.json.JSONArray().put(0))))
            .put("nodes", org.json.JSONArray().put(JSONObject().put("mesh", 0)))
            .put("meshes", org.json.JSONArray().put(JSONObject().put("primitives", org.json.JSONArray().put(JSONObject()
                .put("attributes", JSONObject().put("POSITION", 0)).put("indices", 1)))))
            .put("buffers", org.json.JSONArray().put(JSONObject().put("byteLength", bin.capacity())))
            .put("bufferViews", org.json.JSONArray()
                .put(JSONObject().put("buffer", 0).put("byteOffset", 0).put("byteLength", positionBytes))
                .put(JSONObject().put("buffer", 0).put("byteOffset", positionBytes).put("byteLength", 12)))
            .put("accessors", org.json.JSONArray()
                .put(JSONObject().put("bufferView", 0).put("componentType", 5126).put("count", vertexCount).put("type", "VEC3"))
                .put(JSONObject().put("bufferView", 1).put("componentType", 5125).put("count", 3).put("type", "SCALAR")))
        var encoded = json.toString().toByteArray(Charsets.UTF_8)
        encoded += ByteArray((4 - encoded.size % 4) % 4) { 0x20 }
        val total = 12 + 8 + encoded.size + 8 + bin.capacity()
        return ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x46546C67); putInt(2); putInt(total)
            putInt(encoded.size); putInt(0x4E4F534A); put(encoded)
            putInt(bin.capacity()); putInt(0x004E4942); put(bin.array())
        }.array()
    }
    private fun ByteBufferInput(bytes: ByteArray) = java.io.ByteArrayInputStream(bytes)
    private fun assertFails(block: () -> Unit) { try { block(); fail("Expected validation failure") } catch (_: IllegalArgumentException) {} }
}
