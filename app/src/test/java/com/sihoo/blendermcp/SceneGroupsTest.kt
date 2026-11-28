package com.sihoo.blendermcp

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SceneGroupsTest {
    @Test fun nestedGroupsPersistAndUndoWithoutTransformChanges() {
        val a=SceneObject(id="a",primitive=Primitive.CUBE,groupId="legacy",position=Vec3(1.0,2.0,3.0))
        val b=SceneObject(id="b",primitive=Primitive.SPHERE,parentId="a")
        val original=Scene(listOf(a,b))
        val scene=SceneGroups.create(original,"학교",null,setOf("b"),setOf("legacy"),"school")
        val named=SceneGroups.rename(scene,"legacy","교실")
        assertEquals(setOf("a","b"),SceneGroups.members(named,"school"))
        assertEquals(a,named.objects.first()); assertEquals(b.parentId,named.objects.last().parentId)
        assertThrows(IllegalArgumentException::class.java){SceneGroups.move(named,"school","legacy")}
        assertEquals(named,SceneJson.decode(SceneJson.encode(named)))
        val stream=ByteArrayOutputStream();SceneBinary.write(named,stream)
        val bytes=stream.toByteArray();assertEquals(named,SceneBinary.read(ByteArrayInputStream(bytes),bytes.size.toLong()))
        val c=SceneController(original);c.applyGroupEdit(named);c.selectGroup("school")
        assertEquals(setOf("a","b"),c.state.selection)
        c.duplicateSelection();assertEquals(4,c.getScene().objects.size)
        val copied=c.getScene().objects.takeLast(2); val copyChild=copied.first().groupId!!
        assertEquals(copied.last().groupId,SceneGroups.all(c.getScene()).getValue(copyChild).parentId)
        c.undo();assertEquals(named,c.getScene());c.undo();assertEquals(original,c.getScene())
        val dissolved=SceneGroups.dissolve(named,"school")
        assertEquals(2,dissolved.objects.size);assertNull(dissolved.objects.last().groupId)
        assertNull(SceneGroups.all(dissolved).getValue("legacy").parentId)
    }
    @Test fun groupEditsAndPagedMembersAreValidated() {
        val scene=Scene(listOf(SceneObject(id="a",primitive=Primitive.CUBE)))
        val (next,id)=SceneGroups.execute(scene,JSONObject("""{"action":"create","name":"학교","parent_id":null,"object_ids":["a"],"child_group_ids":[]}"""))
        assertNotNull(id);assertEquals(id,next.objects.single().groupId)
        val page=SceneGroups.query(next,JSONObject().put("action","group_members").put("group_id",id).put("limit",1))
        assertEquals("a",page.getJSONArray("items").getJSONObject(0).getString("id"))
        assertThrows(Exception::class.java){SceneGroups.execute(next,JSONObject("""{"action":"assign","group_id":null,"object_ids":["missing"]}"""))}
        assertEquals(1,next.objects.size)
    }
    @Test fun flatVerticesAndPartialMaterialPreserveOtherFields() = runBlocking {
        val c=SceneController();val original=c.getScene()
        val code="const id=model.mesh('triangle',[0,0,0,1,0,0,0,1,0],[0,1,2]);model.setMaterial(id,{metallic:.8});model.setMaterial(id,{roughness:.2});"
        val changes=ScriptResultParser.parseChanges(ScriptRuntime.execute(code)).changes
        val ids=c.applyScriptChanges(original,changes);val created=c.getScene()
        val obj=created.objects.single()
        assertEquals(.8,obj.material.metallic,1e-9);assertEquals(.2,obj.material.roughness,1e-9);assertEquals(PbrMaterial().baseColor,obj.material.baseColor)
        val raw=ScriptRuntime.execute("model.output(model.get('${ids.single()}',['vertexCount','indexCount']))",ScriptResultParser.snapshot(created))
        val output=JSONObject(raw).getJSONObject("output")
        assertEquals(3,output.getInt("vertexCount"));assertEquals(3,output.getInt("indexCount"))
        val failure=assertThrows(ScriptReportedException::class.java){runBlocking{ScriptRuntime.execute("model.setMaterial('a',{emissive:[0,-1,0]})")}}
        assertEquals("invalid_material_emissive",failure.detail.message)
        c.undo();assertEquals(original,c.getScene())
    }
}
