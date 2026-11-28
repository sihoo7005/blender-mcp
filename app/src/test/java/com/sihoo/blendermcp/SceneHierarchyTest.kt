package com.sihoo.blendermcp

import org.junit.Assert.*
import org.junit.Test

class SceneHierarchyTest {
    private fun obj(id: String, parent: String? = null) = SceneObject(id = id, primitive = Primitive.CUBE, parentId = parent)

    @Test fun visibilityPropagationTreeUndoAndPersistence() {
        val scene = Scene(listOf(obj("g", "c"), obj("p"), obj("c", "p"), obj("other")))
        assertEquals(listOf("p", "c", "g", "other"), SceneHierarchy.rows(scene, emptySet()).map { it.obj.id })
        assertEquals(listOf(0, 1, 2, 0), SceneHierarchy.rows(scene, emptySet()).map { it.depth })
        assertEquals(listOf("p", "other"), SceneHierarchy.rows(scene, setOf("p")).map { it.obj.id })
        val controller = SceneController(scene)
        controller.setVisibility("g", false)
        controller.setVisibility("p", false)
        val hidden = controller.getScene()
        assertEquals(setOf("other"), SceneHierarchy.visibleIds(hidden))
        val rows = SceneHierarchy.rows(hidden, emptySet()).associateBy { it.obj.id }
        assertFalse(rows.getValue("p").obj.visible)
        assertTrue(rows.getValue("c").obj.visible); assertFalse(rows.getValue("c").visible)
        controller.setVisibility("p", true)
        assertEquals(setOf("p", "c", "other"), SceneHierarchy.visibleIds(controller.getScene()))
        controller.undo(); assertEquals(hidden, controller.getScene())
        controller.redo(); assertEquals(setOf("p", "c", "other"), SceneHierarchy.visibleIds(controller.getScene()))
        val bytes = java.io.ByteArrayOutputStream().use { SceneBinary.write(hidden, it); it.toByteArray() }
        assertEquals(hidden, SceneBinary.read(java.io.ByteArrayInputStream(bytes), bytes.size.toLong()))
        val legacy = """{"version":1,"objects":[{"id":"x","primitive":"CUBE","position":[0,0,0],"rotation":[0,0,0],"scale":[1,1,1]}]}"""
        assertEquals(setOf("x"), SceneHierarchy.visibleIds(SceneJson.decode(legacy)))
    }

    @Test fun hiddenHierarchyCannotBePicked() {
        val p = obj("p").copy(visible = false, position = Vec3(10.0,0.0,0.0))
        val c = obj("c", "p").copy(position = Vec3(-10.0,0.0,0.0))
        val ray = Ray(D3(0.0,0.0,4.0), D3(0.0,0.0,-1.0))
        assertNull(ScenePicking.pick(Scene(listOf(p,c)), ray))
        assertEquals("c", ScenePicking.pick(Scene(listOf(p.copy(visible=true),c)), ray))
        assertNull(ScenePicking.pick(Scene(listOf(p.copy(visible=true),c.copy(visible=false))), ray))
    }

    @Test fun acceptsRootAndNestedParentChain() {
        SceneEditor.validateHierarchy(Scene(listOf(obj("a"), obj("b", "a"), obj("c", "b"))))
    }

    @Test fun rejectsMissingParentAndCycle() {
        assertThrows(IllegalArgumentException::class.java) { SceneEditor.validateHierarchy(Scene(listOf(obj("a", "missing")))) }
        assertThrows(IllegalArgumentException::class.java) { SceneEditor.validateHierarchy(Scene(listOf(obj("a", "b"), obj("b", "a")))) }
    }

    @Test fun enforcesDepthLimit() {
        val objects = (0..64).map { i -> obj("n$i", if (i == 0) null else "n${i-1}") }
        assertThrows(IllegalArgumentException::class.java) { SceneEditor.validateHierarchy(Scene(objects), maxDepth = 32) }
    }

