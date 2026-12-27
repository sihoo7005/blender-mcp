package com.sihoo.blendermcp

import org.junit.Assert.*
import org.junit.Test

class TimelineTest {
    private val obj=SceneObject(primitive=Primitive.CUBE)
    private fun key(ms:Int,x:Double)=PoseKey(ms,Vec3(x,0.0,0.0),Vec3(0.0,x*90,0.0),Vec3(1+x,1.0,1.0))
    @Test fun interpolation(){
        val o=obj.copy(keys=listOf(key(100,0.0),key(300,2.0)))
        assertEquals(0.0,o.atTime(0).position.x,0.0)
        assertEquals(1.0,o.atTime(200).position.x,0.0)
        assertEquals(90.0,o.atTime(200).rotation.y,0.0)
        assertEquals(2.0,o.atTime(200).scale.x,0.0)
        assertEquals(2.0,o.atTime(999).position.x,0.0)
    }
    @Test fun historyAndSave(){
        val c=SceneController(Scene(listOf(obj)))
        c.key(obj.id,200,key(200,1.0))
        c.key(obj.id,0,key(0,0.0))
        c.key(obj.id,200,key(200,2.0))
        val scene=c.getScene()
        assertEquals(scene,SceneJson.decode(SceneJson.encode(scene)))
        assertEquals(listOf(0,200),scene.objects.single().keys.map{it.ms})
        c.key(obj.id,0,null)
        c.undo()
        assertEquals(scene,c.getScene())
        c.redo()
        assertEquals(1,c.getScene().objects.single().keys.size)
    }
    @Test fun oldScenes(){
        val s=Scene(listOf(obj))
        assertEquals(s,SceneJson.decode(SceneJson.encode(s)))
        assertSame(obj,obj.atTime(400))
    }
    @Test fun noStepDrift(){
        for(hz in listOf(60,120,240,480)){
            var t=0
            repeat(hz){t=frameMillis(t,hz,1)}
            assertEquals(1000,t)
            repeat(hz){t=frameMillis(t,hz,-1)}
            assertEquals(0,t)
        }
    }
}
