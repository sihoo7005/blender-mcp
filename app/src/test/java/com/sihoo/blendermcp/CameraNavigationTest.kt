package com.sihoo.blendermcp

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class CameraNavigationTest {
    private fun near(a:D3,b:D3){assertEquals(a.x,b.x,1e-8);assertEquals(a.y,b.y,1e-8);assertEquals(a.z,b.z,1e-8)}
    @Test fun lookPreservesEye(){
        val p=ObservationPose(D3(10.0,20.0,30.0),.4,.3,12.0,.1,CameraNavigation.FAR)
        val next=CameraNavigation.look(p,80.0,35.0)
        near(p.eye(),next.eye());assertNotEquals(p.yaw,next.yaw,1e-8);assertNotEquals(p.pitch,next.pitch,1e-8)
    }
    @Test fun releasePreservesEyeAndHeading(){
        val p=ObservationPose(D3(20.0,1.0,5.0),1.0,.3,100.0,.1,CameraNavigation.FAR)
        val next=CameraNavigation.release(p)
        near(p.eye(),next.eye());assertEquals(p.yaw,next.yaw,0.0);assertEquals(p.pitch,next.pitch,0.0)
        assertEquals(4.0,next.distance,0.0)
    }
    @Test fun movementUsesHeadingAndNormalizedSpeed(){
        near(D3(0.0,0.0,-2.0),CameraNavigation.movement(0.0,0.0,1.0,0.0,40.0,.05))
        near(D3(-2.0,0.0,0.0),CameraNavigation.movement(PI/2,0.0,1.0,0.0,40.0,.05))
        val d=CameraNavigation.movement(0.0,1.0,1.0,1.0,40.0,1.0)
        assertEquals(2.0,sqrt(d.dot(d)),1e-8)
    }
    @Test fun focusIncludesChildrenAndLargeSelection(){
        val root=SceneObject(id="root",primitive=Primitive.CUBE,position=Vec3(100.0,0.0,0.0))
        val child=SceneObject(id="child",primitive=Primitive.CUBE,parentId="root",position=Vec3(10.0,0.0,0.0))
        val p=ObservationPose(D3(0.0,0.0,0.0),.65,.45,4.0,.1,CameraNavigation.FAR)
        val scene=Scene(listOf(root,child))
        val focus=ObservationFraming.pose(scene,ObservationSpec(),1.0,p,setOf("root"))
        near(D3(105.0,0.0,0.0),focus.target)
        assertTrue(focus.distance>10.0)
        val many=Scene((0 until 300).map{SceneObject(id="n$it",primitive=Primitive.CUBE,position=Vec3(it.toDouble(),0.0,0.0))})
        val all=ObservationFraming.pose(many,ObservationSpec(),1.0,p,many.objects.map{it.id}.toSet())
        near(D3(149.5,0.0,0.0),all.target)
    }
}
