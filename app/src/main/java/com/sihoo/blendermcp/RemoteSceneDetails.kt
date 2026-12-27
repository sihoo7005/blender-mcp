package com.sihoo.blendermcp

import org.json.JSONArray
import org.json.JSONObject

internal object RemoteSceneDetails {
    private fun objectId(params: JSONObject): String =
        (params.get("object_id") as String).also { require(it.matches(Regex("[A-Za-z0-9_-]{1,64}"))) }

    fun query(scene: Scene, command: String, params: JSONObject): JSONObject {
        if (command == "studio") {
            params.fields()
            return JSONObject().put("lighting", scene.lighting.json()).put("camera", scene.shot?.json() ?: JSONObject.NULL)
        }
        params.fields("object_id", "offset", "limit")
        val id = objectId(params)
        val (obj, mesh) = vertexMesh(scene, id)
        val count = mesh.indexCount / 3
        val offset = params.integer("offset")
        val limit = params.integer("limit")
        require(offset in 0..count && limit in 1..24)
        val end = minOf(offset + limit, count)
        val faces = JSONArray()
        for (face in offset until end) {
            val indices = faceIndices(mesh, face)
            faces.put(JSONObject().put("face_index", face).put("vertex_indices", JSONArray(indices))
                .put("positions", JSONArray(indices.map { mesh.vertices[it].array() }))
                .put("uv", JSONArray(indices.map { i -> obj.surface.uv[i]?.let { JSONArray().put(it.first).put(it.second) } ?: JSONObject.NULL }))
                .put("material", SceneJson.material(obj.surface.faces[face] ?: obj.material)))
        }
        return JSONObject().put("object_id", id).put("total", count).put("faces", faces)
            .put("next_offset", if (end < count) end else JSONObject.NULL)
            .put("texture", obj.surface.texture?.let { JSONObject().put("width", it.width).put("height", it.height) } ?: JSONObject.NULL)
    }

    fun edit(controller: SceneController, command: String, p: JSONObject, budget: Long, refresh: () -> Unit): JSONObject {
        val scene = controller.getScene()
        val action = p.get("action") as String
        if (command == "studio_edit") {
            val next = when (action) {
                "lighting" -> {
                    p.fields("action", "lighting")
                    scene.copy(lighting = SceneLighting.parse(p.getJSONObject("lighting")))
                }
                "camera" -> {
                    p.fields("action", "camera")
                    scene.copy(shot = if (p.isNull("camera")) null else ShotCamera.parse(p.getJSONObject("camera")))
                }
                else -> throw IllegalArgumentException()
            }
            controller.applyDetailEdit(next, refresh)
            return query(next, "studio", JSONObject())
        }

        val id = objectId(p)
        val (obj, mesh) = vertexMesh(scene, id)
        val surface = when (action) {
            "move_face", "move_edge", "extrude_face" -> {
                val face = p.integer("face_index")
                val edge = if (action == "move_edge") p.integer("edge").also { require(it in 0..2) } else null
                val delta = if (action == "extrude_face") {
                    p.fields("action", "object_id", "face_index", "distance")
                    null
                } else {
                    if (edge == null) p.fields("action", "object_id", "face_index", "delta")
                    else p.fields("action", "object_id", "face_index", "edge", "delta")
                    p.getJSONArray("delta").vec3()
                }
                controller.editMeshGeometry(id, face, edge, delta, if (delta == null) p.number("distance") else null, budget, refresh)
                return JSONObject().put("object_id", id).put("face_index", face)
            }
            "face_material" -> {
                p.fields("action", "object_id", "face_index", "material")
                val face = p.integer("face_index")
                faceIndices(mesh, face)
                obj.surface.copy(faces = if (p.isNull("material")) obj.surface.faces - face
                    else obj.surface.faces + (face to SceneJson.readMaterial(p.getJSONObject("material"))))
            }
            "uv" -> {
                p.fields("action", "object_id", "coordinates")
                val coordinates = p.getJSONObject("coordinates")
                require(coordinates.length() in 1..256)
                val uv = obj.surface.uv.toMutableMap()
                for (key in coordinates.keys()) {
                    val index = key.toInt()
                    require(index.toString() == key && index in 0 until mesh.vertexCount)
                    if (coordinates.isNull(key)) uv.remove(index)
                    else uv[index] = coordinates.getJSONArray(key).uvPair()
                }
                obj.surface.copy(uv = uv.toMap())
            }
            "texture" -> {
                p.fields("action", "object_id", "texture")
                obj.surface.copy(texture = if (p.isNull("texture")) null else TextureImage.parse(p.getJSONObject("texture")))
            }
            else -> throw IllegalArgumentException()
        }
        val next = SceneEditor.update(scene, obj.copy(surface = surface))
        if (surface.hasAppearance && surface != obj.surface) {
            require(mesh.vertexCount * 64L + mesh.indexCount * 8L <= budget) { "vertex_memory_budget" }
        }
        controller.applyDetailEdit(next, refresh)
        return JSONObject().put("object_id", id)
    }
}
