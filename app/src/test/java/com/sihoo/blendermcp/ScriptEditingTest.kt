package com.sihoo.blendermcp

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ScriptEditingTest {
    @Test fun largeScenePaginationScopedEditingAndLimits() {
        val objects=(0 until 292).map { i -> SceneObject(id="o$i",primitive=Primitive.CUBE,name="객체 $i") }
        val scene=Scene(objects); val received=mutableListOf<String>(); var offset=0
        do {
            val page=SceneQuery.query(scene,"list",offset,17,null,"request")
            val data=page.getJSONArray("objects")
            for (i in 0 until data.length()) received.add(data.getJSONObject(i).getString("id"))
            assertTrue(page.toString().toByteArray(Charsets.UTF_8).size < 30000)
            val next=if(page.isNull("next_offset")) null else page.getInt("next_offset")
            if(next==null) break
            offset=next
        } while(true)
        assertEquals(objects.map { it.id },received)
        assertEquals(292,SceneQuery.query(scene,"summary",0,25,null,"request").getInt("object_count"))
        assertEquals(292,org.json.JSONArray(ScriptResultParser.snapshot(scene)).length())
        val limit=assertThrows(ScriptResultParser.LimitExceeded::class.java) { ScriptResultParser.snapshot(scene, maxBytes=1024) }
        assertTrue(limit.current > 1024); assertEquals(1024,limit.maximum); assertEquals("bytes",limit.unit)
        assertEquals("[]",ScriptResultParser.snapshot(scene,emptySet()))
        val scope=setOf("o1","o2")
        assertEquals(2,org.json.JSONArray(ScriptResultParser.snapshot(scene,scope)).length())
        val controller=SceneController(scene)
        assertThrows(IllegalArgumentException::class.java) { controller.applyScriptChanges(scene,listOf(ScriptChange.Visible("o1",false),ScriptChange.Visible("o3",false)),scopeTargets=scope) }
        assertSame(scene,controller.getScene()); assertFalse(controller.canUndo)
        controller.applyScriptChanges(scene,listOf(ScriptChange.Parent("o2","o1"),ScriptChange.Visible("o2",false)),scopeTargets=scope)
        assertEquals("o1",controller.getScene().objects[2].parentId); assertFalse(controller.getScene().objects[2].visible)
        assertEquals(objects.drop(3),controller.getScene().objects.drop(3))
        assertEquals(2,org.json.JSONArray(ScriptResultParser.snapshot(controller.getScene(),setOf("o2"))).length())
        controller.undo(); assertEquals(scene,controller.getScene())
    }
    @Test fun fullSnapshotAndEmptyScope() = runBlocking {
        val scene=Scene((0 until 1000).map { SceneObject(id="o$it",primitive=Primitive.CUBE,name="part $it") })
        val snapshot=ScriptResultParser.snapshot(scene)
        assertTrue(snapshot.toByteArray(Charsets.UTF_8).size > ScriptResultTransfer.CHUNK_BYTES)
        val parsed=ScriptResultParser.parseChanges(ScriptRuntime.execute("model.output({count:model.list(['id']).length, first:model.get('o0',['name'])})",snapshot))
        val output=parsed.output as org.json.JSONObject
        assertEquals(1000,output.getInt("count")); assertEquals(1,output.getJSONObject("first").length())
        val controller=SceneController(scene)
        assertThrows(IllegalArgumentException::class.java) { controller.applyScriptChanges(scene,listOf(ScriptChange.Visible("o0",false)),scopeTargets=emptySet()) }
        assertSame(scene,controller.getScene())
        val batch=ScriptResultParser.parseChanges(ScriptRuntime.execute("model.mesh('new',[[0,0,0],[1,0,0],[0,1,0]],[0,1,2]); model.output(model.list().length)",ScriptResultParser.snapshot(scene,emptySet())))
        assertEquals(0,batch.output); controller.applyScriptChanges(scene,batch.changes,scopeTargets=emptySet())
        assertEquals(1001,controller.getScene().objects.size); controller.undo(); assertEquals(scene,controller.getScene())
    }
    @Test fun scriptParentVisibilityTemporaryHandlesAndUndo() = runBlocking {
        val controller=SceneController(); val before=controller.getScene()
        val codes=listOf("""
            const p=model.mesh('parent',[[0,0,0],[1,0,0],[0,1,0]],[0,1,2]);
            const c=model.mesh('child',[[0,0,0],[1,0,0],[0,1,0]],[0,1,2]);
            model.setTransform(p,{position:[3,0,0]}); model.setParent(c,p); model.setVisible(c,false);
        """.trimIndent(), "model.output(model.list().map(x=>({id:x.id,parentId:x.parentId,visible:x.visible})))")
        val batch=ScriptResultParser.parseChanges(ScriptRuntime.executeSources(codes,ScriptResultParser.snapshot(before),true),2)
        assertTrue(batch.output.toString().contains("\"visible\":false"))
        val ids=controller.applyScriptChanges(before,batch.changes)
        val scene=controller.getScene(); val child=scene.objects.last()
        assertEquals(ids[0],child.parentId); assertFalse(child.visible)
        assertEquals(0.0,WorldTransforms.calculate(scene).getValue(child.id)[12],1e-8)
        val snapshot=ScriptResultParser.snapshot(scene)
        assertTrue(snapshot.contains("\"parentId\":\"${ids[0]}\""))
        controller.undo(); assertEquals(before,controller.getScene()); controller.redo(); assertEquals(scene,controller.getScene())
    }

    @Test fun invalidParentVisibilityAndNoopAreAtomic() {
        val p=SceneObject(id="p",primitive=Primitive.CUBE)
        val c=SceneObject(id="c",primitive=Primitive.CUBE,parentId="p",visible=false)
        val before=Scene(listOf(p,c)); val controller=SceneController(before)
        controller.applyScriptChanges(before,listOf(ScriptChange.Parent("c","p"),ScriptChange.Visible("c",false)))
        assertFalse(controller.canUndo); assertEquals(before,controller.getScene())
        for (changes in listOf(listOf(ScriptChange.Visible("p",false),ScriptChange.Parent("p","c")),listOf(ScriptChange.Parent("c","missing")))) {
            assertThrows(IllegalArgumentException::class.java) { controller.applyScriptChanges(before,changes) }
            assertSame(before,controller.getScene()); assertFalse(controller.canUndo)
        }
        assertThrows(Exception::class.java) { ScriptResultParser.parseChanges("""{"changes":[{"op":"visible","id":"c","visible":1}],"output":null}""") }
        val hidden=before.copy(objects=listOf(p.copy(visible=false),c))
        assertTrue(SceneHierarchy.visibleIds(hidden).isEmpty())
    }

    @Test fun savedModeTargetsProtectOtherObjects() {
        val p=SceneObject(id="p",primitive=Primitive.CUBE)
        val c=SceneObject(id="c",primitive=Primitive.CUBE)
        val saved=SavedScript("s",listOf(ScriptRevision(1,"model.output(0)")))
        val scene=Scene(listOf(p,c),scripts=listOf(saved)); val controller=SceneController(scene)
        val operations=listOf(ScriptChange.Parent("c","p"), ScriptChange.Visible("c",false))
        assertThrows(IllegalArgumentException::class.java) { controller.applyScriptChanges(scene,operations,rerunId="s",updateTargets=setOf("p")) }
        assertThrows(IllegalArgumentException::class.java) { controller.applyScriptChanges(scene,operations,rerunId="s") }
        assertSame(scene,controller.getScene()); assertFalse(controller.canUndo)
        controller.applyScriptChanges(scene,operations,rerunId="s",updateTargets=setOf("c"))
        assertEquals("p",controller.getScene().objects.last().parentId)
        assertFalse(controller.getScene().objects.last().visible)
        controller.undo(); assertEquals(scene,controller.getScene())
    }
    @Test fun editsExistingAndCreatedInOneUndo() = runBlocking {
        val c = SceneController(); c.create(Primitive.CUBE); val original = c.getScene()
        val id = original.objects.single().id
        val code = """
            const o = model.list()[0]; model.output(model.get(o.id));
            model.rename(o.id, 'renamed'); model.setTransform(o.id, {position:[1,2,3]});
            const h = model.mesh('triangle', [[0,0,0],[1,0,0],[0,1,0]], [0,1,2]);
            model.setTransform(h, {scale:[2,2,2]});
        """.trimIndent()
        val batch = ScriptResultParser.parseChanges(ScriptRuntime.execute(code, ScriptResultParser.snapshot(original)))
        assertTrue(batch.output.toString().contains(id))
        val ids = c.applyScriptChanges(original, batch.changes)
        assertEquals(1, ids.size); assertEquals("renamed", c.getScene().objects.first().name)
        assertEquals(Vec3(1.0,2.0,3.0), c.getScene().objects.first().position)
        assertEquals(Vec3(2.0,2.0,2.0), c.getScene().objects.last().scale)
        c.undo(); assertEquals(original, c.getScene())
    }
    @Test fun invalidChangesAndConflictAreAtomic() {
        val c = SceneController(); c.create(Primitive.CUBE); val before = c.getScene(); val id = before.objects.single().id
        val operations = listOf(ScriptChange.Rename(id, "ok"), ScriptChange.Delete("missing"))
        assertThrows(IllegalArgumentException::class.java) { c.applyScriptChanges(before, operations) }
        assertSame(before, c.getScene())
        assertThrows(IllegalArgumentException::class.java) { c.applyScriptChanges(before, listOf(ScriptChange.Delete(id), ScriptChange.Delete(id))) }
        assertThrows(IllegalArgumentException::class.java) { c.applyScriptChanges(before, listOf(ScriptChange.Transform(id, null, null, Vec3(0.0,1.0,1.0)))) }
        assertSame(before, c.getScene()); c.create(Primitive.SPHERE); val after = c.getScene()
        assertThrows(IllegalArgumentException::class.java) { c.applyScriptChanges(before, operations) }; assertSame(after, c.getScene())
    }
    @Test fun materialApiUpdatesSnapshotAndUsesOneUndo() = runBlocking {
        val c = SceneController(); c.create(Primitive.CUBE); val original = c.getScene(); val obj = original.objects.single()
        val code = "model.setMaterial('${obj.id}', {baseColor:[0.2,0.3,0.4,0.5], metallic:0.8, roughness:0.25, emissive:[1,0,2]}); model.output(model.get('${obj.id}').material);"
        val batch = ScriptResultParser.parseChanges(ScriptRuntime.execute(code, ScriptResultParser.snapshot(original)))
        c.applyScriptChanges(original, batch.changes)
        val expected = PbrMaterial(Vec4(.2,.3,.4,.5),.8,.25,Vec3(1.0,0.0,2.0))
        assertEquals(expected, c.getScene().objects.single().material)
        c.undo(); assertEquals(original, c.getScene())
    }
}
