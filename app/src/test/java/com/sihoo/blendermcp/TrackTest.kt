package com.sihoo.blendermcp
import org.junit.Assert.*
import org.junit.Test

class TrackTest {
    val a=PoseKey(100,Vec3(),Vec3(),Vec3(1.0,1.0,1.0))
    val obj=SceneObject(primitive=Primitive.CUBE,keys=listOf(a,a.copy(ms=500)))
    @Test fun longTrackRoundTrip(){
        val c=SceneController(Scene(listOf(obj)))
        c.moveKey(obj,100,125000)
        val s=c.getScene()
        assertEquals(listOf(500,125000),s.objects.single().keys.map{it.ms})
        assertEquals(s,SceneJson.decode(SceneJson.encode(s)))
        assertEquals(125000,frameMillis(125000,120,0))
        c.undo()
        assertEquals(obj,c.getScene().objects.single())
        c.redo()
        assertEquals(s,c.getScene())
    }
    @Test fun conflictIsAtomic(){
        val c=SceneController(Scene(listOf(obj)))
        assertTrue(runCatching{c.moveKey(obj,100,500)}.isFailure)
        assertTrue(runCatching{c.moveKey(obj.copy(),100,300)}.isFailure)
        assertFalse(c.canUndo)
    }
    @Test fun oneFrameUsesSelectedRate(){
        for(hz in listOf(60,120,240,480)){
            val t=frameMillis(61000,hz,1)
            assertEquals(61000+(1000+hz/2)/hz,t)
            assertEquals(61000,frameMillis(t,hz,-1))
            assertEquals(0,frameMillis(0,hz,-1))
        }
    }
    @Test fun fixedHeadScrub(){
        assertEquals(1500,dragTime(1000.0,50f,0.1))
        assertEquals(500,dragTime(1000.0,-50f,0.1))
        assertEquals(0,dragTime(0.0,-50f,0.1))
    }
}
