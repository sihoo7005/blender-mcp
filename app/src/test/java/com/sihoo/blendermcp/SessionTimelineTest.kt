package com.sihoo.blendermcp

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class SessionTimelineTest {
    private val obj=SceneObject(primitive=Primitive.CUBE)
    private val controller=SceneController(Scene(listOf(obj)))
    private var defaults=120 to -9.81f
    private var writes=0
    private var fail=false
    private val timeline=SessionTimeline(controller,{defaults},{hz,g->defaults=hz to g},{
        check(!fail)
        writes++
    })
    @After fun close(){timeline.close()}
    private fun edit(op:String,p:JSONObject=JSONObject())=timeline.command(true,p.put("op",op))
    private fun target()=JSONObject().put("object_id",obj.id)
    private fun status()=timeline.command(false,target())
    private fun at(ms:Int)=JSONObject().put("ms",ms)

    @Test fun closedEditorRestoresConditionsAndTime(){
        var draws=0
        timeline.changed={draws++}
        edit("seek",at(1250))
        timeline.changed=null
        edit("configure",target().put("mass_kg",2.5).put("hz",60).put("gravity_y",-2))
        edit("save")
        edit("seek",at(7000))
        edit("configure",target().put("mass_kg",3).put("hz",240))
        edit("restore",at(1250))
        assertEquals(1,draws)
        assertEquals(1250,status().getInt("ms"))
        assertEquals(60 to -2f,defaults)
        assertEquals(2.5,status().getDouble("mass_kg"),0.0)
        timeline.changed={draws++}
        edit("reset")
        assertEquals(2,draws)
        assertEquals(0,status().getJSONArray("marks").length())
        assertFalse(status().getBoolean("preview"))
        assertEquals(0,writes)
    }
    @Test fun playbackWithoutDisplayTicksAndPauses(){
        timeline.changed={}
        edit("play")
        timeline.changed=null
        val deadline=System.nanoTime()+2000000000L
        while(status().getInt("ms")==0 && System.nanoTime()<deadline)Thread.sleep(5)
        assertTrue(status().getInt("ms")>0)
        assertTrue(status().getBoolean("playing"))
        val paused=edit("pause").getInt("ms")
        assertFalse(status().getBoolean("playing"))
        timeline.changed={}
        timeline.sync()
        assertEquals(paused,status().getInt("ms"))
        assertEquals(0,writes)
    }
    @Test fun backgroundKeysPersistAndInvalidateMarks(){
        edit("save")
        edit("key",target().put("ms",0).put("position",org.json.JSONArray("[1,0,0]")))
        edit("key",target().put("ms",1000).put("position",org.json.JSONArray("[3,0,0]")))
        edit("seek",at(500))
        assertEquals(2.0,status().getJSONArray("position").getDouble(0),0.0)
        assertEquals(Vec3(),controller.getScene().objects.single().position)
        assertEquals(0,status().getJSONArray("marks").length())
        edit("delete_key",target().put("ms",1000))
        assertEquals(1,status().getInt("key_count"))
        assertEquals(3,writes)
    }
    @Test fun failedWriteKeepsOriginalScene(){
        fail=true
        assertTrue(runCatching{edit("key",target().put("ms",100))}.isFailure)
        assertEquals(obj,controller.getScene().objects.single())
        assertFalse(controller.canRedo)
        assertEquals(0,status().getInt("key_count"))
    }
    @Test fun rejectsInvalidSeekAndMissingMark(){
        edit("seek",at(345))
        assertTrue(runCatching{edit("seek",at(-1))}.isFailure)
        assertTrue(runCatching{edit("restore",at(111))}.isFailure)
        assertEquals(345,status().getInt("ms"))
    }
}
