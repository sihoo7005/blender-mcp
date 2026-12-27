package com.sihoo.blendermcp

import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.sqrt

data class TextureImage(val width: Int, val height: Int, val rgba: String) {
    init {
        require(width in 1..64 && height in 1..64 && rgba.length <= 21848)
        require(pixels().size == width * height * 4)
    }

    internal fun pixels(): ByteArray = Base64.getDecoder().decode(rgba)
    internal fun json() = JSONObject().put("width", width).put("height", height).put("rgba_base64", rgba)

    companion object {
        internal fun parse(p: JSONObject): TextureImage {
            p.fields("width", "height", "rgba_base64")
            return TextureImage(p.integer("width"), p.integer("height"), p.get("rgba_base64") as String)
        }
    }
}

data class MeshSurface(
    val faces: Map<Int, PbrMaterial> = emptyMap(),
    val uv: Map<Int, Pair<Double, Double>> = emptyMap(),
    val texture: TextureImage? = null
) {
    internal val isEmpty get() = faces.isEmpty() && uv.isEmpty() && texture == null
    internal val hasAppearance get() = faces.isNotEmpty() || texture != null

    internal fun validate(mesh: TriangleMesh) {
        require(faces.size <= 256 && uv.size <= 4096)
        require(faces.keys.all { it in 0 until mesh.indexCount / 3 } && uv.keys.all { it in 0 until mesh.vertexCount })
        faces.values.forEach(PbrMaterial::validate)
        require(uv.values.all { (u, v) -> u in -1000.0..1000.0 && v in -1000.0..1000.0 })
    }

    internal fun json() = JSONObject()
        .put("faces", JSONObject().also { out -> faces.forEach { (i, value) -> out.put(i.toString(), SceneJson.material(value)) } })
        .put("uv", JSONObject().also { out -> uv.forEach { (i, value) -> out.put(i.toString(), JSONArray().put(value.first).put(value.second)) } })
        .put("texture", texture?.json() ?: JSONObject.NULL)

    companion object {
        internal fun parse(p: JSONObject): MeshSurface {
            p.fields("faces", "uv", "texture")
            val faces = p.getJSONObject("faces")
            val uv = p.getJSONObject("uv")
            require(faces.length() <= 256 && uv.length() <= 4096)
            return MeshSurface(faces.keys().asSequence().associate { it.toInt() to SceneJson.readMaterial(faces.getJSONObject(it)) },
                uv.keys().asSequence().associate { it.toInt() to uv.getJSONArray(it).uvPair() },
                if (p.isNull("texture")) null else TextureImage.parse(p.getJSONObject("texture")))
        }
    }
}

data class ShotCamera(val eye: Vec3, val target: Vec3, val fov: Double) {
    init {
        require(fov in 10.0..120.0)
        require((eye.components() + target.components()).all { it in -1e6..1e6 })
        require(distance() in .1..CameraNavigation.FAR)
    }

    private fun distance(): Double {
        val d = eye.d3() - target.d3()
        return sqrt(d.dot(d))
    }

    internal fun pose(): ObservationPose {
        val offset = eye.d3() - target.d3()
        val distance = distance()
        return ObservationPose(target.d3(), atan2(offset.x, offset.z), asin((offset.y / distance).coerceIn(-1.0, 1.0)),
            distance, .1, CameraNavigation.FAR)
    }

    internal fun json() = JSONObject().put("eye", eye.array()).put("target", target.array()).put("fov_degrees", fov)

    companion object {
        internal fun parse(p: JSONObject): ShotCamera {
            p.fields("eye", "target", "fov_degrees")
            return ShotCamera(p.getJSONArray("eye").vec3(), p.getJSONArray("target").vec3(), p.number("fov_degrees"))
        }
    }
}

data class SceneLighting(
    val direction: Vec3 = Vec3(-.5, -1.0, -.7),
    val color: Vec3 = Vec3(1.0, 1.0, 1.0),
    val intensity: Double = 110_000.0,
    val ambient: Double = 30_000.0,
    val background: Vec3 = Vec3(.07, .09, .12)
) {
    init {
        require(direction.components().all { it in -1e6..1e6 } && direction.d3().dot(direction.d3()) > 1e-12)
        require((color.components() + background.components()).all { it in 0.0..1.0 })
        require(intensity in 0.0..200_000.0 && ambient in 0.0..100_000.0)
    }

    internal fun json() = JSONObject().put("direction", direction.array()).put("color", color.array())
        .put("intensity", intensity).put("ambient", ambient).put("background", background.array())

    companion object {
        internal fun parse(p: JSONObject): SceneLighting {
            p.fields("direction", "color", "intensity", "ambient", "background")
            return SceneLighting(p.getJSONArray("direction").vec3(), p.getJSONArray("color").vec3(),
                p.number("intensity"), p.number("ambient"), p.getJSONArray("background").vec3())
        }
    }
}

internal fun JSONObject.fields(vararg names: String) = require(keys().asSequence().toSet() == names.toSet())
internal fun JSONObject.integer(key: String) = get(key) as? Int ?: throw IllegalArgumentException()
internal fun JSONObject.number(key: String) = (get(key) as? Number)?.toDouble() ?: throw IllegalArgumentException()
private fun JSONArray.number(index: Int) = (get(index) as? Number)?.toDouble() ?: throw IllegalArgumentException()
internal fun JSONArray.vec3(): Vec3 {
    require(length() == 3)
    return Vec3(number(0), number(1), number(2))
}
internal fun JSONArray.uvPair(): Pair<Double, Double> {
    require(length() == 2)
    return number(0) to number(1)
}
internal fun Vec3.components() = listOf(x, y, z)
internal fun Vec3.array() = JSONArray().put(x).put(y).put(z)
internal fun Vec3.d3() = D3(x, y, z)

internal fun Scene.validateSurfaceBudget() {
    require(objects.sumOf { (it.surface.uv.size + it.surface.faces.size).toLong() } <= 8192 &&
        objects.sumOf { it.surface.texture?.rgba?.length?.toLong() ?: 0L } <= 524288) { "surface_budget" }
}
