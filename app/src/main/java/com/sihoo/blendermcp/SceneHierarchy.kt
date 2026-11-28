package com.sihoo.blendermcp

internal object SceneHierarchy {
    data class Row(val obj: SceneObject, val depth: Int, val hasChildren: Boolean, val visible: Boolean)

    fun visibleIds(scene: Scene): Set<String> {
        val byId = scene.objects.associateBy { it.id }
        val result = mutableMapOf<String, Boolean>()
        val visiting = mutableSetOf<String>()
        fun visible(id: String): Boolean {
            result[id]?.let { return it }
            require(visiting.add(id)) { "Parent cycle" }
            val obj = requireNotNull(byId[id]) { "Missing parent" }
            val shown = obj.visible && (obj.parentId?.let(::visible) ?: true)
            visiting.remove(id)
            result[id] = shown
            return shown
        }
        return scene.objects.filter { visible(it.id) }.mapTo(mutableSetOf()) { it.id }
    }

    fun rows(scene: Scene, collapsed: Set<String>): List<Row> {
        val visible = visibleIds(scene)
        val children = scene.objects.groupBy { it.parentId }
        val rows = mutableListOf<Row>()
        fun append(parent: String?, depth: Int) {
            children[parent].orEmpty().forEach { obj ->
                val hasChildren = !children[obj.id].isNullOrEmpty()
                rows.add(Row(obj, depth, hasChildren, obj.id in visible))
                if (obj.id !in collapsed) append(obj.id, depth + 1)
            }
        }
        append(null, 0)
        return rows
    }
}
