package com.sihoo.blendermcp
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class PhysicsTest {
    private val a=SceneObject(primitive=Primitive.SPHERE,position=Vec3(0.0,30.0,0.0))
    private val b=SceneObject(primitive=Primitive.CUBE)
    private val scene=Scene(listOf(a,b))
    private val e=Experiment().apply{configure(scene,120,-9.81f,0)}
    private fun body(t:Double)=e.state(t).bodies.getValue(a.id)

    @Test fun freeFallAcrossRates(){
        for(hz in listOf(60,120,240,480)){
            e.configure(scene,hz,-9.81f,0)
            e.physics(a.id,true,0.0)
            val clock=StepClock(hz,0)
            clock.advance(2000,1.0){}
            val state=body(clock.seconds)
            assertEquals(10.38,state.position.y,0.000002)
            assertEquals(-19.62,state.velocity.y,0.000002)
            assertEquals(-9.81,state.flight!!.acceleration.y,0.000001)
            assertEquals(state.position,e.sample(2000).objects.first().position)
            assertEquals(b,e.sample(2000).objects.last())
            assertEquals(30.0,a.position.y,0.0)
        }
    }
    @Test fun forceAndMassChangePreserveMotion(){
        e.configure(scene,120,0f,0)
        e.physics(a.id,true,0.0,Vec3(4.0),Vec3(1.0))
        e.state(3.0,true)
        e.setMass(a.id,2.0,1000)
        assertEquals(3.0,body(1.0).position.x,1e-10)
        assertEquals(5.0,body(1.0).velocity.x,1e-10)
        assertEquals(9.0,body(2.0).position.x,1e-10)
        e.physics(a.id,true,2.0,Vec3())
        assertEquals(16.0,body(3.0).position.x,1e-10)
        assertEquals(1.0,body(0.5).position.x,1e-10)
    }
    @Test fun checkpointRestoresFutureAndResetReplays(){
        e.configure(scene,60,-10f,0)
        e.physics(a.id,true,1.0)
        assertEquals(a.position,body(0.5).position)
        e.mark(2000)
        e.configure(scene,60,0f,2000)
        assertEquals(15.0,body(3.0).position.y,1e-10)
        e.restore(2000)
        assertEquals(10.0,body(3.0).position.y,1e-10)
        e.clear()
        assertEquals(10.0,body(3.0).position.y,1e-10)
        e.physics(a.id,false,3.0)
        assertEquals(a.position,body(3.0).position)
    }
    @Test fun invalidInputsAndKeyedOrParentedTargetsRejected(){
        assertTrue(runCatching{e.physics(a.id,true,0.0,Vec3(Double.NaN))}.isFailure)
        assertTrue(runCatching{e.setMass(a.id,0.0,0)}.isFailure)
        for(target in listOf(a.copy(parentId=b.id),a.copy(keys=listOf(PoseKey(0,a.position,a.rotation,a.scale))))){
            e.configure(Scene(listOf(target,b)),120,-10f,0)
            assertTrue(runCatching{e.physics(a.id,true,0.0)}.isFailure)
        }
    }
    @Test fun fractionalFrameChangeStartsAtExactTime(){
        val t=SessionTimeline(SceneController(scene),{60 to 0f},{_,_->},{})
        try{
            val sec=1.0/60
            t.show(t.experiment.state(sec))
            t.physics(a.id,true,Vec3(6.0))
            t.setMass(a.id,3.0)
            t.configure()
            assertEquals(2.0,t.shown!!.bodies.getValue(a.id).flight!!.acceleration.x,0.0)
            assertEquals(1.0,t.experiment.state(sec+1).bodies.getValue(a.id).position.x,1e-9)
        }finally{t.close()}
    }
    @Test fun headlessCommandsRewindAndRestore(){
        val controller=SceneController(scene)
        val t=SessionTimeline(controller,{120 to -10f},{_,_->},{error("No scene write")})
        fun command(op:String,p:JSONObject=JSONObject())=t.command(true,p.put("op",op))
        fun status()=t.command(false,JSONObject().put("object_id",a.id))
        try{
            command("physics",JSONObject().put("object_id",a.id).put("enabled",true)
                .put("force_n",JSONArray("[0,2,0]")).put("velocity_m_s",JSONArray("[0,1,0]")))
            command("seek",JSONObject().put("ms",1000))
            command("save")
            command("reset")
            assertFalse(t.preview)
            command("seek",JSONObject().put("ms",1000))
            assertEquals(27.0,status().getJSONArray("position").getDouble(1),1e-9)
            assertEquals(-7.0,status().getJSONArray("velocity").getDouble(1),1e-9)
            assertEquals(-8.0,status().getJSONArray("acceleration_m_s2").getDouble(1),1e-9)
            assertSame(scene,controller.getScene())
        }finally{t.close()}
    }
}
