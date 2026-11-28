package com.sihoo.blendermcp

import kotlin.math.*

internal data class Bounds(val min: DoubleArray, val max: DoubleArray) {
    fun center(axis: Int) = (min[axis] + max[axis]) / 2.0
    fun overlapsOtherAxes(other: Bounds, axis: Int) = (0..2).filter { it != axis }
        .all { min[it] <= other.max[it] && other.min[it] <= max[it] }
}

internal object WorldBounds {
    fun ofMatrix(obj: SceneObject, matrix: DoubleArray, mesh: TriangleMesh? = null): Bounds {
        val min = DoubleArray(3) { Double.POSITIVE_INFINITY }; val max = DoubleArray(3) { Double.NEGATIVE_INFINITY }
        if (obj.primitive == Primitive.MESH && mesh != null) {
            for (i in 0 until mesh.vertexCount) {
                val p = WorldTransforms.transform(matrix, D3(mesh.vertexX(i), mesh.vertexY(i), mesh.vertexZ(i)), 1.0)
                val xyz = doubleArrayOf(p.x,p.y,p.z)
                for (axis in 0..2) { min[axis] = kotlin.math.min(min[axis],xyz[axis]); max[axis] = kotlin.math.max(max[axis],xyz[axis]) }
            }
        } else {
            for (axis in 0..2) {
                val terms = doubleArrayOf(matrix[axis]*.5, matrix[4+axis]*.5, matrix[8+axis]*.5)
                val extent = if (obj.primitive == Primitive.CUBE) terms.sumOf { abs(it) } else sqrt(terms.sumOf { it*it })
                min[axis] = matrix[12+axis]-extent; max[axis] = matrix[12+axis]+extent
            }
        }
        return Bounds(min,max)
    }
    fun of(obj: SceneObject, mesh: TriangleMesh? = null): Bounds {
        val (rx, ry, rz) = listOf(obj.rotation.x, obj.rotation.y, obj.rotation.z).map(Math::toRadians)
        val sx = sin(rx); val cx = cos(rx); val sy = sin(ry); val cy = cos(ry); val sz = sin(rz); val cz = cos(rz)
        val matrix = arrayOf(
            doubleArrayOf(cz*cy, cz*sy*sx-sz*cx, cz*sy*cx+sz*sx),
            doubleArrayOf(sz*cy, sz*sy*sx+cz*cx, sz*sy*cx-cz*sx),
            doubleArrayOf(-sy, cy*sx, cy*cx)
        )
        val scale = doubleArrayOf(obj.scale.x, obj.scale.y, obj.scale.z)
        val position = doubleArrayOf(obj.position.x, obj.position.y, obj.position.z)
        if (obj.primitive == Primitive.MESH && mesh != null) {
            val min = DoubleArray(3) { Double.POSITIVE_INFINITY }; val max = DoubleArray(3) { Double.NEGATIVE_INFINITY }
            for (vertex in 0 until mesh.vertexCount) {
                for (i in 0..2) {
                    val x = position[i] + matrix[i][0]*scale[0]*mesh.vertexX(vertex) + matrix[i][1]*scale[1]*mesh.vertexY(vertex) + matrix[i][2]*scale[2]*mesh.vertexZ(vertex)
                    min[i] = kotlin.math.min(min[i], x); max[i] = kotlin.math.max(max[i], x)
                }
            }
            return Bounds(min, max)
        }
        val extent = DoubleArray(3) { i ->
            val components = DoubleArray(3) { j -> matrix[i][j]*scale[j]*.5 }
            if (obj.primitive == Primitive.CUBE) components.sumOf { abs(it) }
            else sqrt(components.sumOf { it*it })
        }
        return Bounds(DoubleArray(3) { position[it]-extent[it] }, DoubleArray(3) { position[it]+extent[it] })
    }
}

internal data class MagnetMatch(val targetId: String, val kind: Int, val coordinate: Double)
internal data class MagnetResult(val position: Vec3, val match: MagnetMatch?)

internal object MagnetGuide {
    fun endpoints(moving: SceneObject, target: SceneObject, axis: Int, kind: Int, meshes: Map<String, TriangleMesh> = emptyMap()): Pair<Vec3, Vec3> {
        val a = WorldBounds.of(moving, meshes[moving.meshId]); val b = WorldBounds.of(target, meshes[target.meshId])
        val plane = when (kind) { 0 -> b.center(axis); 1, 3 -> b.min[axis]; else -> b.max[axis] }
        val span = (axis + 1) % 3
        val base = doubleArrayOf(target.position.x, target.position.y, target.position.z)
        base[axis] = plane
        val end = base.copyOf()
        base[span] = min(a.min[span], b.min[span]); end[span] = max(a.max[span], b.max[span])
        return Vec3(base[0],base[1],base[2]) to Vec3(end[0],end[1],end[2])
    }
}

/** Candidate retention uses the free drag position, so pulling away releases the lock. */
internal class MagnetSession(private val moving: SceneObject, targets: List<SceneObject>,
                             private val axis: Int, private val settings: SnapSettings, private val meshes: Map<String, TriangleMesh> = emptyMap(),
                             private val matrices: Map<String, DoubleArray>? = null) {
    private val start = matrices?.get(moving.id)?.let { Vec3(it[12], it[13], it[14]) } ?: moving.position
    private val candidates: List<MagnetMatch> = if (!settings.enabled) emptyList() else {
        fun bounds(obj: SceneObject) = matrices?.get(obj.id)?.let { WorldBounds.ofMatrix(obj, it, meshes[obj.meshId]) } ?: WorldBounds.of(obj, meshes[obj.meshId])
        val movingBounds = bounds(moving)
        val startValue = when (axis) { 0 -> start.x; 1 -> start.y; else -> start.z }
        targets.filter { it.id != moving.id }.flatMap { target ->
            val bounds = bounds(target)
            if (!movingBounds.overlapsOtherAxes(bounds, axis)) emptyList() else {
                val positions = listOf(
                    bounds.center(axis)-movingBounds.center(axis),
                    bounds.min[axis]-movingBounds.min[axis], bounds.max[axis]-movingBounds.max[axis],
                    bounds.min[axis]-movingBounds.max[axis], bounds.max[axis]-movingBounds.min[axis]
                )
                positions.mapIndexed { kind, shift -> MagnetMatch(target.id, kind, startValue + shift) }
            }
        }.filter { it.coordinate.isFinite() }
    }
    private var held: MagnetMatch? = null

    fun move(delta: Double): MagnetResult {
        val free = PositionMath.drag(start, axis, delta)
        if (!settings.enabled) { held = null; return MagnetResult(free, null) }
        val detection = settings.interval.toDouble()
        val freeValue = when (axis) { 0 -> free.x; 1 -> free.y; else -> free.z }
        val current = held?.let { old -> candidates.firstOrNull { it.targetId == old.targetId && it.kind == old.kind } }
        val keep = current?.takeIf { abs(it.coordinate-freeValue) <= detection*1.5 }
        val next = keep ?: candidates.filter { abs(it.coordinate-freeValue) <= detection }
            .minWithOrNull(compareBy<MagnetMatch> { abs(it.coordinate-freeValue) }.thenBy { it.targetId }.thenBy { it.kind })
        held = next
        if (next == null) return MagnetResult(free, null)
        val position = when (axis) { 0 -> free.copy(x=next.coordinate); 1 -> free.copy(y=next.coordinate); else -> free.copy(z=next.coordinate) }
        return MagnetResult(position, next)
    }
}
