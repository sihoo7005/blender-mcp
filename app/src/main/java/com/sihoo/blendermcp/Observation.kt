package com.sihoo.blendermcp

import org.json.JSONObject
import kotlin.math.*

internal data class ObservationSpec(val maxDimension: Int = 640, val view: String = "current",
                                   val targetIds: Set<String>? = null, val groupId: String? = null) {
    init {
        require(maxDimension in 128..2048 && view in VIEWS)
        require(targetIds == null || targetIds.size in 1..256)
        require(targetIds == null || groupId == null)
        require(view != "saved" || (targetIds == null && groupId == null))
        require((targetIds.orEmpty() + listOfNotNull(groupId)).all { it.matches(Regex("[A-Za-z0-9_-]{1,64}")) })
    }
    companion object {
        val VIEWS = setOf("current","front","back","left","right","top","bottom","iso","saved")
        fun parse(p: JSONObject): ObservationSpec {
            require(p.keys().asSequence().all { it in setOf("max_dimension","view","target_ids","group_id") })
            val dim = if (p.has("max_dimension")) p.get("max_dimension") as? Int ?: error("invalid_dimension") else 640
            val view = if (p.has("view")) p.get("view") as? String ?: error("invalid_view") else "current"
            val ids = if (p.has("target_ids")) p.getJSONArray("target_ids").let { a ->
                require(a.length() in 1..256)
                (0 until a.length()).map { a.get(it) as? String ?: error("invalid_id") }.also { require(it.distinct().size == it.size) }.toSet()
            } else null
            val group = if (p.has("group_id")) p.get("group_id") as? String ?: error("invalid_group") else null
            return ObservationSpec(dim,view,ids,group)
        }
    }
}
internal data class ObservationPose(val target: D3, val yaw: Double, val pitch: Double, val distance: Double, val near: Double, val far: Double) {
    fun eye(): D3 = D3(target.x+distance*cos(pitch)*sin(yaw),target.y+distance*sin(pitch),target.z+distance*cos(pitch)*cos(yaw))
    fun up(): D3 = if (abs(cos(pitch)) < 1e-7) D3(0.0,0.0,if(pitch>0)-1.0 else 1.0) else D3(0.0,1.0,0.0)
}
internal object ObservationFraming {
    fun pose(scene: Scene, spec: ObservationSpec, aspect: Double, current: ObservationPose, selection: Set<String>? = null): ObservationPose {
        require(aspect.isFinite() && aspect>0)
        if (spec.view == "saved") return requireNotNull(scene.shot) { "capture_camera_not_found" }.pose()
        if (selection == null && spec.view == "current" && spec.targetIds == null && spec.groupId == null) return current
        val visible = SceneHierarchy.visibleIds(scene)
        val byId = scene.objects.associateBy { it.id }
        val roots = selection ?: spec.targetIds ?: spec.groupId?.let { g -> SceneGroups.members(scene,g) }
        if (roots != null) require(roots.isNotEmpty() && roots.all { it in byId }) { "capture_target_not_found" }
        fun included(o: SceneObject): Boolean {
            if (roots == null) return true
            var id: String? = o.id
            repeat(65) { if(id==null) return false; if(id in roots) return true; id=byId[id]?.parentId }
            return false
        }
        val objects = scene.objects.filter { it.id in visible && included(it) }
        require(objects.isNotEmpty()) { "capture_target_not_visible" }
        val matrices = WorldTransforms.calculate(scene)
        val lo = DoubleArray(3){Double.POSITIVE_INFINITY}; val hi = DoubleArray(3){Double.NEGATIVE_INFINITY}
        for(o in objects) {
            val b=WorldBounds.ofMatrix(o,matrices.getValue(o.id),o.meshId?.let { scene.meshes[it] })
            for(i in 0..2){lo[i]=min(lo[i],b.min[i]);hi[i]=max(hi[i],b.max[i])}
        }
        require(lo.all{it.isFinite()} && hi.all{it.isFinite()})
        val center=DoubleArray(3){lo[it]+(hi[it]-lo[it])/2}
        val radius=sqrt((0..2).sumOf{(hi[it]-center[it]).pow(2)}).coerceAtLeast(.05)
        val halfFov=min(PI/8,atan(tan(PI/8)*aspect))
        val distance=radius/sin(halfFov)*1.2
        require(distance.isFinite() && distance<=1e9)
        val (yaw,pitch)=when(spec.view){
            "front"->0.0 to 0.0; "back"->PI to 0.0
            "left"->-PI/2 to 0.0; "right"->PI/2 to 0.0
            "top"->0.0 to PI/2; "bottom"->0.0 to -PI/2
            "iso"->PI/4 to atan(1/sqrt(2.0))
            else->current.yaw to current.pitch
        }
        return ObservationPose(D3(center[0],center[1],center[2]),yaw,pitch,distance,max(.001,distance-radius*1.5),distance+radius*2+1.0)
    }
}
