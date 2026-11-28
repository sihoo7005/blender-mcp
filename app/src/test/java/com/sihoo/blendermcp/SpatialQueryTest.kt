package com.sihoo.blendermcp

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SpatialQueryTest {
    private fun q(scene:Scene, json:String)=SpatialQuery.query(scene,JSONObject(json))
    private fun vec(o:JSONObject,key:String,x:Double,y:Double,z:Double) {
        val a=o.getJSONArray(key)
        assertEquals(x,a.getDouble(0),1e-8);assertEquals(y,a.getDouble(1),1e-8);assertEquals(z,a.getDouble(2),1e-8)
    }
    @Test fun transformedBoundsDistanceAndGroup(){
        val a=SceneObject(id="a",primitive=Primitive.CUBE,position=Vec3(1.0,0.0,0.0),scale=Vec3(2.0,1.0,1.0),rotation=Vec3(0.0,0.0,90.0),groupId="child")
        val b=SceneObject(id="b",primitive=Primitive.CUBE,position=Vec3(4.0,0.0,0.0),groupId="root")
        val scene=Scene(listOf(a,b),groups=mapOf("root" to SceneGroup("root","root"),"child" to SceneGroup("child","child","root")))
        val bounds=q(scene,"""{"action":"bounds","object_id":"a"}""")
        vec(bounds.getJSONObject("local"),"size",1.0,1.0,1.0)
        vec(bounds.getJSONObject("world"),"size",1.0,2.0,1.0)
        val d=q(scene,"""{"action":"distance","object_a":"a","object_b":"b"}""")
        assertEquals(3.0,d.getDouble("origin_distance"),1e-8)
        assertEquals(2.0,d.getDouble("bounds_distance"),1e-8)
        assertFalse(d.getBoolean("bounds_intersect"))
        val g=q(scene,"""{"action":"group_bounds","group_id":"root"}""")
        assertEquals(2,g.getInt("object_count"));vec(g.getJSONObject("world"),"size",4.0,2.0,1.0)
    }
    @Test fun statsAndSearch(){
        val scene=Scene(listOf(SceneObject(id="a",primitive=Primitive.CUBE,scale=Vec3(2.0,3.0,4.0)),SceneObject(id="b",primitive=Primitive.CUBE,visible=false)))
        val stats=q(scene,"""{"action":"mesh_stats","object_id":"a"}""")
        assertEquals(12,stats.getInt("triangles"));assertEquals(52.0,stats.getDouble("surface_area"),1e-8)
        assertEquals(24.0,kotlin.math.abs(stats.getDouble("signed_volume_estimate")),1e-8);assertFalse(stats.getBoolean("watertight_verified"))
        val s=q(scene,"""{"action":"spatial_search","min":[-3,-3,-3],"max":[3,3,3],"mode":"contained","visible_only":true,"offset":0,"limit":1}""")
        assertEquals(1,s.getInt("candidate_count"));assertEquals(1,s.getJSONArray("items").length());assertTrue(s.isNull("next_offset"))
        val page=q(scene,"""{"action":"spatial_search","min":[99,99,99],"max":[100,100,100],"mode":"intersects","visible_only":false,"offset":0,"limit":1}""")
        assertEquals(0,page.getJSONArray("items").length());assertEquals(1,page.getInt("next_offset"))
    }
    @Test fun hiddenTransformReportsSpecificError(){
        val s=Scene(listOf(SceneObject(id="a",primitive=Primitive.CUBE,visible=false)))
        assertEquals("object_hidden",assertThrows(IllegalArgumentException::class.java){BatchTransform.moveWorld(s,setOf("a"),0,1.0)}.message)
        assertEquals("object_hidden",assertThrows(IllegalArgumentException::class.java){BatchTransform.transformWorld(s,setOf("a"),0,GizmoMode.ROTATE,1.0)}.message)
    }
}
