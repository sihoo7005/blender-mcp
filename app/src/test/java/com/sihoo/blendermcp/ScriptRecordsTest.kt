package com.sihoo.blendermcp

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ScriptRecordsTest {
    @Test fun recordsPersistEditUndoAndProtectOldScenes() = runBlocking {
        val c = SceneController(); c.create(Primitive.CUBE); val before = c.getScene()
        val sources = listOf("model.mesh('x',[[0,0,0],[1,0,0],[0,1,0]],[0,1,2]);")
        val batch = ScriptResultParser.parseChanges(ScriptRuntime.executeSources(sources, ScriptResultParser.snapshot(before), true), 1)
        val ids = c.applyScriptChanges(before, batch.changes, sources)
        val saved = c.getScene(); val record = saved.scripts.single()
        assertEquals(ids, record.runs.single().createdIds)
        assertEquals(saved, SceneJson.decode(SceneJson.encode(saved)))
        assertFalse(org.json.JSONObject(SceneJson.encode(saved, includeMeshes = false)).has("scripts"))
        c.updateScript(record.id, 1, "model.output(1);")
        assertEquals(2, c.getScene().scripts.single().revisions.size)
        assertThrows(IllegalArgumentException::class.java) { c.updateScript(record.id, 1, "1") }
        c.undo(); assertEquals(saved, c.getScene()); c.undo(); assertEquals(before, c.getScene())
        c.redo(); assertEquals(saved, c.getScene())
    }
    @Test fun recordsBelongToCodeNotCurrentGroup() = runBlocking {
        val c = SceneController(); val before = c.getScene()
        val codes = listOf("model.mesh('a',[[0,0,0],[1,0,0],[0,1,0]],[0,1,2]);", "model.mesh('b',[[0,0,0],[1,0,0],[0,1,0]],[0,1,2]);")
        val changes = ScriptResultParser.parseChanges(ScriptRuntime.executeSources(codes, "[]", true), 2).changes
        val ids = c.applyScriptChanges(before, changes, codes)
        assertEquals(ids[0], c.getScene().scripts[0].runs.single().createdIds.single())
        assertEquals(ids[1], c.getScene().scripts[1].runs.single().createdIds.single())
        c.select(ids[0]); c.ungroupSelection(); c.delete(ids[0])
        assertEquals(ids[0], c.getScene().scripts[0].runs.single().createdIds.single())
        assertEquals(c.getScene(), SceneJson.decode(SceneJson.encode(c.getScene())))
    }
    @Test fun updateOnlyPermittedTargetsAndPersistHistory() {
        val a = SceneObject(id="obj-a", primitive=Primitive.CUBE, groupId="manual")
        val b = SceneObject(id="obj-b", primitive=Primitive.SPHERE)
        val script = SavedScript("script1", listOf(ScriptRevision(1, "1;")))
        val c = SceneController(Scene(objects=listOf(a,b), scripts=listOf(script))); val before=c.getScene()
        val edits = listOf(ScriptChange.Transform(a.id, Vec3(2.0,0.0,0.0), null, null), ScriptChange.Rename(a.id, "new"))
        assertTrue(c.applyScriptChanges(before, edits, rerunId=script.id, updateTargets=setOf(a.id)).isEmpty())
        val after=c.getScene(); assertEquals(a.id, after.objects[0].id); assertEquals("manual", after.objects[0].groupId)
        assertEquals(b, after.objects[1]); assertEquals("update", after.scripts.single().runs.single().mode)
        assertEquals(listOf(a.id), after.scripts.single().runs.single().targetIds)
        assertEquals(after, SceneJson.decode(SceneJson.encode(after)))
        c.undo(); assertEquals(before,c.getScene()); c.redo(); assertEquals(after,c.getScene())
        for (bad in listOf(ScriptChange.Delete(a.id), ScriptChange.Rename(b.id,"other"), ScriptChange.Transform("missing",null,null,null))) {
            assertThrows(IllegalArgumentException::class.java) { c.applyScriptChanges(after, listOf(bad), rerunId=script.id, updateTargets=setOf(a.id)) }
            assertSame(after,c.getScene())
        }
        assertThrows(IllegalArgumentException::class.java) { c.applyScriptChanges(after, emptyList(), rerunId=script.id, updateTargets=setOf("missing")) }
        assertSame(after,c.getScene())
    }
    @Test fun rerunAppendRecordsAndConflictIsAtomic() {
        val record = SavedScript("script1", listOf(ScriptRevision(1,"1;")))
        val c = SceneController(Scene(scripts=listOf(record))); val original = c.getScene()
        c.applyScriptChanges(original, emptyList(), rerunId=record.id)
        assertEquals(1, c.getScene().scripts.single().runs.size)
        val changed = c.getScene()
        assertThrows(IllegalArgumentException::class.java) { c.applyScriptChanges(original, emptyList(), rerunId=record.id) }
        assertSame(changed, c.getScene()); c.undo(); assertEquals(original, c.getScene())
        val objectId = "existing"
        val protected = SceneController(Scene(objects=listOf(SceneObject(id=objectId, primitive=Primitive.CUBE)), scripts=listOf(record)))
        val protectedBefore = protected.getScene()
        assertThrows(IllegalArgumentException::class.java) { protected.applyScriptChanges(protectedBefore, listOf(ScriptChange.Delete(objectId)), rerunId=record.id) }
        assertSame(protectedBefore, protected.getScene())
    }
}
