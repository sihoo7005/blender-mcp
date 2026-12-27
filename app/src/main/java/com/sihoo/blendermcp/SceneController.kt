package com.sihoo.blendermcp

/** UI-independent edit operations. Selection is kept with each history snapshot. */
class SceneController(initial: Scene = Scene()) {
    data class State(val scene: Scene, val selected: String? = null, val selection: Set<String> = selected?.let { setOf(it) } ?: emptySet())
    var state = State(initial)
        private set
    private val past = ArrayDeque<State>()
    private val future = ArrayDeque<State>()
    private var retainedBytesCache:Long?=null
    val canUndo get() = past.isNotEmpty()
    val canRedo get() = future.isNotEmpty()
    fun getScene() = state.scene
    fun moveKey(original:SceneObject,from:Int,to:Int){
        require(state.scene.objects.any{it===original}){"장면이 변경되었습니다"}
        if(from==to)return
        require(original.keys.none{it.ms==to}){"같은 시점에 키가 있습니다"}
        require(original.keys.any{it.ms==from})
        val keys=original.keys.map{if(it.ms==from)it.copy(ms=to) else it}.sortedBy{it.ms}
        edit(state.copy(scene=SceneEditor.update(state.scene,original.copy(keys=keys))))
    }
    fun key(id:String,ms:Int,value:PoseKey?) {
        val obj=state.scene.objects.first { it.id==id }
        require(value==null || value.ms==ms)
        val keys=(obj.keys.filterNot{it.ms==ms}+listOfNotNull(value)).sortedBy{it.ms}
        require(keys.size<=60001)
        if(keys!=obj.keys) edit(state.copy(scene=SceneEditor.update(state.scene,obj.copy(keys=keys))))
    }
    fun setVisibility(id: String, visible: Boolean) {
        edit(state.copy(scene = SceneEditor.setVisibility(state.scene, id, visible)))
    }
    fun reparent(id: String, parentId: String?) {
        val updated = WorldTransforms.reparent(state.scene, id, parentId)
        if (updated !== state.scene) edit(state.copy(scene = updated))
    }
    fun history() = past.toList()
    fun redoHistory() = future.toList()

