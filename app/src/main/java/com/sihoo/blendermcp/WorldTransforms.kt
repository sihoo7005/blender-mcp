package com.sihoo.blendermcp

import kotlin.math.*

/** Column-major affine matrices shared by rendering and picking. */
internal object WorldTransforms {
    fun multiply(a: DoubleArray, b: DoubleArray) = DoubleArray(16) { i ->
        val row = i % 4; val col = i / 4
        (0..3).sumOf { k -> a[k * 4 + row] * b[col * 4 + k] }
    }
    // Rz * Ry * Rx, then scale each column. Avoid five matrices and four products per object.
    private fun local(o: SceneObject): DoubleArray {
        val x=Math.toRadians(o.rotation.x);val y=Math.toRadians(o.rotation.y);val z=Math.toRadians(o.rotation.z)
        val cx=cos(x);val sx=sin(x);val cy=cos(y);val sy=sin(y);val cz=cos(z);val sz=sin(z)
        val a=o.scale.x;val b=o.scale.y;val c=o.scale.z
        return doubleArrayOf(
            cz*cy*a,sz*cy*a,-sy*a,0.0,
            (cz*sy*sx-sz*cx)*b,(sz*sy*sx+cz*cx)*b,cy*sx*b,0.0,
            (cz*sy*cx+sz*sx)*c,(sz*sy*cx-cz*sx)*c,cy*cx*c,0.0,
            o.position.x,o.position.y,o.position.z,1.0)
    }
    fun reparent(scene: Scene, id: String, parentId: String?): Scene {
        val obj = scene.objects.find { it.id == id } ?: throw IllegalArgumentException("객체를 찾을 수 없습니다")
        if (obj.parentId == parentId) return scene
        val candidate = scene.copy(objects = scene.objects.map { if (it.id == id) it.copy(parentId = parentId) else it })
        try { SceneEditor.validateHierarchy(candidate) } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("부모가 없거나 순환 또는 계층 깊이 제한을 초과합니다")
        }
        val world = calculate(scene)
        val matrix = if (parentId == null) world.getValue(id) else {
            val inverseParent = inverse(world.getValue(parentId)) ?: throw IllegalArgumentException("부모 변환의 역행렬을 구할 수 없습니다")
            multiply(inverseParent, world.getValue(id))
        }
        val updated = decompose(obj.copy(parentId = parentId), matrix)
        SceneEditor.validate(candidate, updated)
        return candidate.copy(objects = candidate.objects.map { if (it.id == id) updated else it })
    }
    fun decompose(obj: SceneObject, matrix: DoubleArray): SceneObject {
        val scales = DoubleArray(3) { c -> sqrt((0..2).sumOf { r -> matrix[c*4+r] * matrix[c*4+r] }) }
        require(scales.all { it.isFinite() && it > 1e-12 }) { "객체 변환의 크기가 0이거나 너무 작습니다" }
        val determinant = matrix[0]*(matrix[5]*matrix[10]-matrix[9]*matrix[6]) - matrix[4]*(matrix[1]*matrix[10]-matrix[9]*matrix[2]) + matrix[8]*(matrix[1]*matrix[6]-matrix[5]*matrix[2])
        if (determinant < 0) scales[0] = -scales[0]
        val r = DoubleArray(9) { i -> matrix[(i/3)*4+i%3] / scales[i/3] }
        val sy = (-r[2]).coerceIn(-1.0, 1.0)
        val y = asin(sy)
        val cy = cos(y)
        val x: Double
        val z: Double
        if (abs(cy) > 1e-8) { x = atan2(r[5], r[8]); z = atan2(r[1], r[0]) }
        else { x = atan2(-r[7], r[4]); z = 0.0 }
        val updated = obj.copy(position = Vec3(matrix[12], matrix[13], matrix[14]),
            rotation = Vec3(Math.toDegrees(x), Math.toDegrees(y), Math.toDegrees(z)), scale = Vec3(scales[0], scales[1], scales[2]))
        val reconstructed = local(updated)
        require((0..15).all { i -> abs(reconstructed[i] - matrix[i]) <= 1e-9 * maxOf(1.0, abs(matrix[i])) }) { "shear가 생겨 위치·회전·크기로 정확히 표현할 수 없습니다" }
        return updated
    }
    fun calculate(scene: Scene): Map<String, DoubleArray> {
        val objects = scene.objects.associateBy { it.id }
        val result = mutableMapOf<String, DoubleArray>()
        val visiting = mutableSetOf<String>()
        fun resolve(id: String, depth: Int): DoubleArray {
            result[id]?.let { return it }
            require(depth <= 64 && visiting.add(id)) { "Invalid hierarchy" }
            val obj = requireNotNull(objects[id]) { "Missing parent" }
            val m = obj.parentId?.let { multiply(resolve(it, depth + 1), local(obj)) } ?: local(obj)
            require(m.all { it.isFinite() && abs(it) <= Float.MAX_VALUE }) { "World transform out of range" }
            visiting.remove(id); result[id] = m
            return m
        }
        scene.objects.forEach { resolve(it.id, 0) }
        return result
    }
    fun inverse(m: DoubleArray): DoubleArray? {
        val rows = Array(4) { r -> DoubleArray(8) { c -> if (c < 4) m[c*4+r] else if (c-4 == r) 1.0 else 0.0 } }
        for (c in 0..3) {
            val pivot = (c..3).maxByOrNull { abs(rows[it][c]) } ?: return null
            if (!rows[pivot][c].isFinite() || abs(rows[pivot][c]) < 1e-12) return null
            val temp=rows[c]; rows[c]=rows[pivot]; rows[pivot]=temp
            val d=rows[c][c]; for (j in 0..7) rows[c][j] /= d
            for (r in 0..3) if (r != c) { val f=rows[r][c]; for (j in 0..7) rows[r][j] -= f*rows[c][j] }
        }
        return DoubleArray(16) { i -> rows[i%4][4+i/4] }.takeIf { it.all(Double::isFinite) }
    }
    fun transform(m: DoubleArray, v: D3, w: Double) = D3(
        m[0]*v.x+m[4]*v.y+m[8]*v.z+m[12]*w,
        m[1]*v.x+m[5]*v.y+m[9]*v.z+m[13]*w,
        m[2]*v.x+m[6]*v.y+m[10]*v.z+m[14]*w)
}
