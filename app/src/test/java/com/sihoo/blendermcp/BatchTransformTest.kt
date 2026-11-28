package com.sihoo.blendermcp

import org.junit.Assert.*
import org.junit.Test

class BatchTransformTest {
    @Test fun hierarchyWorldScaleAndAtomicRejection() {
        val p=SceneObject(id="p",primitive=Primitive.CUBE,scale=Vec3(2.0,2.0,2.0))
        val c=SceneObject(id="c",primitive=Primitive.CUBE,parentId="p",position=Vec3(1.0,0.0,0.0))
        val g=SceneObject(id="g",primitive=Primitive.CUBE,parentId="c",position=Vec3(1.0,0.0,0.0))
        val scene=Scene(listOf(p,c,g)); val changed=BatchTransform.transformWorld(scene,setOf("p","g"),0,GizmoMode.SCALE,kotlin.math.ln(2.0))
        assertEquals(g,changed.objects.last())
        val before=WorldTransforms.calculate(scene); val after=WorldTransforms.calculate(changed)
        assertEquals(before.getValue("g")[12]*1.5,after.getValue("g")[12],1e-8)
        val controller=SceneController(scene); controller.transformSelection(scene,changed); controller.undo(); assertEquals(scene,controller.getScene()); controller.redo(); assertEquals(changed,controller.getScene())
        val rotated=scene.copy(objects=listOf(p.copy(rotation=Vec3(0.0,0.0,45.0)),c,g))
        assertThrows(IllegalArgumentException::class.java) { BatchTransform.transformWorld(rotated,setOf("c"),0,GizmoMode.SCALE,kotlin.math.ln(2.0)) }
        val singular=scene.copy(objects=listOf(p.copy(scale=Vec3(0.0,1.0,1.0)),c,g))
        assertThrows(IllegalArgumentException::class.java) { BatchTransform.transformWorld(singular,setOf("c"),0,GizmoMode.SCALE,1.0) }
        assertThrows(IllegalArgumentException::class.java) { BatchTransform.transformWorld(scene.copy(objects=listOf(p.copy(visible=false),c,g)),setOf("c"),0,GizmoMode.SCALE,1.0) }
    }
    @Test fun hierarchyWorldRotationAndAtomicRejection() {
        val p=SceneObject(id="p",primitive=Primitive.CUBE, rotation=Vec3(0.0,0.0,30.0), scale=Vec3(2.0,2.0,2.0))
        val c=SceneObject(id="c",primitive=Primitive.CUBE,parentId="p",position=Vec3(1.0,0.0,0.0))
        val g=SceneObject(id="g",primitive=Primitive.CUBE,parentId="c",position=Vec3(1.0,0.0,0.0))
        val scene=Scene(listOf(p,c,g)); val controller=SceneController(scene)
        val changed=BatchTransform.transformWorld(scene,setOf("p","g"),2,GizmoMode.ROTATE,90.0)
        assertEquals(g, changed.objects.last())
        controller.transformSelection(scene,changed); controller.undo(); assertEquals(scene,controller.getScene()); controller.redo(); assertEquals(changed,controller.getScene())
        val shear=scene.copy(objects=listOf(p.copy(scale=Vec3(2.0,1.0,1.0)),c,g))
        assertThrows(IllegalArgumentException::class.java) { BatchTransform.transformWorld(shear,setOf("c"),2,GizmoMode.ROTATE,45.0) }
        val singular=scene.copy(objects=listOf(p.copy(scale=Vec3(0.0,1.0,1.0)),c,g))
        assertThrows(IllegalArgumentException::class.java) { BatchTransform.transformWorld(singular,setOf("c"),2,GizmoMode.ROTATE,45.0) }
        assertEquals(scene,controller.history().last().scene)
    }
    @Test fun worldMoveThroughParentsAndUndo() {
        val p = SceneObject(id="p", primitive=Primitive.CUBE, rotation=Vec3(10.0,25.0,60.0), scale=Vec3(2.0,3.0,0.5))
        val c = SceneObject(id="c", primitive=Primitive.CUBE, parentId="p", position=Vec3(1.0,2.0,0.0))
        val g = SceneObject(id="g", primitive=Primitive.CUBE, parentId="c", position=Vec3(0.0,1.0,0.0))
        val scene=Scene(listOf(p,c,g))
        val initial=WorldTransforms.calculate(scene)
        for (axis in 0..2) {
            val moved=BatchTransform.moveWorld(scene,setOf("c"),axis,1.25)
            val after=WorldTransforms.calculate(moved)
            for (id in listOf("c","g")) for (i in 0..2) assertEquals(initial.getValue(id)[12+i] + if(i==axis) 1.25 else 0.0, after.getValue(id)[12+i],1e-8)
        }
        val moved=BatchTransform.moveWorld(scene,setOf("p","g"),0,2.0)
        assertEquals(initial.getValue("g")[12]+2.0, WorldTransforms.calculate(moved).getValue("g")[12],1e-8)
        assertEquals(g.position, moved.objects.last().position)
        val controller=SceneController(scene)
        controller.transformSelection(scene,moved)
        controller.undo(); assertEquals(scene,controller.getScene())
        controller.redo(); assertEquals(moved,controller.getScene())
        assertThrows(IllegalArgumentException::class.java) { controller.transformSelection(scene,moved) }
    }
    @Test fun rejectsHiddenOrSingularParentWithoutMutation() {
        val p=SceneObject(id="p",primitive=Primitive.CUBE,scale=Vec3(0.0,1.0,1.0))
        val c=SceneObject(id="c",primitive=Primitive.CUBE,parentId="p")
        val scene=Scene(listOf(p,c))
        assertThrows(IllegalArgumentException::class.java) { BatchTransform.moveWorld(scene,setOf("c"),0,1.0) }
        assertThrows(IllegalArgumentException::class.java) { BatchTransform.moveWorld(scene.copy(objects=listOf(p.copy(visible=false),c)),setOf("c"),0,1.0) }
        assertEquals(Vec3(),scene.objects.last().position)
    }
    @Test fun multiTransformAndUndo() {
        val c = SceneController()
        c.create(Primitive.CUBE); val first = c.state.selected!!
        c.create(Primitive.SPHERE); val second = c.state.selected!!
        c.setTransform(second, Vec3(2.0, 0.0, 0.0), Vec3(), Vec3(1.0, 1.0, 1.0))
        c.toggleSelection(first)
        val original = c.getScene()
        val moved = BatchTransform.apply(original, c.state.selection, 1, GizmoMode.MOVE, 2.0)
        c.transformSelection(original, moved)
        assertEquals(listOf(2.0, 2.0), c.getScene().objects.map { it.position.y })
        c.undo(); assertEquals(original, c.getScene())
        val rotated = BatchTransform.apply(original, c.state.selection, 2, GizmoMode.ROTATE, 90.0)
        assertEquals(1.0, rotated.objects[0].position.x, 1e-8)
        assertEquals(-1.0, rotated.objects[0].position.y, 1e-8)
        assertEquals(90.0, rotated.objects[0].rotation.z, 1e-8)
        val multiTurn = BatchTransform.apply(original, c.state.selection, 2, GizmoMode.ROTATE, 450.0)
        assertEquals(rotated.objects[0].position, multiTurn.objects[0].position)
        assertEquals(rotated.objects[0].rotation.z, multiTurn.objects[0].rotation.z, 1e-8)
        val scaled = BatchTransform.apply(original, c.state.selection, 0, GizmoMode.SCALE, kotlin.math.ln(2.0))
        assertEquals(-1.0, scaled.objects[0].position.x, 1e-8)
        assertEquals(2.0, scaled.objects[0].scale.x, 1e-8)
    }
    @Test fun duplicateGroupUngroupAndSave() {
        val c = SceneController(); c.create(Primitive.CUBE); val first = c.state.selected!!
        c.create(Primitive.SPHERE); c.toggleSelection(first); c.groupSelection()
        val grouped = c.getScene()
        assertEquals(1, grouped.objects.map { it.groupId }.toSet().size)
        assertEquals(grouped, SceneJson.decode(SceneJson.encode(grouped)))
        c.select(first); assertEquals(2, c.state.selection.size)
        c.duplicateSelection(); assertEquals(4, c.getScene().objects.size)
        val copiedGroups = c.getScene().objects.takeLast(2).map { it.groupId }.toSet()
        assertEquals(1, copiedGroups.size); assertNotEquals(grouped.objects.first().groupId, copiedGroups.first())
        c.undo(); assertEquals(grouped, c.getScene())
        c.ungroupSelection(); assertTrue(c.getScene().objects.all { it.groupId == null })
        c.undo(); assertEquals(grouped, c.getScene())
    }
}
