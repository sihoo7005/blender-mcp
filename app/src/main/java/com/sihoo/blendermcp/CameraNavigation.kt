package com.sihoo.blendermcp

import kotlin.math.*

internal object CameraNavigation {
    const val FAR=10000.0
    const val MAX_DISTANCE=5000.0
    val speeds=listOf(2.0,10.0,40.0,160.0,640.0)
    fun offset(yaw:Double,pitch:Double)=D3(cos(pitch)*sin(yaw),sin(pitch),cos(pitch)*cos(yaw))
    fun look(pose:ObservationPose,dx:Double,dy:Double):ObservationPose {
        val yaw=wrapAngle(pose.yaw-dx*.008)
        val pitch=(pose.pitch+dy*.008).coerceIn(-1.5,1.5)
        return pose.copy(target=pose.eye()-offset(yaw,pitch)*pose.distance,yaw=yaw,pitch=pitch)
    }
    fun release(pose:ObservationPose):ObservationPose {
        val d=4.0
        return pose.copy(target=pose.eye()-offset(pose.yaw,pose.pitch)*d,distance=d)
    }
    fun movement(yaw:Double,right:Double,forward:Double,up:Double,speed:Double,seconds:Double):D3 {
        val magnitude=sqrt(right*right+forward*forward+up*up).coerceAtLeast(1.0)
        val step=speed*seconds.coerceIn(0.0,.05)/magnitude
        return D3(cos(yaw)*right-sin(yaw)*forward,up,-sin(yaw)*right-cos(yaw)*forward)*step
    }
}