    fun restore(current: State, undo: List<State>, redo: List<State>) {
        retainedBytesCache=null
        state = valid(current); past.clear(); future.clear()
        past.addAll(undo.takeLast(50).map(::valid)); future.addAll(redo.takeLast(50).map(::valid))
    }
    private fun valid(value: State): State {
        val ids = value.scene.objects.map { it.id }.toSet()
        val selected = value.selected?.takeIf { it in ids }
        return value.copy(selected = selected, selection = (value.selection + listOfNotNull(selected)).intersect(ids))
    }
    fun select(id: String?) {
        val obj = state.scene.objects.find { it.id == id }
        val ids = if (obj?.groupId != null) SceneGroups.members(state.scene,obj.groupId) else setOfNotNull(obj?.id)
        state = valid(state.copy(selected = obj?.id, selection = ids))
    }
    fun toggleSelection(id: String) {
        val obj = state.scene.objects.find { it.id == id } ?: return
        val ids = if (obj.groupId != null) SceneGroups.members(state.scene,obj.groupId) else setOf(id)
        val selection = if (id in state.selection) state.selection - ids else state.selection + ids
        state = valid(state.copy(selected = if (id in selection) id else selection.lastOrNull(), selection = selection))
    }
    fun duplicateSelection() {
        val groupCopies = mutableMapOf<String, String>()
        val copies = state.scene.objects.filter { it.id in state.selection }.map { obj ->
            obj.copy(id = java.util.UUID.randomUUID().toString(), groupId = obj.groupId?.let { groupCopies.getOrPut(it) { java.util.UUID.randomUUID().toString() } })
        }
        if (copies.isEmpty()) return
        val originalGroups=SceneGroups.all(state.scene)
        // Preserve all selected group ancestors whose members are entirely selected.
        for(old in groupCopies.keys.toList()){
            var parent=originalGroups[old]?.parentId
            while(parent!=null && SceneGroups.members(state.scene,parent).all{it in state.selection}){
                val id=parent;groupCopies.getOrPut(id){java.util.UUID.randomUUID().toString()}
                parent=originalGroups[id]?.parentId
            }
        }
        val copiedMetadata=groupCopies.map{(old,new)->new to originalGroups.getValue(old).let{g->SceneGroup(new,g.name,g.parentId?.let{groupCopies[it]})}}.toMap()
        val next = state.scene.copy(objects = state.scene.objects + copies, groups = state.scene.groups + copiedMetadata)
        next.validateSurfaceBudget()
        edit(State(next, copies.last().id, copies.map { it.id }.toSet()))
    }
    fun groupSelection(name: String = "새 그룹") {
        if (state.selection.size < 2) return
        val scene=state.scene; val groups=SceneGroups.all(scene)
        val selectedGroups=scene.objects.filter{it.id in state.selection}.mapNotNull{it.groupId}.toSet()
        val roots=selectedGroups.filter{g->var p=groups[g]?.parentId; var ancestor=false; while(p!=null){if(p in selectedGroups){ancestor=true;break};p=groups[p]?.parentId};!ancestor}.toSet()
        val loose=scene.objects.filter{it.id in state.selection && it.groupId==null}.map{it.id}.toSet()
        val next=SceneGroups.create(scene,name,null,loose,roots)
        edit(state.copy(scene=next,selection=state.selection))
    }
    fun ungroupSelection() {
        val groups = state.scene.objects.filter { it.id in state.selection }.mapNotNull { it.groupId }.toSet()
        if(groups.isEmpty())return
        var next=state.scene
        for(id in groups)if(id in SceneGroups.all(next))next=SceneGroups.dissolve(next,id)
        edit(state.copy(scene=next))
    }
    internal fun selectGroup(id: String) {
        val ids=SceneGroups.members(state.scene,id)
        state=valid(state.copy(selected=ids.firstOrNull(),selection=ids))
    }
    internal fun applyGroupEdit(next: Scene) {
        require(next.meshes==state.scene.meshes && next.scripts==state.scene.scripts && next.objects.map{it.id}==state.scene.objects.map{it.id})
        SceneGroups.validate(next);edit(state.copy(scene=next))
    }
    internal fun setPivot(settings:PivotSettings){edit(state.copy(scene=state.scene.copy(pivot=settings)))}
    internal fun resetOrigin(id:String,mode:OriginMode,point:Vec3?,budget:Long) {
        val next=OriginPivot.reset(state.scene,id,mode,point,budget)
        edit(state.copy(scene=next))
    }
    internal fun moveVertex(id: String, index: Int, point: Vec3, budget: Long, refresh: () -> Unit = {}) {
        val scene = state.scene
        val (obj, mesh) = vertexMesh(scene, id)
        val previous = vertexPosition(mesh, index)
        require(listOf(point.x, point.y, point.z).all { it in -1e6..1e6 }) { "invalid_vertex_position" }
        if (previous == point) return
        replaceMesh(obj, mesh, obj.surface, 0, 0, budget, refresh) { mesh.movedVertex(index, point) }
    }

    internal fun editMeshGeometry(id: String, face: Int, edge: Int?, delta: Vec3?, distance: Double?,
                                  budget: Long, refresh: () -> Unit) {
        val (obj, mesh) = vertexMesh(state.scene, id)
        val indices = faceIndices(mesh, face)
        if (delta != null) {
            require(delta.components().all { it in -1e6..1e6 })
            if (delta == Vec3()) return
            val moved = if (edge == null) indices else listOf(indices[edge], indices[(edge + 1) % 3])
            replaceMesh(obj, mesh, obj.surface, 0, 0, budget, refresh) { mesh.movedVertices(moved.distinct(), delta) }
        } else {
            require(distance != null && distance in -1e6..1e6 && distance != 0.0)
            val newUv = indices.mapIndexedNotNull { i, old -> obj.surface.uv[old]?.let { mesh.vertexCount + i to it } }
            val surface = obj.surface.copy(uv = obj.surface.uv + newUv)
            replaceMesh(obj, mesh, surface, 3, 18, budget, refresh) { mesh.extrudedFace(face, distance) }
        }
    }

