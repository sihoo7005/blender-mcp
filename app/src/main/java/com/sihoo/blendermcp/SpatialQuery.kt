package com.sihoo.blendermcp

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.*

internal data class SpatialBounds(val min:D3,val max:D3) {
    fun union(b:SpatialBounds)=SpatialBounds(D3(minOf(min.x,b.min.x),minOf(min.y,b.min.y),minOf(min.z,b.min.z)),D3(maxOf(max.x,b.max.x),maxOf(max.y,b.max.y),maxOf(max.z,b.max.z)))
    fun gap(b:SpatialBounds)=D3(maxOf(0.0,min.x-b.max.x,b.min.x-max.x),maxOf(0.0,min.y-b.max.y,b.min.y-max.y),maxOf(0.0,min.z-b.max.z,b.min.z-max.z))
    fun intersects(b:SpatialBounds)=gap(b).let{it.x==0.0&&it.y==0.0&&it.z==0.0}
    fun contains(b:SpatialBounds)=min.x<=b.min.x&&min.y<=b.min.y&&min.z<=b.min.z&&max.x>=b.max.x&&max.y>=b.max.y&&max.z>=b.max.z
    fun json()=JSONObject().put("min",min.json()).put("max",max.json()).put("size",(max-min).json())
}
private fun D3.json()=JSONArray(listOf(x,y,z))
private fun D3.length()=hypot(hypot(x,y),z)
internal object SpatialQuery {
    private const val MAX_WORK=2_000_000L
    private val idPattern=Regex("[A-Za-z0-9_-]{1,64}")
    private fun id(p:JSONObject,key:String)=(p.get(key) as? String ?: error("invalid_spatial_request")).also{require(it.matches(idPattern))}
    private fun integer(p:JSONObject,key:String,min:Int,max:Int):Int {
        val v=(p.get(key) as? Number)?.toDouble()?:error("invalid_spatial_request")
        require(v.isFinite()&&v>=min&&v<=max&&v==floor(v));return v.toInt()
    }
    private fun point(p:JSONObject,key:String):D3 {
        val a=p.getJSONArray(key);require(a.length()==3)
        val v=(0..2).map{(a.get(it) as? Number)?.toDouble()?:error("invalid_spatial_request")}
        require(v.all{it.isFinite()&&abs(it)<=1e38});return D3(v[0],v[1],v[2])
    }
    private class Reader(val scene:Scene) {
        val world=WorldTransforms.calculate(scene)
        val objects=scene.objects.associateBy{it.id}
        val visible by lazy { SceneHierarchy.visibleIds(scene) }
        val primitives=mutableMapOf<Primitive,TriangleMesh>()
        var work=0L
        fun spend(n:Long){work+=n;require(work<=MAX_WORK){"spatial_work_limit"}}
        fun obj(id:String)=requireNotNull(objects[id]){"object_not_found"}
        fun geo(o:SceneObject)=if(o.primitive==Primitive.MESH)requireNotNull(scene.meshes[o.meshId]) else primitives.getOrPut(o.primitive){PrimitiveMesh.geometry(o.primitive)}
        fun local(g:TriangleMesh,i:Int)=D3(g.vertexX(i),g.vertexY(i),g.vertexZ(i))
        fun vertex(g:TriangleMesh,i:Int,m:DoubleArray?)=local(g,i).let{if(m==null)it else WorldTransforms.transform(m,it,1.0)}
        fun bounds(o:SceneObject,local:Boolean=false):SpatialBounds {
            val g=geo(o);spend(g.vertexCount.toLong());val m=if(local)null else world.getValue(o.id)
            var lx=Double.POSITIVE_INFINITY;var ly=lx;var lz=lx
            var hx=Double.NEGATIVE_INFINITY;var hy=hx;var hz=hx
            for(i in 0 until g.vertexCount){
                val x=g.vertexX(i);val y=g.vertexY(i);val z=g.vertexZ(i)
                val a=if(m==null)x else m[0]*x+m[4]*y+m[8]*z+m[12]
                val b=if(m==null)y else m[1]*x+m[5]*y+m[9]*z+m[13]
                val c=if(m==null)z else m[2]*x+m[6]*y+m[10]*z+m[14]
                lx=minOf(lx,a);ly=minOf(ly,b);lz=minOf(lz,c)
                hx=maxOf(hx,a);hy=maxOf(hy,b);hz=maxOf(hz,c)
            }
            return SpatialBounds(D3(lx,ly,lz),D3(hx,hy,hz))
        }
        fun origin(o:SceneObject)=world.getValue(o.id).let{D3(it[12],it[13],it[14])}
        fun stats(o:SceneObject):JSONObject {
            val g=geo(o);spend(g.indexCount.toLong());val m=world.getValue(o.id);val origin=vertex(g,0,m)
            var area=0.0;var signed=0.0
            for(i in 0 until g.indexCount step 3){
                val a=vertex(g,g.indexAt(i),m)-origin
                val b=vertex(g,g.indexAt(i+1),m)-origin
                val c=vertex(g,g.indexAt(i+2),m)-origin
                area+=(b-a).cross(c-a).length()/2
                signed+=a.dot(b.cross(c))/6
            }
            return JSONObject().put("object_id",o.id).put("vertices",g.vertexCount).put("triangles",g.indexCount/3).put("surface_area",area).put("signed_volume_estimate",signed).put("watertight_verified",false)
        }
    }
    fun query(scene:Scene,p:JSONObject):JSONObject {
        fun keys(vararg names:String){require(p.keys().asSequence().toSet()==names.toSet()+"action")}
        val r=Reader(scene)
        return when(p.getString("action")){
            "bounds"->{keys("object_id");val o=r.obj(id(p,"object_id"))
                JSONObject().put("object_id",o.id).put("local",r.bounds(o,true).json()).put("world",r.bounds(o).json())}
            "group_bounds"->{keys("group_id");val group=id(p,"group_id");val ids=SceneGroups.members(scene,group)
                var box:SpatialBounds?=null
                for(v in ids){val b=r.bounds(r.obj(v));box=box?.union(b)?:b}
                JSONObject().put("group_id",group).put("object_count",ids.size).put("world",box?.json()?:JSONObject.NULL)}
            "distance"->{keys("object_a","object_b");val a=r.obj(id(p,"object_a"));val b=r.obj(id(p,"object_b"));val aa=r.bounds(a);val bb=r.bounds(b)
                JSONObject().put("object_a",a.id).put("object_b",b.id).put("origin_distance",(r.origin(a)-r.origin(b)).length()).put("bounds_distance",aa.gap(bb).length()).put("bounds_intersect",aa.intersects(bb)).put("mesh_intersection_verified",false)}
            "mesh_stats"->{keys("object_id");r.stats(r.obj(id(p,"object_id")))}
            "spatial_search"->{keys("min","max","mode","visible_only","offset","limit")
                val lo=point(p,"min");val hi=point(p,"max");require(lo.x<=hi.x&&lo.y<=hi.y&&lo.z<=hi.z)
                val region=SpatialBounds(lo,hi);val mode=p.getString("mode");require(mode in setOf("intersects","contained"))
                val visible=p.get("visible_only") as? Boolean?:error("invalid_spatial_request")
                val offset=integer(p,"offset",0,Int.MAX_VALUE);val limit=integer(p,"limit",1,50)
                val candidates=scene.objects.filter{!visible||it.id in r.visible}.sortedBy{it.id}
                val items=JSONArray();var scanned=0
                val start=offset.coerceAtMost(candidates.size)
                val end=minOf(candidates.size.toLong(),start.toLong()+limit).toInt()
                for(i in start until end){val o=candidates[i];val b=r.bounds(o);scanned++
                    if(if(mode=="contained")region.contains(b)else region.intersects(b))items.put(JSONObject().put("id",o.id).put("world",b.json()))}
                val next=offset.toLong()+scanned
                JSONObject().put("items",items).put("scanned",scanned).put("candidate_count",candidates.size).put("next_offset",if(next<candidates.size)next else JSONObject.NULL)
            }
            else->error("invalid_spatial_request")
        }
    }
}
