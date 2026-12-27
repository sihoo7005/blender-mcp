package com.sihoo.blendermcp

sealed interface RemoteCommand {
    data object GetScene : RemoteCommand
    data class Create(val primitive: Primitive) : RemoteCommand
    data class Transform(val id: String, val position: Vec3, val rotation: Vec3, val scale: Vec3) : RemoteCommand
    data class Delete(val id: String) : RemoteCommand
}

/** Call only on the UI thread, the same thread that owns SceneController. */
class RemoteCommandHandler(private val controller: SceneController) {
    fun getScene() = controller.getScene()
    internal fun moveVertex(id: String, index: Int, point: Vec3, budget: Long, refresh: () -> Unit) =
        controller.moveVertex(id, index, point, budget, refresh)

    internal fun editSceneDetails(command: String, params: org.json.JSONObject, budget: Long, refresh: () -> Unit) =
        RemoteSceneDetails.edit(controller, command, params, budget, refresh)

    internal fun resetOrigin(id:String,mode:OriginMode,point:Vec3?,budget:Long)=controller.resetOrigin(id,mode,point,budget)
    internal fun setPivot(settings:PivotSettings)=controller.setPivot(settings)
    internal fun pivotTransform(ids:Set<String>,axis:Int,mode:GizmoMode,amount:Double,active:String?)=controller.pivotTransform(ids,axis,mode,amount,active)
    internal fun retainedMeshBytes()=controller.retainedMeshBytes()

    internal fun applyGroupEdit(next: Scene) = controller.applyGroupEdit(next)
    fun rollbackLastEditIfSceneIs(current: Scene) {
        if (controller.getScene() === current && controller.canUndo) controller.undo()
    }
    internal fun applyScriptChanges(original: Scene, changes: List<ScriptChange>, recordedSources: List<String>? = null, rerunId: String? = null, updateTargets: Set<String>? = null, replaceIds: Set<String>? = null, scopeTargets: Set<String>? = null) = controller.applyScriptChanges(original, changes, recordedSources, rerunId, updateTargets, replaceIds, scopeTargets)
    internal fun deleteScript(id: String, version: Int) = controller.deleteScript(id, version)
    internal fun updateScript(id: String, version: Int, source: String) = controller.updateScript(id, version, source)
    fun execute(command: RemoteCommand): Scene {
        when (command) {
            RemoteCommand.GetScene -> Unit
            is RemoteCommand.Create -> controller.create(command.primitive)
            is RemoteCommand.Transform -> controller.setTransform(command.id, command.position, command.rotation, command.scale)
            is RemoteCommand.Delete -> controller.delete(command.id)
        }
        return controller.getScene()
    }
}
