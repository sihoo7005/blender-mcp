package com.sihoo.blendermcp

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class SceneStore(context: Context) {
    private val appContext = context.applicationContext
    private val file = AtomicFile(File(appContext.filesDir, "scene.json"))
    private val recovery = AtomicFile(File(appContext.filesDir, "scene-recovery.json"))
    private val packed = AtomicFile(File(appContext.filesDir, "scene.packed"))
    private val packedRecovery = AtomicFile(File(appContext.filesDir, "scene-recovery.packed"))

    @Synchronized fun save(scene: Scene) {
        writePacked(packed, scene)
    }

    fun hasSaved() = exists(packed) || exists(file)
    fun hasRecovery() = exists(packedRecovery) || exists(recovery)
    @Synchronized fun loadRecovery(): Scene = if (exists(packedRecovery)) readPacked(packedRecovery) else readLegacy(recovery)
    @Synchronized fun saveRecovery(scene: Scene) = writePacked(packedRecovery, scene)
    @Synchronized fun clearRecovery() { packedRecovery.delete(); recovery.delete() }
    private fun exists(target: AtomicFile) = target.baseFile.exists() || File(target.baseFile.path + ".bak").exists()
    private fun writePacked(target: AtomicFile, scene: Scene) {
        val stream = target.startWrite()
        try { SceneBinary.write(scene, stream); target.finishWrite(stream) } catch (failure: Throwable) { target.failWrite(stream); throw failure }
    }

    fun encode(scene: Scene) = SceneJson.encode(scene)
    fun encodeRemote(scene: Scene) = SceneJson.encode(scene, includeMeshes = false)
    fun decode(text: String) = SceneJson.decode(text)
    fun estimatedJsonBytes(scene: Scene): Long = 16_384L + scene.objects.sumOf{it.keys.size.toLong()*384L} + scene.objects.size.toLong() * 512L +
        scene.meshes.values.sumOf { it.vertexCount.toLong() * (if (it.hasNormals) 160L else 112L) + it.indexCount.toLong() * 16L } +
        scene.scripts.sumOf { script -> script.revisions.sumOf { it.source.toByteArray(Charsets.UTF_8).size.toLong() * 2 } + script.runs.size * 512L }

    @Synchronized fun load(): Scene = if (exists(packed)) readPacked(packed) else readLegacy(file)

    private fun readPacked(target: AtomicFile): Scene {
        val input = target.openRead()
        return input.use {
            val size = target.baseFile.length()
            val runtime = Runtime.getRuntime()
            val javaAvailable = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())
            val memory = android.app.ActivityManager.MemoryInfo()
            (appContext.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(memory)
            val snapshot = MeshMemorySnapshot(javaAvailable.coerceAtLeast(0), memory.availMem.coerceAtLeast(0))
            MeshMemoryBudget.requirePackedReadFits(snapshot, size)
            SceneBinary.read(it, size)
        }
    }

    private fun readLegacy(target: AtomicFile): Scene {
        val size = maxOf(target.baseFile.length(), File(target.baseFile.path + ".bak").length())
        val runtime = Runtime.getRuntime()
        val javaAvailable = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())
        val memory = android.app.ActivityManager.MemoryInfo()
        (appContext.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(memory)
        val available = if (memory.availMem > 0) minOf(javaAvailable * 55 / 100, memory.availMem * 12 / 100) else javaAvailable * 55 / 100
        require(size in 1..SceneBinary.MAX_BYTES && size * 8L + 16L * 1024 * 1024 <= available) { "기존 JSON 장면이 현재 메모리 예산을 초과합니다. 원본 파일은 보존됩니다." }
        return decode(target.openRead().bufferedReader(Charsets.UTF_8).use { it.readText() })
    }

}

internal object SceneJson {
    fun encode(scene: Scene, includeMeshes: Boolean = true): String = encodeInternal(scene, includeMeshes, false)
    fun encodeMetadata(scene: Scene): String = encodeInternal(scene, false, true)

    private fun encodeInternal(scene: Scene, includeMeshes: Boolean, metadataOnly: Boolean): String {
        val objects = JSONArray()
        scene.objects.forEach { obj ->
            val entry = JSONObject().put("id", obj.id).put("primitive", obj.primitive.name)
                .put("name", obj.name).put("groupId", obj.groupId).put("meshId", obj.meshId).put("parentId", obj.parentId).put("visible", obj.visible).put("position", vector(obj.position)).put("rotation", vector(obj.rotation)).put("scale", vector(obj.scale)).put("material", material(obj.material))
            if ((includeMeshes || metadataOnly) && !obj.surface.isEmpty) entry.put("surface", obj.surface.json())
            if(obj.keys.isNotEmpty() && (metadataOnly || includeMeshes)){
                val track=JSONArray()
                obj.keys.forEach { k -> track.put(JSONArray().put(k.ms).put(vector(k.position)).put(vector(k.rotation)).put(vector(k.scale))) }
                entry.put("keys",track)
            }
            objects.put(entry)
        }
        val root = JSONObject().put("version", when { metadataOnly -> 3; includeMeshes && scene.meshes.isNotEmpty() -> 2; else -> 1 }).put("objects", objects)
        if (includeMeshes && scene.meshes.isNotEmpty()) {
            val meshes = JSONObject()
            scene.meshes.forEach { (id, mesh) ->
                val positions = JSONArray(); mesh.vertices.forEach { positions.put(vector(it)) }
                val indices = JSONArray(); mesh.indices.forEach { indices.put(it) }
                val item = JSONObject().put("vertices", positions).put("indices", indices)
                mesh.normals?.let { normals -> val array = JSONArray(); normals.forEach { array.put(vector(it)) }; item.put("normals", array) }
                meshes.put(id, item)
            }
            root.put("meshes", meshes)
        }
        if ((includeMeshes || metadataOnly) && scene.pivot != PivotSettings()) root.put("pivot",scene.pivot.json())
        if ((includeMeshes || metadataOnly) && scene.groups.isNotEmpty()) root.put("groups",SceneGroups.encode(scene.groups))
        if ((includeMeshes || metadataOnly) && scene.scripts.isNotEmpty()) root.put("scripts", ScriptRecords.encode(scene.scripts))
        if (includeMeshes || metadataOnly) {
            if (scene.lighting != SceneLighting()) root.put("lighting", scene.lighting.json())
            scene.shot?.let { root.put("shot", it.json()) }
        }
        return root.toString()
    }

