package com.sihoo.blendermcp

import kotlin.math.*

internal data class GizmoAxis(val axis: Int, val x: Double, val y: Double, val dx: Double, val dy: Double,
                              val units: Double, val depth: Double, val axisDepth: Double) {
    fun hit(px: Double, py: Double, tolerance: Double): Double? {
        val len2 = dx*dx + dy*dy
        if (len2 < tolerance*tolerance) return null
        val along = ((px-x)*dx + (py-y)*dy) / len2
        if (along < .25 || along > 1.35) return null
        val clamped = along.coerceIn(.25, 1.0)
        val distance = hypot(px - (x+clamped*dx), py - (y+clamped*dy))
        return distance.takeIf { it <= tolerance }
    }
    fun drag(dxPixels: Double, dyPixels: Double): Double {
        val len2 = dx*dx + dy*dy
        if (len2 < 1e-8) return 0.0
        val q = (dxPixels*dx + dyPixels*dy)/len2
        val denominator = depth + units*axisDepth*(1.0-q)
        if (denominator <= depth*.05) return 0.0
        val result = (q*units*depth/denominator).coerceIn(-8*units, 8*units)
        return if (depth + result*axisDepth > .1 && result.isFinite()) result else 0.0
    }
}

internal object GizmoMath {
    fun axes(point: D3, width: Int, height: Int, yaw: Double, pitch: Double, distance: Double, target: D3, minPixels: Double, lengthScale: Double = 1.0): List<GizmoAxis> {
        if (width <= 0 || height <= 0) return emptyList()
        val offset = D3(cos(pitch)*sin(yaw), sin(pitch), cos(pitch)*cos(yaw))
        val forward = offset * -1.0
        val right = D3(cos(yaw), 0.0, -sin(yaw))
        val up = D3(-sin(pitch)*sin(yaw), cos(pitch), -sin(pitch)*cos(yaw))
        val relative = point - (target + offset*distance)
        val depth = relative.dot(forward)
        if (depth <= .1 || depth >= CameraNavigation.FAR) return emptyList()
        val focal = height / (2.0*tan(PI/8))
        fun project(v: D3): Pair<Double, Double>? {
            val z = v.dot(forward)
            if (z <= .1 || z >= CameraNavigation.FAR) return null
            return (width/2.0 + focal*v.dot(right)/z) to (height/2.0 - focal*v.dot(up)/z)
        }
        val origin = project(relative) ?: return emptyList()
        val units = depth*tan(PI/8)*.30*lengthScale
        return listOf(D3(1.0,0.0,0.0),D3(0.0,1.0,0.0),D3(0.0,0.0,1.0)).mapIndexedNotNull { axis, vector ->
            val end = project(relative + vector*units) ?: return@mapIndexedNotNull null
            val dx = end.first-origin.first; val dy = end.second-origin.second
            if (hypot(dx,dy) < minPixels) null else GizmoAxis(axis, origin.first, origin.second, dx, dy, units, depth, vector.dot(forward))
        }
    }
}

internal data class RingPoint(val x: Double, val y: Double, val depth: Double)
internal data class RingHit(val angle: Double, val distance: Double)
internal data class RotationRing(val axis: Int, val points: List<RingPoint>, val centerDepth: Double) {
    fun nearest(x: Double, y: Double, previous: Double? = null): RingHit? {
        val count = points.size
        var best: RingHit? = null
        var bestDelta = Double.POSITIVE_INFINITY
        for (i in 0 until count) {
            val a=points[i]; val b=points[(i+1)%count]; val dx=b.x-a.x; val dy=b.y-a.y
            val length=dx*dx+dy*dy
            if (length < 1e-8) continue
            val t=(((x-a.x)*dx+(y-a.y)*dy)/length).coerceIn(0.0,1.0)
            val distance=hypot(x-a.x-t*dx,y-a.y-t*dy)
            val angle=(i+t)*2.0*PI/count
            val delta=if (previous == null) 0.0 else abs(wrapAngle(angle-previous))
            val old=best
            if (old == null || distance < old.distance - 1.0 || (abs(distance-old.distance) <= 1.0 && delta < bestDelta)) {
                best=RingHit(angle,distance); bestDelta=delta
            }
        }
        return best
    }
    fun hit(x: Double, y: Double, tolerance: Double, previous: Double? = null): RingHit? =
        nearest(x, y, previous)?.takeIf { it.distance <= tolerance }
}
internal fun wrapAngle(angle: Double): Double = atan2(sin(angle),cos(angle))

internal object RotationGizmo {
    const val RADIUS_FACTOR = .36
    fun rings(point: D3, width: Int, height: Int, yaw: Double, pitch: Double, distance: Double, target: D3): List<RotationRing> {
        if (width <= 0 || height <= 0) return emptyList()
        val offset=D3(cos(pitch)*sin(yaw),sin(pitch),cos(pitch)*cos(yaw))
        val forward=offset * -1.0; val right=D3(cos(yaw),0.0,-sin(yaw))
        val up=D3(-sin(pitch)*sin(yaw),cos(pitch),-sin(pitch)*cos(yaw))
        val relative=point-(target+offset*distance); val depth=relative.dot(forward)
        if (depth <= .2 || depth >= CameraNavigation.FAR) return emptyList()
        val radius=depth*tan(PI/8)*RADIUS_FACTOR; val focal=height/(2.0*tan(PI/8))
        val bases=listOf(D3(0.0,1.0,0.0) to D3(0.0,0.0,1.0), D3(0.0,0.0,1.0) to D3(1.0,0.0,0.0), D3(1.0,0.0,0.0) to D3(0.0,1.0,0.0))
        return bases.mapIndexedNotNull { axis,(u,v) ->
            val points=(0 until 64).mapNotNull { i ->
                val angle=2*PI*i/64; val p=relative+u*(radius*cos(angle))+v*(radius*sin(angle)); val z=p.dot(forward)
                if (z <= .1 || z >= CameraNavigation.FAR) null else RingPoint(width/2.0+focal*p.dot(right)/z,height/2.0-focal*p.dot(up)/z,z)
            }
            if(points.size == 64) RotationRing(axis,points,depth) else null
        }
    }
}
