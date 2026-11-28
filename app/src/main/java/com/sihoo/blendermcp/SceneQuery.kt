package com.sihoo.blendermcp

import org.json.JSONArray
import org.json.JSONObject

internal object SceneQuery {
    private const val MAX_RESPONSE_BYTES = 30000
    fun query(scene: Scene, action: String, offset: Int, limit: Int, primitive: String?, requestId: String): JSONObject {
        require(action in setOf("summary", "list") && offset >= 0 && limit in 1..100)
        require(primitive == null || primitive in setOf("CUBE", "SPHERE", "MESH"))
        if (action == "summary") return JSONObject().put("scene_version", 1).put("object_count", scene.objects.size).put("group_count", SceneGroups.all(scene).size).put("mesh_count",scene.meshes.size).put("vertex_count",scene.meshes.values.sumOf{it.vertexCount.toLong()}).put("index_count",scene.meshes.values.sumOf{it.indexCount.toLong()}).put("scene_revision", JSONObject.NULL)
        val objects = scene.objects.filter { primitive == null || it.primitive.name == primitive }
        val items = JSONArray()
        fun vector(v: Vec3) = JSONArray().put(v.x).put(v.y).put(v.z)
        fun result(next: Int?) = JSONObject().put("scene_version", 1).put("total", objects.size).put("objects", items)
            .put("next_offset", next ?: JSONObject.NULL).put("scene_revision", JSONObject.NULL)
        var index = offset.coerceAtMost(objects.size)
        while (index < objects.size && items.length() < limit) {
            val obj = objects[index]
            val mesh=obj.meshId?.let{scene.meshes[it]}
            val item = JSONObject().put("vertexCount",mesh?.vertexCount ?: JSONObject.NULL).put("indexCount",mesh?.indexCount ?: JSONObject.NULL).put("id", obj.id).put("name", obj.name).put("primitive", obj.primitive.name)
                .put("parentId", obj.parentId ?: JSONObject.NULL).put("visible", obj.visible)
                .put("groupId", obj.groupId ?: JSONObject.NULL).put("meshId", obj.meshId ?: JSONObject.NULL)
                .put("position", vector(obj.position)).put("rotation", vector(obj.rotation)).put("scale", vector(obj.scale))
                .put("material", JSONObject().put("baseColor", JSONArray().put(obj.material.baseColor.x).put(obj.material.baseColor.y).put(obj.material.baseColor.z).put(obj.material.baseColor.w)).put("metallic", obj.material.metallic).put("roughness", obj.material.roughness).put("emissive", vector(obj.material.emissive)))
            items.put(item)
            val candidate = JSONObject().put("id", requestId).put("ok", true).put("result", result(index + 1)).toString().toByteArray(Charsets.UTF_8).size
            if (candidate > MAX_RESPONSE_BYTES) { items.remove(items.length()-1); require(items.length() > 0) { "scene_item_too_large" }; break }
            index++
        }
        return result(if (index < objects.size) index else null)
    }
}