    fun decode(text: String): Scene = decodeInternal(text, false)
    fun decodeMetadata(text: String): Scene = decodeInternal(text, true)

    private fun decodeInternal(text: String, allowMetadata: Boolean): Scene {
        val root = JSONObject(text)
        val version = root.getInt("version")
        require(version == 1 || version == 2 || (allowMetadata && version == 3)) { "Unsupported scene version" }
        val meshes = mutableMapOf<String, TriangleMesh>()
        if (version == 2) {
            val data = root.getJSONObject("meshes")
            data.keys().forEach { id ->
                val item = data.getJSONObject(id); val v = item.getJSONArray("vertices"); val ind = item.getJSONArray("indices")
                require(v.length() in 3..65536 && ind.length() in 3..196608)
                meshes[id] = TriangleMesh((0 until v.length()).map { readVector(v.getJSONArray(it)) }, (0 until ind.length()).map {
                    val value = (ind.get(it) as? Number)?.toDouble() ?: throw IllegalArgumentException("Invalid index")
                    require(value.isFinite() && value >= 0 && value < v.length() && value == kotlin.math.floor(value)) { "Invalid index" }
                    value.toInt()
                }, if (item.has("normals")) item.getJSONArray("normals").let { n ->
                    require(n.length() == v.length()); (0 until n.length()).map { readVector(n.getJSONArray(it)) }
                } else null)
            }
        }
        val array = root.getJSONArray("objects")
        val objects = (0 until array.length()).map { i ->
            val obj = array.getJSONObject(i)
            val id = obj.getString("id")
            val primitive = Primitive.valueOf(obj.getString("primitive"))
            val name = if (obj.has("name")) obj.getString("name") else defaultObjectName(primitive, id)
            SceneObject(id, primitive, readVector(obj.getJSONArray("position")), readVector(obj.getJSONArray("rotation")), readVector(obj.getJSONArray("scale")), name, if (obj.has("groupId") && !obj.isNull("groupId")) obj.getString("groupId") else null, if (obj.has("meshId") && !obj.isNull("meshId")) obj.getString("meshId") else null, if (obj.has("material")) readMaterial(obj.getJSONObject("material")) else PbrMaterial(), if (obj.has("parentId") && !obj.isNull("parentId")) obj.getString("parentId") else null, !obj.has("visible") || obj.getBoolean("visible"), obj.optJSONObject("surface")?.let(MeshSurface::parse) ?: MeshSurface(),
                obj.optJSONArray("keys")?.let { rows ->
                    require(rows.length()<=60001)
                    List(rows.length()){j->
                        val k=rows.getJSONArray(j)
                        PoseKey(k.getInt(0),readVector(k.getJSONArray(1)),readVector(k.getJSONArray(2)),readVector(k.getJSONArray(3)))
                    }.also { track -> require(track.zipWithNext().all{it.first.ms<it.second.ms}) }
                } ?: emptyList())
        }
        require(objects.map { it.id }.toSet().size == objects.size) { "Duplicate object ID" }
        val scene = Scene(objects, meshes, if (root.has("scripts")) ScriptRecords.decode(root.getJSONArray("scripts")) else emptyList(), if(root.has("groups")) SceneGroups.decode(root.getJSONArray("groups")) else emptyMap(), if(root.has("pivot")) PivotSettings.parse(root.getJSONObject("pivot")) else PivotSettings(), root.optJSONObject("lighting")?.let(SceneLighting::parse) ?: SceneLighting(), root.optJSONObject("shot")?.let(ShotCamera::parse))
        SceneGroups.validate(scene)
        SceneEditor.validateHierarchy(scene)
        objects.forEach { if (version == 3 && allowMetadata) SceneEditor.validateFields(it) else SceneEditor.validate(scene, it) }
        return scene
    }

    private fun vector(v: Vec3) = JSONArray().put(v.x.toDouble()).put(v.y.toDouble()).put(v.z.toDouble())
    internal fun material(m: PbrMaterial) = JSONObject().put("baseColor", JSONArray().put(m.baseColor.x).put(m.baseColor.y).put(m.baseColor.z).put(m.baseColor.w))
        .put("metallic", m.metallic).put("roughness", m.roughness).put("emissive", vector(m.emissive))
    internal fun readMaterial(m: JSONObject): PbrMaterial {
        require(m.keys().asSequence().toSet() == setOf("baseColor", "metallic", "roughness", "emissive"))
        val c = m.getJSONArray("baseColor"); require(c.length() == 4)
        return PbrMaterial(Vec4(c.getDouble(0), c.getDouble(1), c.getDouble(2), c.getDouble(3)), m.getDouble("metallic"), m.getDouble("roughness"), readVector(m.getJSONArray("emissive"))).also { it.validate() }
    }
    private fun readVector(a: JSONArray) = Vec3(a.getDouble(0), a.getDouble(1), a.getDouble(2))
}
