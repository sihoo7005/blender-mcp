package com.sihoo.blendermcp

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.floor

/** Parse untrusted isolated-process output off the UI thread, before applying a batch. */
internal object ScriptResultParser {
    class LimitExceeded(val current: Int, val maximum: Int, val unit: String) : IllegalArgumentException("snapshot_too_large")
    const val MAX_SNAPSHOT_BYTES = ScriptLimits.SNAPSHOT
    fun snapshotBudget(): Int {
        val r = Runtime.getRuntime()
        val available = r.maxMemory() - (r.totalMemory() - r.freeMemory())
        return (available / 8).coerceIn(0, MAX_SNAPSHOT_BYTES.toLong()).toInt()
    }
    fun snapshot(scene: Scene, targets: Set<String>? = null, maxBytes: Int = MAX_SNAPSHOT_BYTES): String {
        require(maxBytes in 0..MAX_SNAPSHOT_BYTES)
        if (targets?.isEmpty() == true) return "[]"
        if (maxBytes < 2) throw LimitExceeded(2, maxBytes, "bytes")
        val byId = scene.objects.associateBy { it.id }
        val ids = targets?.toMutableSet()
        if (ids != null) {
            require(ids.all { it in byId }) { "scope_target_not_found" }
            targets.forEach { id ->
                var parent = byId.getValue(id).parentId
                while (parent != null) { ids.add(parent); parent = requireNotNull(byId[parent]).parentId }
            }
        }
        val selected = if (ids == null) scene.objects else scene.objects.filter { it.id in ids }

        fun vec(v: Vec3) = JSONArray().put(v.x).put(v.y).put(v.z)
        fun material(m: PbrMaterial) = JSONObject().put("baseColor", JSONArray().put(m.baseColor.x).put(m.baseColor.y).put(m.baseColor.z).put(m.baseColor.w))
            .put("metallic", m.metallic).put("roughness", m.roughness).put("emissive", vec(m.emissive))
        val out = StringBuilder("[")
        var bytes = 2
        selected.forEach { o ->
            val mesh = o.meshId?.let { scene.meshes[it] }
            val item = JSONObject().put("id", o.id).put("name", o.name).put("vertexCount",mesh?.vertexCount ?: JSONObject.NULL).put("indexCount",mesh?.indexCount ?: JSONObject.NULL)
            .put("primitive", o.primitive.name).put("parentId", o.parentId ?: JSONObject.NULL).put("visible", o.visible).put("groupId", o.groupId ?: JSONObject.NULL).put("meshId", o.meshId ?: JSONObject.NULL).put("position", vec(o.position))
            .put("rotation", vec(o.rotation)).put("scale", vec(o.scale)).also { if (o.material != PbrMaterial()) it.put("material", material(o.material)) }.toString()
            val separator = if (out.length > 1) 1 else 0
            bytes += item.toByteArray(Charsets.UTF_8).size + separator
            if (bytes > maxBytes) throw LimitExceeded(bytes, maxBytes, "bytes")
            if (separator != 0) out.append(',')
            out.append(item)
        }
        return out.append(']').toString()
    }
    fun parseChanges(output: String, batchSize: Int? = null, meshLimit: Int = ScriptLimits.MESHES, geometry: RunGeometryLimits = RunGeometryLimits()): ScriptBatch {
        require(output.toByteArray(Charsets.UTF_8).size <= ScriptRuntime.MAX_RESULT_BYTES)
        val root = JSONObject(output)
        require(root.keys().asSequence().toSet() == setOf("changes", "output"))
        val arr = root.getJSONArray("changes")
        require(arr.length() <= geometry.changes)
        var vertices = 0L; var indices = 0L; var meshes = 0
        fun id(o: JSONObject): String = (o.get("id") as? String)?.also {
            require(it.matches(Regex("(?:[A-Za-z0-9_-]{1,64}|~[0-9]{1,3})")))
        } ?: error("invalid_id")
        fun vec(o: JSONObject, key: String): Vec3? {
            if (!o.has(key)) return null
            val a = o.getJSONArray(key); require(a.length() == 3)
            val n = (0..2).map { i -> (a.get(i) as? Number)?.toDouble()?.also {
                require(it.isFinite() && kotlin.math.abs(it) <= 1_000_000.0)
            } ?: error("invalid_number") }
            return Vec3(n[0], n[1], n[2])
        }
        val changes = (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            when (o.getString("op")) {
                "mesh" -> {
                    val packed = o.has("packed")
                    val fields = setOf("op", "id", "name") + (if (packed) setOf("packed") else setOf("vertices", "indices")) + (if (batchSize != null) setOf("group") else emptySet())
                    if (o.keys().asSequence().toSet() !in setOf(fields, fields + "position"))
                        throw ScriptValidationException("invalid_fields", i)
                    val group = if (batchSize != null) (o.get("group") as? Int)?.also { require(it in 0 until batchSize) } ?: error("invalid_group") else null
                    require(++meshes <= meshLimit)
                    val vc = if (packed) o.getJSONObject("packed").getInt("vertex_count") else o.getJSONArray("vertices").length()
                    val ic = if (packed) o.getJSONObject("packed").getInt("index_count") else o.getJSONArray("indices").length()
                    require(vc in 3..ScriptLimits.VERTICES && ic in 3..ScriptLimits.INDICES && ic % 3 == 0)
                    vertices += vc; indices += ic
                    if (vertices > geometry.vertices || indices > geometry.indices) throw ScriptValidationException("mesh_limit", i)
                    try { ScriptChange.Mesh(id(o), if (packed) decodePacked(o, vc, ic) else decodeMesh(o, i), group, vec(o, "position")) }
                    catch (e: ScriptValidationException) { throw e }
                    catch (_: Exception) { throw ScriptValidationException("invalid_mesh", i) }
                }
                "transform" -> {
                    require(o.keys().asSequence().toSet() == setOf("op", "id", "transform"))
                    val t = o.getJSONObject("transform")
                    require(t.length() > 0 && t.keys().asSequence().all { it in setOf("position", "rotation", "scale") })
                    ScriptChange.Transform(id(o), vec(t,"position"), vec(t,"rotation"), vec(t,"scale"))
                }
                "rename" -> { require(o.keys().asSequence().toSet() == setOf("op", "id", "name")); ScriptChange.Rename(id(o), validateObjectName(o.get("name") as? String ?: error("invalid_name"))) }
                "material" -> { require(o.keys().asSequence().toSet() == setOf("op", "id", "material")); ScriptChange.Material(id(o), material(o.getJSONObject("material"))) }
                "delete" -> { require(o.keys().asSequence().toSet() == setOf("op", "id")); ScriptChange.Delete(id(o)) }
                "parent" -> {
                    require(o.keys().asSequence().toSet() == setOf("op", "id", "parentId"))
                    val parent = if (o.isNull("parentId")) null else id(JSONObject().put("id", o.get("parentId")))
                    ScriptChange.Parent(id(o), parent)
                }
                "visible" -> { require(o.keys().asSequence().toSet() == setOf("op", "id", "visible")); ScriptChange.Visible(id(o), o.get("visible") as? Boolean ?: error("invalid_visible")) }
                else -> error("invalid_operation")
            }
        }
        if (batchSize != null) {
            require(root.getJSONArray("output").length() == batchSize)
            val groups = changes.filterIsInstance<ScriptChange.Mesh>().map { requireNotNull(it.group) }
            require(groups.zipWithNext().all { (a, b) -> a <= b })
        }
        require(JSONArray().put(root.get("output")).toString().toByteArray(Charsets.UTF_8).size <= if (batchSize != null) 6144 else 8192) { "output_too_large" }
        return ScriptBatch(changes, root.get("output"))
    }
    private fun decodePacked(o: JSONObject, vc: Int, ic: Int): MeshDraft {
        val p = o.getJSONObject("packed")
        require(p.keys().asSequence().toSet() == setOf("vertex_count", "index_count", "data"))
        require(p.get("vertex_count") is Int && p.get("index_count") is Int)
        val expected = vc * 24 + ic * 4
        val data = p.getString("data")
        require(data.length == (expected + 2) / 3 * 4)
        val bytes = java.util.Base64.getDecoder().decode(data)
        require(bytes.size == expected)
        val buffer = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val positions = DoubleArray(vc * 3) { buffer.double }
        val indices = IntArray(ic) { buffer.int }
        return MeshDraft(validateObjectName(o.getString("name")), TriangleMesh.takeOwnership(positions, indices))
    }
    fun parse(output: String): List<MeshDraft> = parse(output, null)

