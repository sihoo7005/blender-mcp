package com.sihoo.blendermcp

// A translation segment in world SI units. Each change starts a new segment.
// With constant forces the closed form is exact even when seeking backwards.
internal data class Flight(
    val start:Double, val origin:Vec3, val velocity:Vec3,
    val force:Vec3, val mass:Double, val gravity:Double
){
    init {
        require(mass.isFinite() && mass>=1e-9 && gravity.isFinite() && kotlin.math.abs(gravity)<=1e6)
        require(listOf(force.x,force.y,force.z).all{it.isFinite() && kotlin.math.abs(it)<=1e6})
    }
    val acceleration=Vec3(force.x/mass,gravity+force.y/mass,force.z/mass)
    private fun Vec3.addScaled(v:Vec3,k:Double)=Vec3(x+v.x*k,y+v.y*k,z+v.z*k)
    fun positionAt(sec:Double):Vec3{
        val dt=sec-start
        return origin.addScaled(velocity,dt).addScaled(acceleration,0.5*dt*dt)
    }
    fun velocityAt(sec:Double)=velocity.addScaled(acceleration,sec-start)
}

internal class Trajectory private constructor(private val segments:List<Flight>){
    constructor():this(emptyList())
    fun at(sec:Double):Flight?{
        val i=segments.binarySearchBy(sec){it.start}
        return segments.getOrNull(if(i<0)-i-2 else i)
    }
    fun change(sec:Double,origin:Vec3,mass:Double,g:Float,force:Vec3?=null,velocity:Vec3?=null):Trajectory{
        require(sec.isFinite() && sec>=0)
        if(velocity!=null)require(listOf(velocity.x,velocity.y,velocity.z).all{it.isFinite() && kotlin.math.abs(it)<=1e6})
        val old=at(sec)
        val next=Flight(sec,old?.positionAt(sec) ?: origin,velocity ?: old?.velocityAt(sec) ?: Vec3(),
            force ?: old?.force ?: Vec3(),mass,g.toDouble())
        return Trajectory(segments.takeWhile{it.start<sec}+next)
    }
    fun reconfigure(sec:Double,kg:Double?=null,g:Float?=null):Trajectory{
        val old=at(sec) ?: segments.first()
        return change(maxOf(sec,old.start),old.origin,kg ?: old.mass,g ?: old.gravity.toFloat())
    }
}

