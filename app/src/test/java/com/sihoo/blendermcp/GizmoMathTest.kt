package com.sihoo.blendermcp

import org.junit.Assert.*
import org.junit.Test

class GizmoMathTest {
    @Test fun worldAxisProjectionAndDrag() {
        val p = D3(0.3, 0.2, 0.0); val target = D3(0.0,0.0,0.0)
        val axes = GizmoMath.axes(p, 800, 600, .7, .4, 4.0, target, 10.0)
        val x = axes.first { it.axis == 0 }
        assertEquals(x.units, x.drag(x.dx, x.dy), 1e-8)
        val newAxes = GizmoMath.axes(p + D3(1.0,0.0,0.0)*(x.units*2), 800, 600, .7, .4, 4.0, target, 10.0)
        val moved = newAxes.first()
        assertEquals(x.units*2, x.drag(moved.x-x.x, moved.y-x.y), 1e-7)
        assertTrue(kotlin.math.abs(x.drag(1e9,1e9)) <= x.units*8)
    }
    @Test fun shortenedMoveAxisUsesMatchingProjectedHitLine() {
        val p = D3(0.0, 0.0, 0.0); val target = D3(0.0,0.0,0.0)
        val full = GizmoMath.axes(p,800,600,.7,.4,4.0,target,10.0).first { it.axis == 0 }
        val short = GizmoMath.axes(p,800,600,.7,.4,4.0,target,10.0,.82).first { it.axis == 0 }
        assertEquals(.82, short.units/full.units, 1e-12)
        val projectedRatio = kotlin.math.hypot(short.dx,short.dy)/kotlin.math.hypot(full.dx,full.dy)
        assertTrue(projectedRatio in .80.. .85)
        assertNotNull(short.hit(short.x+short.dx, short.y+short.dy, 4.0))
    }
    @Test fun previewDoesNotChangeHistoryAndCommitIsOneUndo() {
        val controller = SceneController(); controller.create(Primitive.CUBE)
        val obj = controller.getScene().objects.single()
        val axis = GizmoMath.axes(D3(0.0,0.0,0.0), 800,600,.7,.4,4.0,D3(0.0,0.0,0.0),10.0).first { it.axis == 0 }
        val preview1 = obj.position.copy(x = axis.drag(axis.dx*.5, axis.dy*.5))
        val preview2 = obj.position.copy(x = axis.drag(axis.dx, axis.dy))
        assertNotEquals(preview1, preview2)
        assertEquals(obj.position, controller.getScene().objects.single().position)
        controller.setTransform(obj.id, preview2, obj.rotation, obj.scale)
        controller.undo(); assertEquals(obj.position, controller.getScene().objects.single().position)
        controller.undo(); assertTrue(controller.getScene().objects.isEmpty())
    }
    @Test fun alignedAxisAndBehindCameraAreNotDraggable() {
        val target = D3(0.0,0.0,0.0)
        val axes = GizmoMath.axes(target, 600, 600, 0.0, 0.0, 4.0, target, 20.0)
        assertEquals(setOf(0,1), axes.map { it.axis }.toSet())
        assertTrue(GizmoMath.axes(D3(0.0,0.0,5.0), 600, 600, 0.0,0.0,4.0,target,20.0).isEmpty())
        val axis = axes.first { it.axis == 0 }
        assertNull(axis.hit(axis.x,axis.y,20.0))
        assertNotNull(axis.hit(axis.x+axis.dx,axis.y+axis.dy,20.0))
    }
}
