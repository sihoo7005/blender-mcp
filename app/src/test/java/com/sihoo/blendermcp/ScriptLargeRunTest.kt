package com.sihoo.blendermcp

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class ScriptLargeRunTest {
    @Test fun bulkEditsAndBoundaryAreAtomic() = runBlocking {
        val scene=Scene((0 until 4096).map { SceneObject(id="part$it",primitive=Primitive.CUBE) })
        val c=SceneController(scene)
        val code="for(const o of model.list(['id']))model.setMaterial(o.id,{baseColor:[1,0,0,1],metallic:0,roughness:.5,emissive:[0,0,0]}); model.output(4096)"
        val result=ScriptResultParser.parseChanges(ScriptRuntime.execute(code,ScriptResultParser.snapshot(scene)))
        assertEquals(4096,result.changes.size)
        c.applyScriptChanges(scene,result.changes)
        assertEquals(4096,c.getScene().objects.count{it.material.baseColor.x==1.0})
        c.undo(); assertEquals(scene,c.getScene())
        val err=assertThrows(ScriptLimitException::class.java){runBlocking{ScriptRuntime.execute("for(let i=0;i<4097;i++)model.rename('part0','x')")}}
        assertEquals("change_limit",err.code); assertEquals(4097,err.current); assertEquals(4096,err.maximum); assertEquals("rename",err.functionName)
        assertFalse(ScriptSafety.disables(err.code))
    }
    @Test fun fullMeshCountAndBatches() = runBlocking {
        val source="for(let i=0;i<32;i++)model.mesh('part'+i,[[0,0,0],[1,0,0],[0,1,0]],[0,1,2]);"
        val batch=ScriptResultParser.parseChanges(ScriptRuntime.executeSources(List(16){source},"[]",true),16)
        assertEquals(512,batch.changes.size)
        val c=SceneController(); val before=c.getScene(); val ids=c.applyScriptChanges(before,batch.changes)
        assertEquals(512,ids.size); assertEquals(512,c.getScene().objects.size); c.undo(); assertEquals(before,c.getScene())
        val err=assertThrows(ScriptLimitException::class.java){runBlocking{ScriptRuntime.execute("for(let i=0;i<513;i++)model.mesh('p',[[0,0,0],[1,0,0],[0,1,0]],[0,1,2]);")}}
        assertEquals("mesh_count_limit",err.code)
    }
    @Test fun packedGeometryBoundaryAndPrecision() = runBlocking {
        val source="const v=[], f=[];for(let i=0;i<250000;i++)v.push([i*.000012345678901, i%13, 0]);for(let i=0;i<1500000;i++)f.push(i%250000);model.mesh('large',v,f);model.output(1);"
        val raw=ScriptRuntime.execute(source)
        val obj=JSONObject(raw).getJSONArray("changes").getJSONObject(0)
        assertTrue(obj.has("packed"))
        val mesh=(ScriptResultParser.parseChanges(raw).changes.single() as ScriptChange.Mesh).draft.mesh
        assertEquals(250000,mesh.vertexCount); assertEquals(1500000,mesh.indexCount)
        assertEquals(249999*.000012345678901,mesh.vertexX(249999),1e-13)
        assertEquals(249999,mesh.indexAt(1499999))
        val packed=obj.getJSONObject("packed"); packed.put("data","AAAA")
        val invalid=JSONObject().put("changes",org.json.JSONArray().put(obj)).put("output",0)
        assertThrows(Exception::class.java){ScriptResultParser.parseChanges(invalid.toString())}
        Unit
    }
    @Test fun longCodeAndAdaptiveBudgets() = runBlocking {
        val suffix="*/model.output(42)"
        val code="/*"+"a".repeat(ScriptLimits.CODE_BYTES-2-suffix.length)+suffix
        assertEquals(42,JSONObject(ScriptRuntime.execute(code)).getInt("output"))
        assertEquals(0,ScriptLimits.snapshotBudget(0)); assertEquals(16*1024*1024,ScriptLimits.snapshotBudget(1024L*1024*1024))
        assertEquals(64*1024*1024,ScriptLimits.resultBudget(1024L*1024*1024))
    }
}
