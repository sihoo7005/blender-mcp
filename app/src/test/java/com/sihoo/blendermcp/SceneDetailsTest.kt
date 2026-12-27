package com.sihoo.blendermcp

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class SceneDetailsTest {
    @Test fun meshEditsAndStudioSurviveSaveAndUndo() {
        val mesh = TriangleMesh(listOf(Vec3(), Vec3(x = 1.0), Vec3(y = 1.0)), listOf(0, 1, 2))
        val obj = SceneObject(id = "a", meshId = "mesh", primitive = Primitive.MESH)
        val initial = Scene(listOf(obj, obj.copy(id = "b")), mapOf("mesh" to mesh))
        val controller = SceneController(initial)
        fun edit(command: String, value: String) {
            RemoteSceneDetails.edit(controller, command, JSONObject(value), Long.MAX_VALUE) {}
        }

        edit("mesh_edit", """{"action":"move_edge","object_id":"a","face_index":0,"edge":0,"delta":[0,0,1]}""")
        edit("mesh_edit", """{"action":"move_face","object_id":"a","face_index":0,"delta":[0,0,1]}""")
        val moved = vertexMesh(controller.getScene(), "a").second
        assertEquals(listOf(2.0, 2.0, 1.0), moved.vertices.map { it.z })
        edit("mesh_edit", """{"action":"uv","object_id":"a","coordinates":{"0":[0,1]}}""")
        val beforeExtrude = controller.getScene()
        edit("mesh_edit", """{"action":"extrude_face","object_id":"a","face_index":0,"distance":1}""")
        val extruded = controller.getScene()
        assertEquals(listOf(3, 4, 5), faceIndices(vertexMesh(extruded, "a").second, 0))
        assertEquals(21, vertexMesh(extruded, "a").second.indexCount)
        assertEquals(0.0 to 1.0, extruded.objects.first().surface.uv[3])
        assertSame(mesh, vertexMesh(extruded, "b").second)
        controller.undo()
        assertSame(beforeExtrude, controller.getScene())
        controller.redo()
        assertSame(extruded, controller.getScene())

        edit("mesh_edit", """{"action":"face_material","object_id":"a","face_index":0,"material":{"baseColor":[1,0,0,1],"metallic":0,"roughness":0.5,"emissive":[0,0,0]}}""")
        edit("mesh_edit", """{"action":"texture","object_id":"a","texture":{"width":1,"height":1,"rgba_base64":"/////w=="}}""")
        edit("studio_edit", """{"action":"lighting","lighting":{"direction":[0,-1,0],"color":[1,0.5,0.5],"intensity":80000,"ambient":20000,"background":[0.1,0.2,0.3]}}""")
        edit("studio_edit", """{"action":"camera","camera":{"eye":[0,0,4],"target":[0,0,0],"fov_degrees":55}}""")
        val scene = controller.getScene()
        val bytes = ByteArrayOutputStream().also { SceneBinary.write(scene, it) }.toByteArray()
        val restored = SceneBinary.read(ByteArrayInputStream(bytes), bytes.size.toLong())
        assertEquals(scene, restored)
        val pose = restored.shot!!.pose()
        assertEquals(D3(0.0, 0.0, 4.0), ObservationFraming.pose(restored, ObservationSpec(view = "saved"), 1.0, pose).eye())
        val detail = RemoteSceneDetails.query(restored, "mesh_detail", JSONObject("""{"object_id":"a","offset":0,"limit":1}"""))
        assertEquals(1, detail.getInt("next_offset"))
        assertEquals(7, detail.getInt("total"))
    }
}
