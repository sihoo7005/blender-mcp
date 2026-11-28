package com.sihoo.blendermcp

import org.junit.Assert.*
import org.junit.Test

class ScriptReplaceTest {
    private fun draft() = MeshDraft("new", TriangleMesh(listOf(Vec3(), Vec3(1.0,0.0,0.0), Vec3(0.0,1.0,0.0)), listOf(0,1,2)))
    @Test fun replaceIsAtomicAndDeleteScriptKeepsObjects() {
        val a=SceneObject(id="old-a", primitive=Primitive.CUBE, groupId="user-group")
        val b=SceneObject(id="old-b", primitive=Primitive.SPHERE)
        val user=SceneObject(id="user", primitive=Primitive.CUBE)
        val script=SavedScript("s1",listOf(ScriptRevision(1,"1;")),listOf(ScriptRun(1,listOf(a.id,"gone")),ScriptRun(1,listOf(b.id))))
        val c=SceneController(Scene(objects=listOf(a,b,user),scripts=listOf(script))); val before=c.getScene()
        val replaced=replaceTargets(before,"s1"); assertEquals(setOf(a.id,b.id),replaced)
        val ids=c.applyScriptChanges(before,listOf(ScriptChange.Mesh("~0",draft(),0)),rerunId="s1",replaceIds=replaced)
        val after=c.getScene(); assertEquals(listOf(user.id,ids.single()),after.objects.map { it.id })
        assertEquals(replaced,after.scripts.single().runs.last().removedIds.toSet())
        assertEquals(after,SceneJson.decode(SceneJson.encode(after)))
        c.undo(); assertEquals(before,c.getScene()); c.redo(); assertEquals(after,c.getScene())
        c.deleteScript("s1",1); assertTrue(c.getScene().scripts.isEmpty()); assertEquals(after.objects,c.getScene().objects)
        c.undo(); assertEquals(after,c.getScene())
    }
    @Test fun rejectsEmptySharedAndUnrelatedEdits() {
        val a=SceneObject(id="a",primitive=Primitive.CUBE); val s=SavedScript("s",listOf(ScriptRevision(1,"1")),listOf(ScriptRun(1,listOf("a"))))
        val other=SavedScript("t",listOf(ScriptRevision(1,"1")),listOf(ScriptRun(1,emptyList(),"update",listOf("a"))))
        assertThrows(IllegalArgumentException::class.java) { replaceTargets(Scene(objects=listOf(a),scripts=listOf(s,other)),"s") }
        assertThrows(IllegalArgumentException::class.java) { replaceTargets(Scene(scripts=listOf(s)),"s") }
        val c=SceneController(Scene(objects=listOf(a),scripts=listOf(s))); val before=c.getScene()
        assertThrows(IllegalArgumentException::class.java) { c.applyScriptChanges(before,emptyList(),rerunId="s",replaceIds=setOf("a")) }
        assertThrows(IllegalArgumentException::class.java) { c.applyScriptChanges(before,listOf(ScriptChange.Delete("a")),rerunId="s",replaceIds=setOf("a")) }
        assertThrows(IllegalArgumentException::class.java) { c.deleteScript("s",2) }
        assertSame(before,c.getScene())
    }
}
