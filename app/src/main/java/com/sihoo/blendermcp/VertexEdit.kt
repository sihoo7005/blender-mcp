package com.sihoo.blendermcp

internal fun vertexMesh(scene: Scene, id: String): Pair<SceneObject, TriangleMesh> {
    val obj = requireNotNull(scene.objects.find { it.id == id }) { "object_not_found" }
    require(id in SceneHierarchy.visibleIds(scene)) { "object_hidden" }
    val mesh = requireNotNull(scene.meshes[obj.meshId]) { "mesh_required" }
    return obj to mesh
}

internal fun vertexPosition(mesh: TriangleMesh, index: Int): Vec3 {
    require(index in 0 until mesh.vertexCount) { "vertex_index_out_of_range" }
    return mesh.vertices[index]
}

internal fun faceIndices(mesh: TriangleMesh, face: Int): List<Int> {
    require(face in 0 until mesh.indexCount / 3) { "face_index_out_of_range" }
    return List(3) { mesh.indexAt(face * 3 + it) }
}
