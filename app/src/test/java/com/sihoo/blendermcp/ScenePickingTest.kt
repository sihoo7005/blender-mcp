package com.sihoo.blendermcp

import org.junit.Assert.*
import org.junit.Test

class ScenePickingTest {
    @Test fun nestedTransformsDrivePickingAndPreserveShear() {
        val parent = SceneObject(id="p", primitive=Primitive.CUBE, position=Vec3(3.0,0.0,0.0), rotation=Vec3(0.0,0.0,90.0), scale=Vec3(2.0,1.0,1.0))
        val child = SceneObject(id="c", primitive=Primitive.CUBE, parentId="p", position=Vec3(1.0,0.0,0.0), rotation=Vec3(0.0,0.0,45.0))
        val grand = SceneObject(id="g", primitive=Primitive.CUBE, parentId="c", position=Vec3(2.0,0.0,0.0), scale=Vec3(.2,.2,.2))
        val scene = Scene(listOf(parent, child, grand))
        val world = WorldTransforms.calculate(scene)
        val center = WorldTransforms.transform(world.getValue("g"), D3(0.0,0.0,0.0), 1.0)
        assertEquals(3.0-kotlin.math.sqrt(2.0), center.x, 1e-9)
        assertEquals(2.0+2*kotlin.math.sqrt(2.0), center.y, 1e-9)
        assertEquals("g", ScenePicking.pick(scene, Ray(D3(center.x,center.y,5.0), D3(0.0,0.0,-1.0))))
        val singular = scene.copy(objects=listOf(parent.copy(scale=Vec3(0.0,1.0,1.0)), child, grand))
        assertNull(ScenePicking.pick(singular, Ray(D3(3.0,3.0,5.0), D3(0.0,0.0,-1.0))))
    }
    @Test fun closestAndEmpty() {
        val a = SceneObject(id="near", primitive=Primitive.CUBE, position=Vec3(0.0,0.0,1.0))
        val b = SceneObject(id="far", primitive=Primitive.SPHERE)
        val ray = Ray(D3(0.0,0.0,4.0), D3(0.0,0.0,-1.0))
        assertEquals("near", ScenePicking.pick(Scene(listOf(b,a)), ray))
        assertNull(ScenePicking.pick(Scene(listOf(a,b)), Ray(D3(4.0,0.0,4.0), ray.direction)))
    }
    @Test fun transformedShapesAndClipping() {
        val cube = SceneObject(primitive=Primitive.CUBE, rotation=Vec3(0.0,0.0,90.0), scale=Vec3(4.0,1.0,1.0))
        assertNotNull(ScenePicking.hit(cube, Ray(D3(0.0,1.5,4.0), D3(0.0,0.0,-1.0))))
        assertNull(ScenePicking.hit(cube, Ray(D3(1.5,0.0,4.0), D3(0.0,0.0,-1.0))))
        val sphere = SceneObject(primitive=Primitive.SPHERE, position=Vec3(1.0,0.0,0.0), scale=Vec3(2.0,1.0,1.0))
        assertNotNull(ScenePicking.hit(sphere, Ray(D3(1.8,0.0,4.0), D3(0.0,0.0,-1.0))))
        assertNull(ScenePicking.hit(sphere, Ray(D3(1.8,0.0,4.0), D3(0.0,0.0,-1.0), max=2.0)))
        assertNull(ScenePicking.hit(cube.copy(scale=Vec3(0.0,1.0,1.0)), Ray(D3(0.0,0.0,4.0), D3(0.0,0.0,-1.0))))
    }
    @Test fun cameraCenterAndAspect() {
        val center = ScenePicking.cameraRay(400f,200f,800,400,0.0,0.0,4.0,D3(0.0,0.0,0.0))
        assertEquals(0.0, center.direction.x, 1e-9); assertEquals(-1.0, center.direction.z, 1e-9)
        val right = ScenePicking.cameraRay(800f,200f,800,400,0.0,0.0,4.0,D3(0.0,0.0,0.0))
        assertTrue(right.direction.x > 0); assertEquals(2 * kotlin.math.tan(Math.PI/8), right.direction.x / -right.direction.z, 1e-6)
        val angled = ScenePicking.cameraRay(200f,400f,400,800,1.0,.4,4.0,D3(1.0,2.0,3.0))
        assertEquals(1.0, angled.origin.x + angled.direction.x * 4.0, 1e-6)
        assertEquals(2.0, angled.origin.y + angled.direction.y * 4.0, 1e-6)
    }
}
