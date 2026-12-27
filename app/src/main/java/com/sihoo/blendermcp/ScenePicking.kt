package com.sihoo.blendermcp

import kotlin.math.*

internal data class D3(val x: Double, val y: Double, val z: Double) {
    operator fun plus(v: D3) = D3(x + v.x, y + v.y, z + v.z)
    operator fun minus(v: D3) = D3(x - v.x, y - v.y, z - v.z)
    operator fun times(k: Double) = D3(x * k, y * k, z * k)
    fun dot(v: D3) = x * v.x + y * v.y + z * v.z
    fun cross(v: D3) = D3(y*v.z-z*v.y, z*v.x-x*v.z, x*v.y-y*v.x)
    fun normalized(): D3 = this * (1.0 / sqrt(dot(this)))
}
internal data class Ray(val origin: D3, val direction: D3, val min: Double = 0.0, val max: Double = Double.POSITIVE_INFINITY)

internal object ScenePicking {
    fun cameraRay(x: Float, y: Float, width: Int, height: Int, yaw: Double, pitch: Double, distance: Double, target: D3): Ray {
        require(width > 0 && height > 0)
        val offset = D3(cos(pitch) * sin(yaw), sin(pitch), cos(pitch) * cos(yaw))
        val forward = offset * -1.0
        val right = D3(cos(yaw), 0.0, -sin(yaw))
        val up = D3(-sin(pitch) * sin(yaw), cos(pitch), -sin(pitch) * cos(yaw))
        val tangent = tan(PI / 8)
        val sx = (2.0 * x / width - 1.0) * width / height * tangent
        val sy = (1.0 - 2.0 * y / height) * tangent
        val dir = (forward + right * sx + up * sy).normalized()
        val depth = dir.dot(forward)
        return Ray(target + offset * distance, dir, .1 / depth, CameraNavigation.FAR / depth)
    }

    fun pick(scene: Scene, ray: Ray): String? = nearestHit(scene, ray)?.first

    fun nearestHit(scene: Scene, ray: Ray): Pair<String, Double>? {
        val matrices = WorldTransforms.calculate(scene)
        val visible = SceneHierarchy.visibleIds(scene)
        return scene.objects.mapNotNull { obj ->
            if (obj.id !in visible) return@mapNotNull null
            hitWithMatrix(obj, ray, obj.meshId?.let { scene.meshes[it] }, matrices.getValue(obj.id))?.let { obj.id to it }
        }.minByOrNull { it.second }
    }

    internal fun hit(obj: SceneObject, ray: Ray, mesh: TriangleMesh? = null): Double? =
        hitWithMatrix(obj, ray, mesh, WorldTransforms.calculate(Scene(listOf(obj.copy(parentId = null)))).getValue(obj.id))

    private fun hitWithMatrix(obj: SceneObject, ray: Ray, mesh: TriangleMesh?, world: DoubleArray): Double? {
        val inverse = WorldTransforms.inverse(world) ?: return null
        val o = WorldTransforms.transform(inverse, ray.origin, 1.0)
        val d = WorldTransforms.transform(inverse, ray.direction, 0.0)
        if (listOf(o.x,o.y,o.z,d.x,d.y,d.z).any { !it.isFinite() }) return null
        val geometry = if (obj.primitive == Primitive.MESH) mesh ?: return null else PrimitiveMesh.geometry(obj.primitive)
        var nearest = Double.POSITIVE_INFINITY
        var i = 0
        while (i < geometry.indexCount) {
            val ai=geometry.indexAt(i)*3; val bi=geometry.indexAt(i+1)*3; val ci=geometry.indexAt(i+2)*3
            val ax=geometry.vertexX(ai/3).toDouble(); val ay=geometry.vertexY(ai/3).toDouble(); val az=geometry.vertexZ(ai/3).toDouble()
            val e1x=geometry.vertexX(bi/3)-ax; val e1y=geometry.vertexY(bi/3)-ay; val e1z=geometry.vertexZ(bi/3)-az
            val e2x=geometry.vertexX(ci/3)-ax; val e2y=geometry.vertexY(ci/3)-ay; val e2z=geometry.vertexZ(ci/3)-az
            val px=d.y*e2z-d.z*e2y; val py=d.z*e2x-d.x*e2z; val pz=d.x*e2y-d.y*e2x
            val det=e1x*px+e1y*py+e1z*pz
            if (abs(det) >= 1e-12) {
                val tx=o.x-ax; val ty=o.y-ay; val tz=o.z-az; val u=(tx*px+ty*py+tz*pz)/det
                if (u >= 0.0 && u <= 1.0) {
                    val qx=ty*e1z-tz*e1y; val qy=tz*e1x-tx*e1z; val qz=tx*e1y-ty*e1x; val v=(d.x*qx+d.y*qy+d.z*qz)/det
                    if (v >= 0.0 && u+v <= 1.0) {
                        val distance=(e2x*qx+e2y*qy+e2z*qz)/det
                        if (distance.isFinite() && distance >= ray.min && distance <= ray.max && distance < nearest) nearest = distance
                    }
                }
            }
            i += 3
        }
        return nearest.takeIf { it.isFinite() }
    }
}
