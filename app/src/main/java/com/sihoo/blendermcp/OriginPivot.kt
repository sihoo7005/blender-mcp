package com.sihoo.blendermcp

import org.json.JSONObject
import org.json.JSONArray
import java.util.UUID
import kotlin.math.abs

enum class PivotMode { MEDIAN, INDIVIDUAL, ACTIVE, CUSTOM }
data class PivotSettings(val mode: PivotMode=PivotMode.MEDIAN, val point: Vec3=Vec3()) {
    init { require(listOf(point.x,point.y,point.z).all{it.isFinite() && abs(it)<=1e6}) }
    fun json()=JSONObject().put("mode",mode.name.lowercase()).put("point",JSONArray(listOf(point.x,point.y,point.z)))
    companion object {
        fun parse(o:JSONObject):PivotSettings {
            require(o.keys().asSequence().toSet()==setOf("mode","point"))
            return PivotSettings(PivotMode.valueOf(o.getString("mode").uppercase(java.util.Locale.ROOT)),readPoint(o.getJSONArray("point")))
        }
        internal fun readPoint(a:JSONArray):Vec3 {
            require(a.length()==3)
            val v=(0..2).map{(a.get(it) as? Number)?.toDouble()?:throw IllegalArgumentException("invalid_point")}
            require(v.all{it.isFinite() && abs(it)<=1e6})
            return Vec3(v[0],v[1],v[2])
        }
    }
}
internal enum class OriginMode { MEAN, BOUNDS, BOTTOM, CUSTOM }
internal object OriginPivot {
    fun center(scene:Scene,ids:Set<String>,active:String?,settings:PivotSettings=scene.pivot,world:Map<String,DoubleArray> = WorldTransforms.calculate(scene)):D3 {
        require(ids.isNotEmpty() && ids.all{it in world})
        if(settings.mode==PivotMode.CUSTOM)return D3(settings.point.x,settings.point.y,settings.point.z)
        if(settings.mode in setOf(PivotMode.ACTIVE,PivotMode.INDIVIDUAL)){
            val m=world.getValue(active?.takeIf{it in ids}?:ids.sorted().first());return D3(m[12],m[13],m[14])
        }
        return D3(ids.sumOf{world.getValue(it)[12]}/ids.size,ids.sumOf{world.getValue(it)[13]}/ids.size,ids.sumOf{world.getValue(it)[14]}/ids.size)
    }
    private fun mesh(scene:Scene,o:SceneObject)=if(o.primitive==Primitive.MESH)requireNotNull(scene.meshes[o.meshId]) else PrimitiveMesh.geometry(o.primitive)
    fun origin(scene:Scene,id:String):Vec3 {
        val m=requireNotNull(WorldTransforms.calculate(scene)[id]){"object_not_found"};return Vec3(m[12],m[13],m[14])
    }
    /** Shift local geometry and inverse-shift children. The linear transform is unchanged. */
    fun reset(scene:Scene,id:String,mode:OriginMode,point:Vec3?,allocationBudget:Long):Scene {
        val obj=requireNotNull(scene.objects.find{it.id==id}){"object_not_found"}
        require((mode==OriginMode.CUSTOM)==(point!=null))
        val world=WorldTransforms.calculate(scene)
        val m=world.getValue(id)
        val inv=requireNotNull(WorldTransforms.inverse(m)){"singular_transform"}
        val geo=mesh(scene,obj)
        val local=if(mode==OriginMode.CUSTOM) WorldTransforms.transform(inv,D3(point!!.x,point.y,point.z),1.0) else {
            val lo=DoubleArray(3){Double.POSITIVE_INFINITY};val hi=DoubleArray(3){Double.NEGATIVE_INFINITY};val sum=DoubleArray(3)
            for(i in 0 until geo.vertexCount){
                val p=WorldTransforms.transform(m,D3(geo.vertexX(i),geo.vertexY(i),geo.vertexZ(i)),1.0)
                val v=doubleArrayOf(p.x,p.y,p.z)
                for(k in 0..2){lo[k]=minOf(lo[k],v[k]);hi[k]=maxOf(hi[k],v[k]);sum[k]+=v[k]}
            }
            val target=if(mode==OriginMode.MEAN)D3(sum[0]/geo.vertexCount,sum[1]/geo.vertexCount,sum[2]/geo.vertexCount)
                else D3((lo[0]+hi[0])/2,if(mode==OriginMode.BOTTOM)lo[1] else (lo[1]+hi[1])/2,(lo[2]+hi[2])/2)
            WorldTransforms.transform(inv,target,1.0)
        }
        require(listOf(local.x,local.y,local.z).all{it.isFinite() && abs(it)<=2e6}){"origin_out_of_range"}
        if(maxOf(abs(local.x),abs(local.y),abs(local.z))<=1e-10)return scene
        require(geo.packedBytes*3L<=allocationBudget){"origin_memory_budget"}
        val shifted=geo.translated(-local.x,-local.y,-local.z)
        val newId=UUID.randomUUID().toString()
        val newWorld=WorldTransforms.transform(m,local,1.0)
        val parentPoint=obj.parentId?.let{WorldTransforms.transform(requireNotNull(WorldTransforms.inverse(world.getValue(it))){"singular_transform"},newWorld,1.0)}?:newWorld
        val next=scene.objects.map{o->when {
            o.id==id->o.copy(primitive=Primitive.MESH,meshId=newId,position=Vec3(parentPoint.x,parentPoint.y,parentPoint.z))
            o.parentId==id->o.copy(position=Vec3(o.position.x-local.x,o.position.y-local.y,o.position.z-local.z))
            else->o
        }}
        val used=next.mapNotNull{it.meshId}.toSet()
        val out=scene.copy(objects=next,meshes=(scene.meshes+(newId to shifted)).filterKeys{it in used})
        require(out.meshes.values.sumOf{it.vertexCount.toLong()}<=TriangleMesh.MAX_VERTICES && out.meshes.values.sumOf{it.indexCount.toLong()}<=TriangleMesh.MAX_INDICES){"scene_mesh_limit"}
        out.objects.forEach{SceneEditor.validate(out,it)}
        WorldTransforms.calculate(out)
        return out
    }
}
