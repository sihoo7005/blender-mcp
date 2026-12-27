package com.sihoo.blendermcp
import org.junit.Assert.*
import org.junit.Test

class ExperimentTest {
    private fun key(ms:Int)=PoseKey(ms,Vec3(ms.toDouble(),0.0,0.0),Vec3(),Vec3(1.0,1.0,1.0))
    private val obj=SceneObject(primitive=Primitive.CUBE,keys=listOf(key(100),key(1200),key(9000)))
    private val scene=Scene(listOf(obj))
    @Test fun restoreWithoutMutatingSource(){
        val e=Experiment()
        e.configure(scene,120,-9.81f,0)
        e.mark(1500)
        for(t in listOf(0,100,1500,7700,1200,1,1500,9000,23000,800)){
            assertEquals(obj.atTime(t),e.sample(t).objects.single())
        }
        assertEquals(Vec3(),obj.position)
        assertEquals(listOf(1500),e.savedTimes)
        e.clear()
        assertEquals(0,e.count)
        assertTrue(e.savedTimes.isEmpty())
    }
    @Test fun invalidateFromChange(){
        val e=Experiment()
        e.configure(scene,120,-9.81f,0)
        e.mark(0);e.mark(1000);e.mark(2000)
        e.configure(scene,60,-9.81f,1000)
        assertEquals(1,e.count)
        e.configure(scene,60,0f,0)
        assertEquals(0,e.count)
        e.configure(scene.copy(),60,0f,0)
        assertTrue(e.savedTimes.isEmpty())
    }
    @Test fun boundedCache(){
        val e=Experiment(34)
        e.configure(scene,120,0f,0)
        repeat(150){e.mark(it*1000)}
        assertTrue(e.count<=2)
        assertEquals(32,e.savedTimes.size)
        assertEquals(obj.atTime(1250),e.sample(1250).objects.single())
    }
    @Test fun independentOfDisplayAndRate(){
        for(hz in listOf(60,120,240,480)){
            val a=StepClock(hz,0)
            val b=StepClock(hz,0)
            val ticks=mutableListOf<Long>()
            repeat(100){a.advance(10,1.0){ticks.add(it)}}
            b.advance(500,2.0){}
            assertEquals(1000,a.ms)
            assertEquals(a.ms,b.ms)
            assertEquals(hz,ticks.size)
        }
    }
}
