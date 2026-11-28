package com.sihoo.blendermcp

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot

class RotationGizmoTest {
    @Test fun projectsThreeRingsAndHitWorksAcrossOrientation() {
        for ((w,h,yaw,pitch) in listOf(listOf(1200.0,800.0,.3,.4),listOf(800.0,1200.0,1.2,-.5),listOf(800.0,800.0,0.0,0.0))) {
            val rings=RotationGizmo.rings(D3(0.0,0.0,0.0),w.toInt(),h.toInt(),yaw,pitch,8.0,D3(0.0,0.0,0.0))
            assertEquals(3,rings.size)
            for (ring in rings) {
                assertEquals(64,ring.points.size)
                val p=ring.points[8]; val hit=ring.hit(p.x,p.y,5.0)
                assertNotNull(hit); assertTrue(hit!!.distance < 1e-6)
            }
        }
        assertTrue(RotationGizmo.rings(D3(0.0,0.0,0.0),0,0,0.0,0.0,8.0,D3(0.0,0.0,0.0)).isEmpty())
    }
    @Test fun wrappingIsContinuousAcrossFullTurn() {
        assertTrue(abs(wrapAngle(.01-(2*PI-.01))-.02)<1e-9)
        assertTrue(abs(wrapAngle((2*PI-.01)-.01)+.02)<1e-9)
    }
    @Test fun ringUsesTwentyPercentLargerProjectionAndTracksOutsideTouchRadius() {
        val ring = RotationGizmo.rings(D3(0.0,0.0,0.0),800,600,0.0,0.0,8.0,D3(0.0,0.0,0.0)).single { it.axis == 2 }
        val projectedRadius = 600.0 * RotationGizmo.RADIUS_FACTOR / 2.0
        assertEquals(0.36, RotationGizmo.RADIUS_FACTOR, 0.0)
        assertEquals(projectedRadius, hypot(ring.points[0].x-400.0, ring.points[0].y-300.0), 1e-6)
        val far = ring.nearest(400.0+projectedRadius*1.7, 300.0)
        assertNotNull(far)
        assertTrue(far!!.distance > 24.0)
        assertNotNull(ring.hit(ring.points[0].x, ring.points[0].y, 24.0))
    }
}