    private fun parse(output: String, objectOffset: Int?): List<MeshDraft> {
        require(output.toByteArray(Charsets.UTF_8).size <= ScriptRuntime.MAX_RESULT_BYTES) { "result_too_large" }
        val entries = JSONArray(output)
        require(entries.length() in 1..ScriptLimits.MESHES) { "invalid_object_count" }
        var vertexCount = 0L
        var indexCount = 0L
        return (0 until entries.length()).map { i ->
            val objectIndex = (objectOffset ?: 0) + i
            val obj = entries.getJSONObject(i)
            if (obj.keys().asSequence().toSet() != setOf("name", "vertices", "indices")) throw ScriptValidationException("invalid_fields", objectIndex)
            val name = obj.get("name") as? String ?: throw ScriptValidationException("invalid_name", objectIndex)
            val vertices = obj.getJSONArray("vertices"); val indices = obj.getJSONArray("indices")
            vertexCount += vertices.length(); indexCount += indices.length()
            if (vertices.length() !in 3..ScriptLimits.VERTICES || indices.length() < 3 || indices.length() % 3 != 0 ||
                vertexCount > ScriptLimits.VERTICES || indexCount > ScriptLimits.INDICES) throw ScriptValidationException("mesh_limit", objectIndex)
            decodeMesh(obj, objectIndex)
        }
    }
    private fun decodeMesh(obj: JSONObject, objectIndex: Int): MeshDraft {
            val name = obj.get("name") as? String ?: throw ScriptValidationException("invalid_name", objectIndex)
            val vertices = obj.getJSONArray("vertices"); val indices = obj.getJSONArray("indices")
            fun number(array: JSONArray, index: Int, vertexIndex: Int? = null, indexIndex: Int? = null): Double {
                val value = (array.get(index) as? Number)?.toDouble() ?: throw ScriptValidationException("invalid_number", objectIndex, vertexIndex, indexIndex)
                if (!value.isFinite() || kotlin.math.abs(value) > 1_000_000.0)
                    throw ScriptValidationException("invalid_number", objectIndex, vertexIndex, indexIndex)
                return value
            }
            val points = DoubleArray(vertices.length()*3)
            for (j in 0 until vertices.length()) {
                val p = vertices.optJSONArray(j) ?: throw ScriptValidationException("invalid_vertex", objectIndex, j)
                if (p.length() != 3) throw ScriptValidationException("invalid_vertex", objectIndex, j)
                for (d in 0..2) points[j*3+d] = number(p,d,j)
            }
            val triangles = IntArray(indices.length()) { j ->
                val value = number(indices,j,indexIndex=j)
                if (value < 0 || value >= vertices.length() || value != floor(value)) throw ScriptValidationException("invalid_index", objectIndex, indexIndex=j)
                value.toInt()
            }
            return try { MeshDraft(validateObjectName(name), TriangleMesh.takeOwnership(points, triangles)) }
            catch (_: Exception) { throw ScriptValidationException("invalid_triangle_mesh", objectIndex) }
    }
}

