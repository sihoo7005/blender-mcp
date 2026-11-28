package com.sihoo.blendermcp

import org.junit.Assert.*
import org.junit.Test

class SceneEditorTest {
    @Test fun addUpdateRemove() {
        val initial = SceneEditor.add(Scene(), Primitive.CUBE)
        val cube = initial.objects.single()
        val changed = SceneEditor.update(initial, cube.copy(position = Vec3(1.0, 2.0, 3.0)))
        assertEquals(Vec3(), initial.objects.single().position)
        assertEquals(Vec3(1.0, 2.0, 3.0), changed.objects.single().position)
        assertTrue(SceneEditor.remove(changed, cube.id).objects.isEmpty())
    }
    @Test(expected = IllegalArgumentException::class) fun rejectNonFiniteTransform() {
        val scene = SceneEditor.add(Scene(), Primitive.SPHERE)
        SceneEditor.update(scene, scene.objects.single().copy(scale = Vec3(Double.NaN, 1.0, 1.0)))
    }
    @Test(expected = IllegalArgumentException::class) fun rejectUnknownObject() {
        SceneEditor.update(Scene(), SceneObject(primitive = Primitive.CUBE))
    }
    @Test(expected = IllegalArgumentException::class) fun rejectRendererOverflow() {
        val scene = SceneEditor.add(Scene(), Primitive.CUBE)
        SceneEditor.update(scene, scene.objects.single().copy(position = Vec3(1e100, 0.0, 0.0)))
    }
}
