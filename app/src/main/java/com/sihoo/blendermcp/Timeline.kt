package com.sihoo.blendermcp

data class PoseKey(val ms:Int,val position:Vec3,val rotation:Vec3,val scale:Vec3){
    init {
        require(ms >= 0)
        require(listOf(position,rotation,scale).all{v->listOf(v.x,v.y,v.z).all{it.toFloat().isFinite()}})
        require(scale.x>0 && scale.y>0 && scale.z>0)
    }
}

fun SceneObject.atTime(ms:Int):SceneObject {
    if(keys.isEmpty())return this
    val index=keys.binarySearchBy(ms){it.ms}
    val right=if(index>=0)index else -index-1
    return sampleSegment(ms,right)
}

internal fun SceneObject.sampleSegment(ms:Int,right:Int):SceneObject {
    val a=keys[if(right<keys.size && keys[right].ms==ms)right else (right-1).coerceAtLeast(0)]
    val b=keys[right.coerceAtMost(keys.lastIndex)]
    val f=if(a.ms==b.ms)0.0 else (ms-a.ms).toDouble()/(b.ms-a.ms)
    fun mix(u:Vec3,v:Vec3)=Vec3(u.x+(v.x-u.x)*f,u.y+(v.y-u.y)*f,u.z+(v.z-u.z)*f)
    return copy(position=mix(a.position,b.position),rotation=mix(a.rotation,b.rotation),scale=mix(a.scale,b.scale))
}

fun frameMillis(ms:Int,hz:Int,step:Int):Int {
    require(hz in 1..1000)
    val frame=(ms.toLong()*hz+500)/1000+step
    return ((frame*1000+hz/2)/hz).coerceIn(0L,Int.MAX_VALUE.toLong()).toInt()
}

fun dragTime(start:Double,pixels:Float,unit:Double)=
    kotlin.math.round(start+pixels/unit).toInt().coerceAtLeast(0)