internal sealed interface ScriptChange {
    data class Mesh(val handle: String, val draft: MeshDraft, val group: Int? = null, val position: Vec3? = null) : ScriptChange
    data class Transform(val id: String, val position: Vec3?, val rotation: Vec3?, val scale: Vec3?) : ScriptChange
    data class Rename(val id: String, val name: String) : ScriptChange
    data class Material(val id: String, val material: PbrMaterial) : ScriptChange
    data class Delete(val id: String) : ScriptChange
    data class Parent(val id: String, val parentId: String?) : ScriptChange
    data class Visible(val id: String, val visible: Boolean) : ScriptChange
}
internal data class ScriptBatch(val changes: List<ScriptChange>, val output: Any,
                                val executionMs: Long? = null, val validationMs: Long? = null)

internal fun material(o: JSONObject): PbrMaterial {
    require(o.keys().asSequence().toSet() == setOf("baseColor", "metallic", "roughness", "emissive"))
    fun vector(key: String, size: Int): List<Double> {
        val array = o.getJSONArray(key); require(array.length() == size)
        return (0 until size).map { i -> (array.get(i) as? Number)?.toDouble()?.also { require(it.isFinite()) } ?: error("invalid_material") }
    }
    val c = vector("baseColor", 4); val e = vector("emissive", 3)
    return PbrMaterial(Vec4(c[0],c[1],c[2],c[3]), o.getDouble("metallic"), o.getDouble("roughness"), Vec3(e[0],e[1],e[2])).also { it.validate() }
}
