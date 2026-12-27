package com.sihoo.blendermcp
import org.junit.Assert.*
import org.junit.Test

class CheckpointTest {
    private val obj=SceneObject(primitive=Primitive.CUBE,keys=listOf(0,1000).map{
        PoseKey(it,Vec3(it/500.0,0.0,0.0),Vec3(0.0,it*0.18,0.0),Vec3(1.0,1.0,1.0))
    })
    private val scene=Scene(listOf(obj))
    private val e=Experiment().apply{configure(scene,120,-9.81f,0)}
    @Test fun restoresBodyAndSettings(){
        e.setMass(obj.id,4.0,0)
        val original=e.state(0.5)
        e.mark(500)
        e.configure(scene,60,0f,100)
        e.setMass(obj.id,9.0,100)
        val snap=e.restore(500)
        assertEquals(original,snap)
        assertEquals(-9.81f,snap.conditions.gravity,0f)
        val b=snap.bodies.getValue(obj.id)
        assertEquals(4.0,b.massKg,0.0)
        assertEquals(1.0,b.position.x,1e-9)
        assertEquals(2.0,b.velocity.x,1e-9)
        assertEquals(Math.PI,b.angularVelocity.y,1e-9)
        assertEquals(120,e.state(0.6).conditions.hz)
    }
    @Test fun fractionalFrameSurvivesRestore(){
        val frame=e.state(1.0/480)
        e.saveSnapshot(frame)
        assertSame(frame,e.restore(2))
        assertEquals(0.0,e.state(1.1).bodies.getValue(obj.id).velocity.x,0.0)
    }
    @Test fun workerAdvancesWithoutDrawing(){
        val worker=SimulationRunner(e)
        try {
            worker.start(0.0,120,1.0)
            val limit=System.nanoTime()+2000000000L
            var result:Snapshot?=null
            while(result==null && System.nanoTime()<limit){Thread.sleep(10);result=worker.take()}
            assertTrue(requireNotNull(result).seconds>0)
            worker.stop()
            assertNull(worker.take())
        }finally{worker.close()}
    }
}
