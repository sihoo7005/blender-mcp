package com.sihoo.blendermcp

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest

/** One-file packed save format. JSON v1/v2 remains the read-only migration path. */
internal object SceneBinary {
    private val magic = byteArrayOf(0x42, 0x4d, 0x43, 0x50, 0x4d, 0x53, 0x48, 0x33)
    const val MAX_BYTES = 128L * 1024 * 1024
    private const val MAX_METADATA_BYTES = 8 * 1024 * 1024

    fun write(scene: Scene, output: OutputStream) {
        val metadata = SceneJson.encodeMetadata(scene).toByteArray(Charsets.UTF_8)
        require(metadata.size <= MAX_METADATA_BYTES)
        val vertices = scene.meshes.values.sumOf { it.vertexCount.toLong() }
        val indices = scene.meshes.values.sumOf { it.indexCount.toLong() }
        require(vertices <= TriangleMesh.MAX_VERTICES && indices <= TriangleMesh.MAX_INDICES)
        val digest = MessageDigest.getInstance("SHA-256")
        val limited = LimitOutputStream(output, MAX_BYTES)
        val buffered = BufferedOutputStream(limited, 64 * 1024)
        val hashing = DigestOutputStream(buffered, digest)
        val data = DataOutputStream(hashing)
        data.write(magic); data.writeInt(1); data.writeInt(metadata.size); data.write(metadata); data.writeInt(scene.meshes.size)
        for ((id, mesh) in scene.meshes) {
            val idBytes = id.toByteArray(Charsets.UTF_8)
            require(idBytes.size in 1..256)
            data.writeInt(idBytes.size); data.write(idBytes)
            data.writeInt(mesh.vertexCount); data.writeInt(mesh.indexCount); data.writeBoolean(mesh.hasNormals)
            mesh.writePackedContent(data)
        }
        data.flush()
        hashing.on(false)
        buffered.write(digest.digest())
        buffered.flush()
    }

    fun read(input: InputStream, sourceBytes: Long): Scene {
        require(sourceBytes in 1..MAX_BYTES) { "Packed scene exceeds storage limit" }
        val digest = MessageDigest.getInstance("SHA-256")
        val limited = LimitInputStream(input, sourceBytes)
        val buffered = BufferedInputStream(limited, 64 * 1024)
        val counting = CountingInputStream(buffered, sourceBytes)
        val hashing = DigestInputStream(counting, digest)
        val data = DataInputStream(hashing)
        val header = ByteArray(magic.size).also(data::readFully)
        require(header.contentEquals(magic) && data.readInt() == 1) { "Unsupported packed scene" }
        val metadataLength = data.readInt(); require(metadataLength in 1..MAX_METADATA_BYTES)
        require(metadataLength.toLong() + 4 + 32 <= counting.remaining) { "Packed metadata is truncated" }
        val metadata = SceneJson.decodeMetadata(ByteArray(metadataLength).also(data::readFully).toString(Charsets.UTF_8))
        val meshCount = data.readInt(); require(meshCount in 0..TriangleMesh.MAX_VERTICES)
        require(meshCount.toLong() * 14 + 32 <= counting.remaining) { "Packed mesh table is truncated" }
        val meshes = HashMap<String, TriangleMesh>(meshCount.coerceAtMost(1024))
        var totalVertices = 0L; var totalIndices = 0L
        repeat(meshCount) {
            val idLength = data.readInt(); require(idLength in 1..256)
            val id = ByteArray(idLength).also(data::readFully).toString(Charsets.UTF_8)
            require(id !in meshes)
            val vertexCount = data.readInt(); val indexCount = data.readInt(); val hasNormals = data.readBoolean()
            require(vertexCount in 3..TriangleMesh.MAX_VERTICES && indexCount in 3..TriangleMesh.MAX_INDICES && indexCount % 3 == 0)
            val payloadBytes = Math.addExact(Math.multiplyExact(vertexCount.toLong(), if (hasNormals) 48L else 24L), Math.multiplyExact(indexCount.toLong(), 4L))
            require(payloadBytes + 32 <= counting.remaining) { "Packed mesh data is truncated" }
            totalVertices = Math.addExact(totalVertices, vertexCount.toLong()); totalIndices = Math.addExact(totalIndices, indexCount.toLong())
            require(totalVertices <= TriangleMesh.MAX_VERTICES && totalIndices <= TriangleMesh.MAX_INDICES)
            val positions = DoubleArray(Math.multiplyExact(vertexCount, 3))
            val indices = IntArray(indexCount)
            val normals = if (hasNormals) DoubleArray(Math.multiplyExact(vertexCount, 3)) else null
            for (i in positions.indices) positions[i] = data.readDouble()
            for (i in indices.indices) indices[i] = data.readInt()
            normals?.let { values -> for (i in values.indices) values[i] = data.readDouble() }
            meshes[id] = TriangleMesh.takeOwnership(positions, indices, normals)
        }
        val scene = metadata.copy(meshes = meshes)
        scene.objects.forEach { SceneEditor.validate(scene, it) }
        SceneEditor.validateHierarchy(scene)
        hashing.on(false)
        val expected = ByteArray(32).also(data::readFully)
        require(MessageDigest.isEqual(expected, digest.digest()) && data.read() == -1 && counting.remaining == 0L) { "Packed scene checksum or length is invalid" }
        return scene
    }

    private class LimitOutputStream(out: OutputStream, private val max: Long) : FilterOutputStream(out) {
        private var count = 0L
        override fun write(value: Int) { ensure(1); out.write(value) }
        override fun write(bytes: ByteArray, offset: Int, length: Int) { ensure(length); out.write(bytes, offset, length) }
        private fun ensure(length: Int) { count = Math.addExact(count, length.toLong()); require(count <= max) { "Packed scene exceeds storage limit" } }
    }

    private class LimitInputStream(input: InputStream, private val max: Long) : FilterInputStream(input) {
        private var count = 0L
        override fun read(): Int { val value = `in`.read(); if (value >= 0) add(1); return value }
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int { val read = `in`.read(bytes, offset, length); if (read > 0) add(read); return read }
        private fun add(length: Int) { count = Math.addExact(count, length.toLong()); require(count <= max) { "Packed scene exceeds storage limit" } }
    }

    private class CountingInputStream(input: InputStream, size: Long) : FilterInputStream(input) {
        var remaining = size
            private set
        override fun read(): Int {
            val value = `in`.read()
            if (value >= 0) remaining--
            return value
        }
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            val read = `in`.read(bytes, offset, length)
            if (read > 0) remaining -= read
            return read
        }
    }
}
