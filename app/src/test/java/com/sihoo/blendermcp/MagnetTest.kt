package com.sihoo.blendermcp

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.sqrt

class MagnetTest {
    @Test fun snapUsesParentWorldTransform() {
        val parent=SceneObject(id="p",primitive=Primitive.CUBE,position=Vec3(4.0,0.0,0.0),rotation=Vec3(0.0,0.0,90.0),scale=Vec3(2.0,1.0,1.0))
        val child=SceneObject(id="c",primitive=Primitive.CUBE,parentId="p",position=Vec3(1.0,0.0,0.0))
        val other=SceneObject(id="t",primitive=Primitive.CUBE,position=Vec3(5.06,2.0,0.0))
        val scene=Scene(listOf(parent,child,other))
        val session=MagnetSession(child,listOf(other),0,SnapSettings(true,"0.1"),scene.meshes,WorldTransforms.calculate(scene))
        assertEquals(4.06,session.move(0.0).position.x,1e-8)
        assertEquals(4.22,session.move(.22).position.x,1e-8)
    }
    private val cube = SceneObject(id="moving", primitive=Primitive.CUBE)
    private fun target(id: String, x: Double, y: Double=0.0, z: Double=0.0) =
        SceneObject(id=id, primitive=Primitive.CUBE, position=Vec3(x,y,z))
    private val on = SnapSettings(true, "0.1")
    @Test fun noTargetFarAndDisabledStayFree() {
        assertEquals(.137, MagnetSession(cube, emptyList(), 0, on).move(.137).position.x, 0.0)
        assertEquals(.137, MagnetSession(cube, listOf(target("far",1.2,5.0)), 0, on).move(.137).position.x, 0.0)
        assertEquals(.137, MagnetSession(cube, listOf(target("near",1.2)), 0, SnapSettings(false,"0.1")).move(.137).position.x, 0.0)
    }
    @Test fun faceContactAndHysteresis() {
        val session = MagnetSession(cube, listOf(target("a",1.06)), 0, on)
        val snapped = session.move(0.0)
        assertEquals(.06, snapped.position.x, 1e-12)
        assertEquals(3, snapped.match!!.kind)
        assertEquals(.06, session.move(.20).position.x, 1e-12)
        val released = session.move(.22)
        assertEquals(.22, released.position.x, 1e-12); assertNull(released.match)
        assertEquals(0.0, snapped.position.y, 0.0); assertEquals(0.0, snapped.position.z, 0.0)
    }
    @Test fun centerAndMatchingEdges() {
        val center = MagnetSession(cube, listOf(target("a",2.0)), 0, on).move(1.95)
        assertEquals(2.0, center.position.x, 1e-12); assertEquals(0, center.match!!.kind)
        val larger = target("b", 2.0).copy(scale=Vec3(2.0,1.0,1.0))
        val edge = MagnetSession(cube, listOf(larger), 0, on).move(1.48)
        assertEquals(1.5, edge.position.x, 1e-12); assertEquals(1, edge.match!!.kind)
    }
    @Test fun rotatedAndScaledBounds() {
        val rotated = cube.copy(rotation=Vec3(0.0,0.0,45.0))
        val box = WorldBounds.of(rotated)
        assertEquals(sqrt(2.0)/2, box.max[0], 1e-12)
        val ball = cube.copy(primitive=Primitive.SPHERE, scale=Vec3(2.0,1.0,1.0), rotation=Vec3(0.0,0.0,90.0))
        val sphereBounds = WorldBounds.of(ball)
        assertEquals(.5, sphereBounds.max[0], 1e-12); assertEquals(1.0, sphereBounds.max[1], 1e-12)
        val contact = MagnetSession(rotated, listOf(target("a",2.0)), 0, on).move(.80)
        assertEquals(1.5-sqrt(2.0)/2, contact.position.x, 1e-12)
    }
    @Test fun nearestAndStableTies() {
        val session = MagnetSession(cube, listOf(target("z",1.08),target("a",1.04)), 0, on)
        assertEquals("a", session.move(0.0).match!!.targetId)
        val tie = MagnetSession(cube, listOf(target("z",1.05),target("a",1.05)), 0, on)
        assertEquals("a", tie.move(0.0).match!!.targetId)
    }
    @Test fun guideUsesMatchedBoundary() {
        val other = target("guide", 1.06)
        val endpoints = MagnetGuide.endpoints(cube.copy(position=Vec3(.06,0.0,0.0)), other, 0, 3)
        assertEquals(.56, endpoints.first.x, 1e-12)
        assertEquals(endpoints.first.x, endpoints.second.x, 0.0)
        assertTrue(endpoints.first.y < endpoints.second.y)
    }
}
