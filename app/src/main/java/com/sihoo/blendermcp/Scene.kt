package com.sihoo.blendermcp

import java.util.UUID

data class Vec3(val x: Double = 0.0, val y: Double = 0.0, val z: Double = 0.0)
data class Vec4(val x: Double, val y: Double, val z: Double, val w: Double)
data class PbrMaterial(
    val baseColor: Vec4 = Vec4(.35, .65, .9, 1.0),
    val metallic: Double = 0.0,
    val roughness: Double = .7,
    val emissive: Vec3 = Vec3()
) {
    fun validate() {
        require(listOf(baseColor.x, baseColor.y, baseColor.z, baseColor.w).all { it.isFinite() && it in 0.0..1.0 }) { "Base color/alpha must be between 0 and 1" }
        require(metallic.isFinite() && metallic in 0.0..1.0) { "Metallic must be between 0 and 1" }
        require(roughness.isFinite() && roughness in 0.0..1.0) { "Roughness must be between 0 and 1" }
        require(listOf(emissive.x, emissive.y, emissive.z).all { it.isFinite() && it in 0.0..100.0 }) { "Emissive must be between 0 and 100" }
    }
}
enum class Primitive { CUBE, SPHERE, MESH }
fun defaultObjectName(primitive: Primitive, id: String) = "${when (primitive) { Primitive.CUBE -> "큐브"; Primitive.SPHERE -> "구"; Primitive.MESH -> "메시" }} ${id.take(6)}"
fun validateObjectName(name: String): String {
    val result = name.trim()
    require(result.isNotEmpty() && result.length <= 60 && result.none { it.isISOControl() }) { "이름은 1~60자의 일반 문자여야 합니다" }
    return result
}
data class SceneObject(
    val id: String = UUID.randomUUID().toString(),
    val primitive: Primitive,
    val position: Vec3 = Vec3(),
    val rotation: Vec3 = Vec3(),
    val scale: Vec3 = Vec3(1.0, 1.0, 1.0),
    val name: String = defaultObjectName(primitive, id),
    val groupId: String? = null,
    val meshId: String? = null,
    val material: PbrMaterial = PbrMaterial(),
    val parentId: String? = null,
    val visible: Boolean = true,
    val surface: MeshSurface = MeshSurface(),
    val keys: List<PoseKey> = emptyList()
)
data class MeshDraft(
    val name: String,
    val mesh: TriangleMesh,
    val position: Vec3 = Vec3(),
    val rotation: Vec3 = Vec3(),
    val scale: Vec3 = Vec3(1.0, 1.0, 1.0),
    val material: PbrMaterial = PbrMaterial(),
    val groupId: String? = null
)
data class ScriptRevision(val version: Int, val source: String)
data class ScriptRun(val version: Int, val createdIds: List<String>, val mode: String = "append", val targetIds: List<String> = emptyList(), val removedIds: List<String> = emptyList())
data class SavedScript(val id: String, val revisions: List<ScriptRevision>, val runs: List<ScriptRun> = emptyList())
data class Scene(val objects: List<SceneObject> = emptyList(), val meshes: Map<String, TriangleMesh> = emptyMap(), val scripts: List<SavedScript> = emptyList(), val groups: Map<String,SceneGroup> = emptyMap(), val pivot: PivotSettings = PivotSettings(), val lighting: SceneLighting = SceneLighting(), val shot: ShotCamera? = null)

/** The same operations can later be called by the UI or an authenticated adapter. */
object SceneEditor {
    fun setVisibility(scene: Scene, id: String, visible: Boolean): Scene {
        require(scene.objects.any { it.id == id }) { "객체를 찾을 수 없습니다" }
        return scene.copy(objects = scene.objects.map { if (it.id == id) it.copy(visible = visible) else it })
    }
    fun add(scene: Scene, primitive: Primitive): Scene {
        require(primitive != Primitive.MESH)
        return scene.copy(objects = scene.objects + SceneObject(primitive = primitive))
    }
    fun remove(scene: Scene, id: String): Scene = remove(scene, setOf(id))
    fun remove(scene: Scene, ids: Set<String>): Scene {
        require(scene.objects.none { it.id !in ids && it.parentId in ids }) { "자식 객체가 남아 있는 부모는 삭제할 수 없습니다" }
        return scene.copy(objects = scene.objects.filterNot { it.id in ids })
    }
    fun update(scene: Scene, obj: SceneObject): Scene {
        require(scene.objects.any { it.id == obj.id }) { "Object not found" }
        validate(scene, obj)
        return scene.copy(objects = scene.objects.map { if (it.id == obj.id) obj else it })
    }
    fun validate(scene: Scene, obj: SceneObject) {
        validateFields(obj)
        require(if (obj.primitive == Primitive.MESH) obj.meshId != null && scene.meshes.containsKey(obj.meshId) else obj.meshId == null) { "Invalid mesh reference" }
        if (!obj.surface.isEmpty) obj.surface.validate(requireNotNull(scene.meshes[obj.meshId]))
        require(obj.parentId != obj.id && (obj.parentId == null || scene.objects.any { it.id == obj.parentId })) { "Invalid parent" }
    }
    fun validateHierarchy(scene: Scene, maxDepth: Int = 64) {
        val byId = scene.objects.associateBy { it.id }
        require(byId.size == scene.objects.size) { "Duplicate object ID" }
        scene.objects.forEach { obj ->
            var parent = obj.parentId
            var depth = 0
            val seen = mutableSetOf(obj.id)
            while (parent != null) {
                require(seen.add(parent)) { "Parent cycle" }
                parent = requireNotNull(byId[parent]) { "Missing parent" }.parentId
                require(++depth <= maxDepth) { "Hierarchy too deep" }
            }
        }
    }
    internal fun validateFields(obj: SceneObject) {
        require(validateObjectName(obj.name) == obj.name) { "Invalid name" }
        require(listOf(obj.position, obj.rotation, obj.scale).all { v ->
            listOf(v.x, v.y, v.z).all { it.isFinite() && kotlin.math.abs(it) <= Float.MAX_VALUE.toDouble() }
        }) { "Transform must fit renderer range" }
        obj.material.validate()
    }
}