    @Test fun reparentAndDetachPreserveNestedWorldAndUndo() {
        val parent = obj("p").copy(position=Vec3(3.0,2.0,-1.0), rotation=Vec3(20.0,30.0,40.0), scale=Vec3(2.0,2.0,2.0))
        val child = obj("c").copy(position=Vec3(1.0,2.0,3.0), rotation=Vec3(10.0,25.0,15.0), scale=Vec3(2.0,3.0,4.0))
        val grand = obj("g", "c").copy(position=Vec3(0.0,1.0,0.0))
        val scene = Scene(listOf(parent, child, grand))
        val controller = SceneController(scene)
        val before = WorldTransforms.calculate(scene)
        controller.reparent("c", "p")
        fun checkWorld() { val after=WorldTransforms.calculate(controller.getScene()); for (id in listOf("c","g")) assertArrayEquals(before.getValue(id), after.getValue(id), 1e-8) }
        checkWorld()
        val attached=controller.getScene()
        controller.reparent("c", "p")
        assertSame(attached, controller.getScene())
        controller.undo(); assertEquals(scene, controller.getScene())
        controller.redo(); checkWorld()
        controller.reparent("c", null); checkWorld()
        controller.undo(); assertEquals(attached, controller.getScene())
        val bytes=java.io.ByteArrayOutputStream().use { SceneBinary.write(attached,it); it.toByteArray() }
        assertEquals(attached, SceneBinary.read(java.io.ByteArrayInputStream(bytes),bytes.size.toLong()))
    }

    @Test fun reparentRejectsShearSingularAndInvalidHierarchyAtomically() {
        val p=obj("p").copy(scale=Vec3(2.0,1.0,1.0))
        val child=obj("c").copy(rotation=Vec3(0.0,0.0,45.0))
        val grand=obj("g", "c")
        val zero=obj("zero").copy(scale=Vec3(0.0,1.0,1.0))
        val scene=Scene(listOf(p,child,grand,zero))
        val controller=SceneController(scene)
        for (parent in listOf("p","zero","missing","g","c")) {
            val e=assertThrows(IllegalArgumentException::class.java) { controller.reparent("c",parent) }
            assertFalse(e.message.isNullOrBlank())
            assertSame(scene,controller.getScene()); assertFalse(controller.canUndo); assertFalse(controller.canRedo)
        }
    }

    @Test fun deletionRejectsOrphansWithoutChangingStateOrHistory() {
        val scene = Scene(listOf(obj("p"), obj("c", "p"), obj("root")))
        val controller = SceneController(scene)
        controller.select("p")
        val before = controller.state
        assertThrows(IllegalArgumentException::class.java) { SceneEditor.remove(scene, "p") }
        assertThrows(IllegalArgumentException::class.java) { controller.delete("p") }
        assertThrows(IllegalArgumentException::class.java) { controller.deleteSelection() }
        assertEquals(before, controller.state)
        assertFalse(controller.canUndo)
        assertFalse(controller.canRedo)
        assertEquals(listOf("p", "c"), SceneEditor.remove(scene, "root").objects.map { it.id })
        controller.restore(SceneController.State(scene, "p", setOf("p", "c")), emptyList(), emptyList())
        controller.deleteSelection()
        assertEquals(listOf("root"), controller.getScene().objects.map { it.id })
        controller.undo()
        assertEquals(scene, controller.getScene())
    }

    @Test fun scriptDeleteRejectsOrphanAtomicallyAndAllowsWholeBranch() {
        val scene = Scene(listOf(obj("p"), obj("c", "p")))
        val controller = SceneController(scene)
        assertThrows(IllegalArgumentException::class.java) { controller.applyScriptChanges(scene, listOf(ScriptChange.Delete("p"))) }
        assertSame(scene, controller.getScene())
        assertFalse(controller.canUndo)
        controller.applyScriptChanges(scene, listOf(ScriptChange.Delete("p"), ScriptChange.Delete("c")))
        assertTrue(controller.getScene().objects.isEmpty())
        controller.undo()
        assertEquals(scene, controller.getScene())
    }
}
