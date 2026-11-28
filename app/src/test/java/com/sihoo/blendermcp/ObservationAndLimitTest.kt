package com.sihoo.blendermcp

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject
import kotlinx.coroutines.runBlocking
import kotlin.math.PI

class ObservationAndLimitTest {
    @Test fun requestedLimitsAre100TimesDefaultsButClampedToEngine() {
        val s=ScriptLimitSettings(LimitField.entries.associateWith { it.maximum })
        for(f in LimitField.entries){ assertEquals(f.default*100,s[f]); assertEquals(f.engine,s.effective(f)) }
        assertEquals(64L,ScriptLimitSettings.defaults()[LimitField.HEAP])
        assertThrows(IllegalArgumentException::class.java){ScriptLimitSettings(mapOf(LimitField.CHANGES to 204801L))}
    }
    @Test fun effectiveGeometryEnforcedByRuntimeAndParser() = runBlocking {
        val limits=RunGeometryLimits(changes=2,vertices=3,indices=3)
        val err=assertThrows(ScriptLimitException::class.java){runBlocking{
            ScriptRuntime.executeSources(listOf("for(let i=0;i<3;i++) model.rename('a','b')"),"[]",false,geometry=limits)
        }}
        assertEquals("change_limit",err.code);assertEquals(3,err.current);assertEquals(2,err.maximum)
        val raw=ScriptRuntime.execute("for(let i=0;i<3;i++) model.rename('a','b')")
        assertThrows(Exception::class.java){ScriptResultParser.parseChanges(raw,geometry=limits)}
        Unit
    }
    @Test fun focusUsesWorldBoundsAndDescendantsWithoutChangingScene() {
        val root=SceneObject(id="root",primitive=Primitive.CUBE,position=Vec3(3.0,0.0,0.0))
        val child=SceneObject(id="child",primitive=Primitive.CUBE,position=Vec3(4.0,0.0,0.0),parentId=root.id)
        val far=SceneObject(id="far",primitive=Primitive.CUBE,position=Vec3(100.0,0.0,0.0))
        val scene=Scene(listOf(root,child,far))
        val current=ObservationPose(D3(0.0,0.0,0.0),.65,.45,4.0,.1,1000.0)
        assertEquals(current,ObservationFraming.pose(scene,ObservationSpec(),1.0,current))
        val focused=ObservationFraming.pose(scene,ObservationSpec(2048,"front",setOf("root")),1.0,current)
        assertEquals(5.0,focused.target.x,1e-9);assertEquals(0.0,focused.yaw,1e-9)
        assertTrue(focused.distance>2.5);assertTrue(focused.near>0 && focused.far>focused.distance)
        val top=ObservationFraming.pose(scene,ObservationSpec(1280,"top",setOf("root")),1.0,current)
        assertEquals(PI/2,top.pitch,1e-9);assertEquals(-1.0,top.up().z,1e-9)
        assertEquals(listOf(root,child,far),scene.objects)
        assertThrows(IllegalArgumentException::class.java){ObservationFraming.pose(scene,ObservationSpec(targetIds=setOf("missing")),1.0,current)}
        assertThrows(IllegalArgumentException::class.java){ObservationSpec.parse(JSONObject("{\"max_dimension\":2049}"))}
        assertThrows(IllegalArgumentException::class.java){ObservationSpec.parse(JSONObject("{\"target_ids\":[\"root\",\"root\"]}"))}
    }
}
