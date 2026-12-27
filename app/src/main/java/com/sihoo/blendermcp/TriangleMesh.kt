package com.sihoo.blendermcp

import java.nio.ByteBuffer
import java.io.DataOutputStream
import kotlin.math.sqrt

/** Packed immutable geometry; List properties are lazy-value compatibility views. */
class TriangleMesh private constructor(
    private val positions: DoubleArray,
    private val elementIndices: IntArray,
    private val vertexNormals: DoubleArray?
) {
    constructor(vertices: List<Vec3>, indices: List<Int>, normals: List<Vec3>? = null) : this(
        packVertices(vertices), packIndices(indices), normals?.let(::packNormals)
    )

    val vertexCount get() = positions.size / 3
    val indexCount get() = elementIndices.size
    val hasNormals get() = vertexNormals != null
    val vertices: List<Vec3> = object : AbstractList<Vec3>() {
        override val size get() = vertexCount
        override fun get(index: Int) = Vec3(vertexX(index).toDouble(), vertexY(index).toDouble(), vertexZ(index).toDouble())
    }
    val indices: List<Int> = object : AbstractList<Int>() {
        override val size get() = indexCount
        override fun get(index: Int) = indexAt(index)
    }
    val normals: List<Vec3>? = vertexNormals?.let { data -> object : AbstractList<Vec3>() {
        override val size get() = vertexCount
        override fun get(index: Int): Vec3 { require(index in 0 until vertexCount); val at = index * 3; return Vec3(data[at].toDouble(), data[at + 1].toDouble(), data[at + 2].toDouble()) }
    } }

    init { validate() }

    internal fun vertexX(index: Int) = positions[index * 3]
    internal fun vertexY(index: Int) = positions[index * 3 + 1]
    internal fun vertexZ(index: Int) = positions[index * 3 + 2]
    internal fun indexAt(index: Int) = elementIndices[index]
    internal val packedBytes get() = positions.size.toLong() * 8 + elementIndices.size.toLong() * 4 + (vertexNormals?.size?.toLong() ?: 0L) * 8
    internal fun vertexBufferBytes() = Math.multiplyExact(vertexCount, 28)
    internal fun indexBufferBytes() = Math.multiplyExact(indexCount, 4)

    internal fun writePackedContent(output: DataOutputStream) {
        for (value in positions) output.writeDouble(value)
        for (index in elementIndices) output.writeInt(index)
        vertexNormals?.let { for (value in it) output.writeDouble(value) }
    }

    internal fun fillNormals(output: FloatArray) {
        require(output.size == positions.size)
        val supplied = vertexNormals
        if (supplied != null) {
            for (i in supplied.indices step 3) putUnitNormal(output, i, supplied[i], supplied[i + 1], supplied[i + 2])
        } else {
            output.fill(0f)
            var i = 0
            while (i < elementIndices.size) {
                val a = elementIndices[i] * 3; val b = elementIndices[i + 1] * 3; val c = elementIndices[i + 2] * 3
                val ux = positions[b] - positions[a]; val uy = positions[b + 1] - positions[a + 1]; val uz = positions[b + 2] - positions[a + 2]
                val vx = positions[c] - positions[a]; val vy = positions[c + 1] - positions[a + 1]; val vz = positions[c + 2] - positions[a + 2]
                val nx = uy * vz - uz * vy; val ny = uz * vx - ux * vz; val nz = ux * vy - uy * vx
                output[a] += nx.toFloat(); output[a + 1] += ny.toFloat(); output[a + 2] += nz.toFloat()
                output[b] += nx.toFloat(); output[b + 1] += ny.toFloat(); output[b + 2] += nz.toFloat()
                output[c] += nx.toFloat(); output[c + 1] += ny.toFloat(); output[c + 2] += nz.toFloat()
                i += 3
            }
            for (i in 0 until vertexCount) {
                val at = i * 3
                putUnitNormal(output, at, output[at].toDouble(), output[at + 1].toDouble(), output[at + 2].toDouble())
            }
        }
    }

    private fun putUnitNormal(output: FloatArray, at: Int, x: Double, y: Double, z: Double) {
        val length = sqrt(x * x + y * y + z * z)
        if (length.isFinite() && length > 1e-20) {
            output[at] = (x / length).toFloat(); output[at + 1] = (y / length).toFloat(); output[at + 2] = (z / length).toFloat()
        } else { // Zero-area faces contribute no normal; vertices without a valid contribution face +Y.
            output[at] = 0f; output[at + 1] = 1f; output[at + 2] = 0f
        }
    }

    internal fun writeIndices(target: ByteBuffer) {
        require(target.remaining().toLong() >= indexCount.toLong() * 4L)
        for (index in elementIndices) target.putInt(index)
    }

    internal fun renderData(): MeshData {
        val normals = FloatArray(positions.size)
        fillNormals(normals)
        val out = FloatArray(vertexCount * 6)
        for (i in 0 until vertexCount) {
            val p = i * 3; val n = p; val o = i * 6
            val length = sqrt(normals[n] * normals[n] + normals[n + 1] * normals[n + 1] + normals[n + 2] * normals[n + 2])
            out[o] = positions[p].toFloat(); out[o + 1] = positions[p + 1].toFloat(); out[o + 2] = positions[p + 2].toFloat()
            if (length > 1e-20f && length.isFinite()) { out[o + 3] = normals[n] / length; out[o + 4] = normals[n + 1] / length; out[o + 5] = normals[n + 2] / length }
            else out[o + 4] = 1f
        }
        return MeshData(out, elementIndices.copyOf())
    }

    internal fun movedVertices(vertices: List<Int>, delta: Vec3): TriangleMesh {
        val updated = positions.copyOf()
        for (i in vertices) {
            updated[i * 3] += delta.x
            updated[i * 3 + 1] += delta.y
            updated[i * 3 + 2] += delta.z
        }
        return TriangleMesh(updated, elementIndices, null)
    }

    internal fun movedVertex(index: Int, point: Vec3): TriangleMesh {
        val updated = positions.copyOf()
        updated[index * 3] = point.x
        updated[index * 3 + 1] = point.y
        updated[index * 3 + 2] = point.z
        return TriangleMesh(updated, elementIndices, null)
    }

    internal fun extrudedFace(face: Int, distance: Double): TriangleMesh {
        val first = face * 3
        val a = elementIndices[first]
        val b = elementIndices[first + 1]
        val c = elementIndices[first + 2]
        val origin = vertices[a].d3()
        val cross = (vertices[b].d3() - origin).cross(vertices[c].d3() - origin)
        require(cross.dot(cross) > 1e-24) { "degenerate_face" }
        val delta = cross.normalized() * distance
        val updated = positions.copyOf(positions.size + 9)
        val indices = elementIndices.copyOf(elementIndices.size + 18)
        for (corner in 0..2) {
            val bottom = elementIndices[first + corner]
            val nextBottom = elementIndices[first + (corner + 1) % 3]
            val top = vertexCount + corner
            val nextTop = vertexCount + (corner + 1) % 3
            val point = vertices[bottom].d3() + delta
            updated[top * 3] = point.x
            updated[top * 3 + 1] = point.y
            updated[top * 3 + 2] = point.z
            indices[first + corner] = top
            val side = elementIndices.size + corner * 6
            intArrayOf(bottom, nextBottom, nextTop, bottom, nextTop, top).copyInto(indices, side)
        }
        return TriangleMesh(updated, indices, null)
    }

    internal fun translated(x:Double,y:Double,z:Double):TriangleMesh {
        val p=positions.copyOf(); for(i in p.indices step 3){p[i]+=x;p[i+1]+=y;p[i+2]+=z}
        return TriangleMesh(p,elementIndices,vertexNormals)
    }

    fun copy(vertices: List<Vec3> = this.vertices, indices: List<Int> = this.indices, normals: List<Vec3>? = this.normals) = TriangleMesh(vertices, indices, normals)
    operator fun component1() = vertices
    operator fun component2() = indices
    operator fun component3() = normals

    private fun validate() {
        require(positions.size % 3 == 0 && vertexCount in 3..MAX_VERTICES) { "Invalid mesh vertex count" }
        require(elementIndices.size in 3..MAX_INDICES && elementIndices.size % 3 == 0) { "Invalid mesh index count" }
        for (value in positions) require(value.isFinite() && kotlin.math.abs(value) <= 1e6) { "Invalid vertex" }
        for (index in elementIndices) require(index in 0 until vertexCount) { "Invalid mesh index" }
        vertexNormals?.let { data ->
            require(data.size == positions.size)
            for (i in 0 until vertexCount) {
                val at = i * 3; val x = data[at]; val y = data[at + 1]; val z = data[at + 2]
                require(x.isFinite() && y.isFinite() && z.isFinite() && kotlin.math.abs(x) <= 1e6 && kotlin.math.abs(y) <= 1e6 && kotlin.math.abs(z) <= 1e6 && x * x + y * y + z * z > 1e-20) { "Invalid mesh normals" }
            }
        }
    }

    override fun equals(other: Any?) = this === other || (other is TriangleMesh && positions.contentEquals(other.positions) && elementIndices.contentEquals(other.elementIndices) && when {
        vertexNormals == null -> other.vertexNormals == null
        other.vertexNormals == null -> false
        else -> vertexNormals.contentEquals(other.vertexNormals)
    })
    override fun hashCode(): Int = 31 * (31 * positions.contentHashCode() + elementIndices.contentHashCode()) + (vertexNormals?.contentHashCode() ?: 0)

    companion object {
        const val MAX_VERTICES = 1_000_000
        const val MAX_INDICES = 3_000_000

        internal fun takeOwnership(positions: DoubleArray, indices: IntArray, normals: DoubleArray? = null) = TriangleMesh(positions, indices, normals)
        private fun packVertices(values: List<Vec3>): DoubleArray {
            require(values.size in 3..MAX_VERTICES) { "Invalid mesh vertex count" }
            return DoubleArray(Math.multiplyExact(values.size, 3)).also { out -> values.forEachIndexed { i, v ->
                require(v.x.isFinite() && v.y.isFinite() && v.z.isFinite() && kotlin.math.abs(v.x) <= 1e6 && kotlin.math.abs(v.y) <= 1e6 && kotlin.math.abs(v.z) <= 1e6) { "Invalid vertex" }
                val at = i * 3; out[at] = v.x; out[at + 1] = v.y; out[at + 2] = v.z
            } }
        }
        private fun packNormals(values: List<Vec3>): DoubleArray {
            require(values.size in 3..MAX_VERTICES)
            return DoubleArray(Math.multiplyExact(values.size, 3)).also { out -> values.forEachIndexed { i, v ->
                require(v.x.isFinite() && v.y.isFinite() && v.z.isFinite() && kotlin.math.abs(v.x) <= 1e6 && kotlin.math.abs(v.y) <= 1e6 && kotlin.math.abs(v.z) <= 1e6 && v.x*v.x+v.y*v.y+v.z*v.z > 1e-20) { "Invalid mesh normals" }
                val at = i * 3; out[at] = v.x; out[at + 1] = v.y; out[at + 2] = v.z
            } }
        }
        private fun packIndices(values: List<Int>): IntArray {
            require(values.size in 3..MAX_INDICES && values.size % 3 == 0) { "Invalid mesh index count" }
            return IntArray(values.size) { i -> values[i] }
        }
    }
}