    private fun replaceMesh(obj: SceneObject, mesh: TriangleMesh, surface: MeshSurface, extraVertices: Int,
                            extraIndices: Int, budget: Long, refresh: () -> Unit, build: () -> TriangleMesh) {
        val scene = state.scene
        require(mesh.packedBytes + extraVertices * 24L + extraIndices * 4L <= budget) { "vertex_memory_budget" }
        val meshId = requireNotNull(obj.meshId)
        val shared = scene.objects.any { it.id != obj.id && it.meshId == meshId }
        val addedVertices = extraVertices + if (shared) mesh.vertexCount else 0
        val addedIndices = extraIndices + if (shared) mesh.indexCount else 0
        require(scene.meshes.values.sumOf { it.vertexCount.toLong() } + addedVertices <= TriangleMesh.MAX_VERTICES &&
                scene.meshes.values.sumOf { it.indexCount.toLong() } + addedIndices <= TriangleMesh.MAX_INDICES) { "scene_mesh_limit" }
        val editedId = if (shared) java.util.UUID.randomUUID().toString() else meshId
        val next = scene.copy(meshes = scene.meshes + (editedId to build()))
        applyDetailEdit(SceneEditor.update(next, obj.copy(meshId = editedId, surface = surface)), refresh)
    }

    internal fun applyDetailEdit(scene: Scene, refresh: () -> Unit) {
        scene.validateSurfaceBudget()
        val previous = state
        if (scene == previous.scene) return
        val undo = history()
        val redo = redoHistory()
        edit(previous.copy(scene = scene))
        try {
            refresh()
        } catch (failure: Throwable) {
            restore(previous, undo, redo)
            runCatching { refresh() }
            throw IllegalArgumentException("vertex_render_failed", failure)
        }
    }

    internal fun pivotTransform(ids:Set<String>,axis:Int,mode:GizmoMode,amount:Double,active:String?,settings:PivotSettings=state.scene.pivot){
        val original=state.scene
        val next=if(mode==GizmoMode.MOVE)BatchTransform.moveWorld(original,ids,axis,amount)
            else BatchTransform.transformWorld(original,ids,axis,mode,amount,settings,active)
        transformSelection(original,next)
    }
    fun deleteSelection() {
        if (state.selection.isEmpty()) return
        edit(State(SceneEditor.remove(state.scene, state.selection)))
    }
    fun transformSelection(original: Scene, updated: Scene) {
        require(state.scene == original) { "Scene changed during drag" }
        require(original.objects.map { it.id } == updated.objects.map { it.id })
        val previous = original.objects.associateBy { it.id }
        updated.objects.forEach { obj ->
            if (obj.scale != previous.getValue(obj.id).scale) require(listOf(obj.scale.x, obj.scale.y, obj.scale.z).all { it > 0.0 && it.isFinite() })
            SceneEditor.validate(updated, obj)
        }
        edit(state.copy(scene = updated))
    }
    private fun edit(next: State) {
        val used = next.scene.objects.mapNotNull { it.meshId }.toSet()
        val scene = if (next.scene.meshes.keys == used) next.scene else next.scene.copy(meshes = next.scene.meshes.filterKeys { it in used })
        SceneGroups.validate(scene)
        val checked = valid(next.copy(scene = scene))
        if (checked == state) return
        if (past.size == 50) past.removeFirst()
        past.addLast(state); future.clear(); state = checked; retainedBytesCache=null
    }
    fun create(primitive: Primitive) {
        val scene = SceneEditor.add(state.scene, primitive)
        edit(State(scene, scene.objects.last().id))
    }
    fun createMesh(mesh: TriangleMesh) {
        val id = java.util.UUID.randomUUID().toString()
        val obj = SceneObject(primitive = Primitive.MESH, meshId = id)
        val scene = state.scene.copy(objects = state.scene.objects + obj, meshes = state.scene.meshes + (id to mesh))
        edit(State(scene, obj.id))
    }
    /** Call on the controller's owning thread after the complete batch has been prepared. */
    fun createMeshBatch(expectedScene: Scene, drafts: List<MeshDraft>): List<String> {
        require(state.scene === expectedScene) { "Scene changed while preparing batch" }
        require(drafts.size in 1..16) { "Batch must contain 1 to 16 objects" }
        require(drafts.sumOf { it.mesh.vertexCount.toLong() } <= 20_000L) { "Too many vertices" }
        require(drafts.sumOf { it.mesh.indexCount.toLong() } <= 60_000L) { "Too many indices" }
        val meshes = mutableMapOf<String, TriangleMesh>()
        val objects = drafts.map { draft ->
            val meshId = java.util.UUID.randomUUID().toString()
            val mesh = draft.mesh
            require(listOf(draft.scale.x, draft.scale.y, draft.scale.z).all { it.isFinite() && it > 0.0 }) { "Scale must be positive" }
            meshes[meshId] = mesh
            SceneObject(primitive = Primitive.MESH, meshId = meshId, name = validateObjectName(draft.name),
                position = draft.position, rotation = draft.rotation, scale = draft.scale,
                material = draft.material, groupId = draft.groupId)
        }
        val updated = state.scene.copy(objects = state.scene.objects + objects, meshes = state.scene.meshes + meshes)
        objects.forEach { SceneEditor.validate(updated, it) }
        val ids = objects.map { it.id }
        edit(State(updated, ids.last(), ids.toSet()))
        return ids
    }
    fun createImportedMeshBatch(expectedScene: Scene, drafts: List<MeshDraft>, retainedMeshBudgetBytes: Long): List<String> {
        require(state.scene === expectedScene) { "Scene changed while importing" }
        require(drafts.isNotEmpty() && state.scene.objects.size.toLong() + drafts.size <= MAX_IMPORTED_PRIMITIVES) { "Scene primitive limit exceeded" }
        val vertices = drafts.sumOf { it.mesh.vertexCount.toLong() }
        val indices = drafts.sumOf { it.mesh.indexCount.toLong() }
        require(state.scene.meshes.values.sumOf { it.vertexCount.toLong() } + vertices <= TriangleMesh.MAX_VERTICES &&
                state.scene.meshes.values.sumOf { it.indexCount.toLong() } + indices <= TriangleMesh.MAX_INDICES) { "Scene mesh limit exceeded" }
        require(retainedMeshBytes() + drafts.sumOf { it.mesh.packedBytes } <= retainedMeshBudgetBytes) { "Mesh and Undo memory budget exceeded" }
        val meshes = mutableMapOf<String, TriangleMesh>()
        val objects = drafts.map { draft ->
            val meshId = java.util.UUID.randomUUID().toString()
            require(listOf(draft.scale.x, draft.scale.y, draft.scale.z).all { it.isFinite() && it > 0.0 }) { "Scale must be positive" }
            meshes[meshId] = draft.mesh
            SceneObject(primitive = Primitive.MESH, meshId = meshId, name = validateObjectName(draft.name),
                position = draft.position, rotation = draft.rotation, scale = draft.scale,
                material = draft.material, groupId = draft.groupId)
        }
        val updated = state.scene.copy(objects = state.scene.objects + objects, meshes = state.scene.meshes + meshes)
        objects.forEach { SceneEditor.validate(updated, it) }
        val ids = objects.map { it.id }
        edit(State(updated, ids.last(), ids.toSet()))
        return ids
    }
    internal fun retainedMeshBytes(): Long {
        retainedBytesCache?.let{return it}
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<TriangleMesh, Boolean>())
        var bytes = 0L
        fun add(scene: Scene) { scene.meshes.values.forEach { if (seen.add(it)) bytes += it.packedBytes } }
        add(state.scene); past.forEach { add(it.scene) }; future.forEach { add(it.scene) }
        retainedBytesCache=bytes
        return bytes
    }
    internal fun applyScriptChanges(expectedScene: Scene, changes: List<ScriptChange>, recordedSources: List<String>? = null, rerunId: String? = null, updateTargets: Set<String>? = null, replaceIds: Set<String>? = null, scopeTargets: Set<String>? = null): List<String> {
        require(state.scene === expectedScene) { "Scene changed during script" }
        require(changes.size <= ScriptLimits.CHANGES)
        val generated = changes.filterIsInstance<ScriptChange.Mesh>()
        require(generated.size <= if (recordedSources != null || rerunId != null) ScriptLimits.SAVED_MESHES else ScriptLimits.MESHES)
        require(generated.sumOf { it.draft.mesh.vertexCount.toLong() } <= ScriptLimits.VERTICES && generated.sumOf { it.draft.mesh.indexCount.toLong() } <= ScriptLimits.INDICES) { "mesh_limit" }
        if (scopeTargets != null) {
            require(recordedSources == null && rerunId == null && scopeTargets.all { id -> expectedScene.objects.any { it.id == id } }) { "invalid_scope" }
            require(changes.all { change -> when (change) {
                is ScriptChange.Mesh -> true
                is ScriptChange.Transform -> change.id.startsWith("~") || change.id in scopeTargets
                is ScriptChange.Rename -> change.id.startsWith("~") || change.id in scopeTargets
                is ScriptChange.Material -> change.id.startsWith("~") || change.id in scopeTargets
                is ScriptChange.Delete -> change.id.startsWith("~") || change.id in scopeTargets
                is ScriptChange.Parent -> (change.id.startsWith("~") || change.id in scopeTargets) && (scopeTargets.isNotEmpty() || change.parentId == null || change.parentId.startsWith("~"))
                is ScriptChange.Visible -> change.id.startsWith("~") || change.id in scopeTargets
            } }) { "scope_target_violation" }
        }
        if (recordedSources != null) {
            require(recordedSources.size in 1..4 && expectedScene.scripts.size + recordedSources.size <= ScriptRecords.MAX_SCRIPTS)
            recordedSources.forEach { ScriptRecords.validateSource(it) }
        }
        require(recordedSources == null || rerunId == null)
        val rerun = rerunId?.let { id -> requireNotNull(expectedScene.scripts.find { it.id == id }).also { require(it.runs.size < ScriptRecords.MAX_RUNS) } }
        require(updateTargets == null || rerun != null)
        require(replaceIds == null || (rerun != null && updateTargets == null && replaceIds == replaceTargets(expectedScene, rerun.id)))
        if (updateTargets != null) {
            require(updateTargets.size in 1..16 && updateTargets.all { id -> expectedScene.objects.any { it.id == id } })
            require(changes.all { change -> when (change) {
                is ScriptChange.Transform -> change.id in updateTargets
                is ScriptChange.Rename -> change.id in updateTargets
                is ScriptChange.Material -> change.id in updateTargets
                is ScriptChange.Parent -> change.id in updateTargets
                is ScriptChange.Visible -> change.id in updateTargets
                else -> false
            } }) { "update_target_violation" }
        }
        if (rerun != null && updateTargets == null) require(changes.all { change -> when (change) {
            is ScriptChange.Mesh -> true
            is ScriptChange.Transform -> change.id.startsWith("~")
            is ScriptChange.Rename -> change.id.startsWith("~")
            is ScriptChange.Material -> change.id.startsWith("~")
            is ScriptChange.Parent -> change.id.startsWith("~")
            is ScriptChange.Visible -> change.id.startsWith("~")
            is ScriptChange.Delete -> change.id.startsWith("~")
        } }) { "append_cannot_modify_existing" }
        if (changes.isEmpty() && recordedSources == null && rerun == null) return emptyList()
        val objects = expectedScene.objects.filterNot { it.id in (replaceIds ?: emptySet()) }.associateBy { it.id }.toMutableMap()
        val meshes = expectedScene.meshes.toMutableMap()
        val handles = mutableMapOf<String, String>()
        val created = mutableListOf<String>()
        val groups = mutableMapOf<Int, String>()
        fun resolve(id: String): String = if (id.startsWith("~")) requireNotNull(handles[id]) { "unknown handle" } else id
        for (change in changes) {
            when (change) {
                is ScriptChange.Mesh -> {
                    require(change.handle.matches(Regex("~[0-9]{1,3}")) && change.handle !in handles)
                    val meshId = java.util.UUID.randomUUID().toString()
                    val obj = SceneObject(primitive = Primitive.MESH, meshId = meshId, name = validateObjectName(change.draft.name),
                        groupId = change.group?.let { groups.getOrPut(it) { java.util.UUID.randomUUID().toString() } },
                        position = change.position ?: Vec3(0.0, 0.0, 0.0))
                    meshes[meshId] = change.draft.mesh; objects[obj.id] = obj
                    handles[change.handle] = obj.id; created.add(obj.id)
                }
                is ScriptChange.Transform -> {
                    val id = resolve(change.id); val obj = requireNotNull(objects[id])
                    val updated = obj.copy(position = change.position ?: obj.position, rotation = change.rotation ?: obj.rotation, scale = change.scale ?: obj.scale)
                    require(listOf(updated.scale.x, updated.scale.y, updated.scale.z).all { it > 0.0 && it.isFinite() })
                    objects[id] = updated
                }
                is ScriptChange.Rename -> {
                    val id = resolve(change.id); val obj = requireNotNull(objects[id])
                    objects[id] = obj.copy(name = validateObjectName(change.name))
                }
                is ScriptChange.Material -> {
                    val id = resolve(change.id); val obj = requireNotNull(objects[id])
                    objects[id] = obj.copy(material = change.material)
                }
                is ScriptChange.Parent -> {
                    val child = resolve(change.id)
                    val parent = change.parentId?.let(::resolve)
                    val staged = Scene(objects.values.toList(), meshes)
                    val updated = WorldTransforms.reparent(staged, child, parent)
                    objects[child] = updated.objects.first { it.id == child }
                }
                is ScriptChange.Visible -> {
                    val id = resolve(change.id)
                    objects[id] = requireNotNull(objects[id]).copy(visible = change.visible)
                }
                is ScriptChange.Delete -> { require(objects.remove(resolve(change.id)) != null) }
            }
        }
        if (replaceIds != null) require(created.any { it in objects }) { "replace_requires_new_object" }
        val records = if (rerun != null) {
            expectedScene.scripts.map { if (it.id == rerun.id) it.copy(runs = it.runs + ScriptRun(it.revisions.last().version, created.toList(), if (replaceIds != null) "replace" else if (updateTargets == null) "append" else "update", updateTargets?.sorted() ?: emptyList(), replaceIds?.sorted() ?: emptyList())) else it }
        } else if (recordedSources == null) expectedScene.scripts else {
            val perScript = List(recordedSources.size) { mutableListOf<String>() }
            changes.filterIsInstance<ScriptChange.Mesh>().forEachIndexed { i, mesh -> perScript[requireNotNull(mesh.group)].add(created[i]) }
            expectedScene.scripts + recordedSources.mapIndexed { i, source ->
                SavedScript(java.util.UUID.randomUUID().toString(), listOf(ScriptRevision(1, source)), listOf(ScriptRun(1, perScript[i])))
            }
        }
        val usedMeshes = objects.values.mapNotNull { it.meshId }.toSet()
        val updated = expectedScene.copy(objects=objects.values.toList(), meshes=meshes.filterKeys { it in usedMeshes }, scripts=records)
        require(updated.meshes.values.sumOf { it.vertexCount.toLong() } <= TriangleMesh.MAX_VERTICES && updated.meshes.values.sumOf { it.indexCount.toLong() } <= TriangleMesh.MAX_INDICES) { "scene_mesh_limit" }
        updated.objects.forEach { SceneEditor.validate(updated, it) }
        SceneEditor.validateHierarchy(updated)
        edit(state.copy(scene = updated))
        return created
    }
    internal fun deleteScript(id: String, expectedVersion: Int) {
        val script = requireNotNull(state.scene.scripts.find { it.id == id })
        require(script.revisions.last().version == expectedVersion)
        edit(state.copy(scene = state.scene.copy(scripts = state.scene.scripts.filterNot { it.id == id })))
    }
    internal fun updateScript(id: String, expectedVersion: Int, source: String) {
        ScriptRecords.validateSource(source)
        val script = state.scene.scripts.find { it.id == id } ?: throw IllegalArgumentException("script_not_found")
        require(script.revisions.last().version == expectedVersion) { "script_version_conflict" }
        require(script.revisions.size < ScriptRecords.MAX_REVISIONS) { "revision_limit" }
        val revised = script.copy(revisions = script.revisions + ScriptRevision(expectedVersion + 1, source))
        edit(state.copy(scene = state.scene.copy(scripts = state.scene.scripts.map { if (it.id == id) revised else it })))
    }
    fun delete(id: String) {
        require(state.scene.objects.any { it.id == id }) { "Object not found" }
        edit(State(SceneEditor.remove(state.scene, id), state.selected))
    }
    fun setTransform(id: String, position: Vec3, rotation: Vec3, scale: Vec3) {
        val obj = state.scene.objects.find { it.id == id } ?: throw IllegalArgumentException("Object not found")
        require(listOf(scale.x, scale.y, scale.z).all { it.isFinite() && it > 0.0 }) { "Scale must be positive" }
        edit(state.copy(scene = SceneEditor.update(state.scene, obj.copy(position = position, rotation = rotation, scale = scale))))
    }
    fun setMaterial(ids: Set<String>, material: PbrMaterial) {
        require(ids.isNotEmpty() && ids.all { id -> state.scene.objects.any { it.id == id } }) { "Object not found" }
        material.validate()
        edit(state.copy(scene = state.scene.copy(objects = state.scene.objects.map { if (it.id in ids) it.copy(material = material) else it })))
    }
    fun rename(id: String, name: String) {
        val obj = state.scene.objects.find { it.id == id } ?: throw IllegalArgumentException("Object not found")
        edit(state.copy(scene = SceneEditor.update(state.scene, obj.copy(name = validateObjectName(name)))))
    }
    fun load(scene: Scene, retainedMeshBudgetBytes: Long = Long.MAX_VALUE) {
        val retained = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<TriangleMesh, Boolean>())
        fun addMeshes(value: Scene) { value.meshes.values.forEach(retained::add) }
        addMeshes(state.scene); past.forEach { addMeshes(it.scene) }; future.forEach { addMeshes(it.scene) }
        var bytes = retained.sumOf { it.packedBytes }
        val incoming = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<TriangleMesh, Boolean>())
        scene.meshes.values.forEach { mesh -> if (retained.add(mesh) && incoming.add(mesh)) bytes = Math.addExact(bytes, mesh.packedBytes) }
        require(bytes <= retainedMeshBudgetBytes) { "Mesh and Undo memory budget exceeded" }
        edit(State(scene))
    }
    fun undo() { if (canUndo) { future.addLast(state); state = past.removeLast() } }
    fun redo() { if (canRedo) { past.addLast(state); state = future.removeLast() } }

    companion object { const val MAX_IMPORTED_PRIMITIVES = 1024 }
}

internal fun replaceTargets(scene: Scene, scriptId: String): Set<String> {
    val script = requireNotNull(scene.scripts.find { it.id == scriptId })
    val alive = scene.objects.map { it.id }.toSet()
    val owned = script.runs.flatMap { it.createdIds }.toSet().intersect(alive)
    require(owned.isNotEmpty()) { "replace_no_targets" }
    val otherReferences = scene.scripts.filterNot { it.id == scriptId }.flatMap { s -> s.runs.flatMap { it.createdIds + it.targetIds } }.toSet()
    require(owned.intersect(otherReferences).isEmpty()) { "replace_ownership_conflict" }
    return owned
}
