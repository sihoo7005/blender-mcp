package com.sihoo.blendermcp

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

internal data class BodyState(
    val position:Vec3, val velocity:Vec3, val rotation:Vec3,
    val angularVelocity:Vec3, val scale:Vec3, val massKg:Double,
    val flight:Flight?=null
)
internal data class Conditions(val hz:Int,val gravity:Float,val masses:Map<String,Double>,
    val tracks:Map<String,Trajectory> = emptyMap())
internal data class Snapshot(val seconds:Double,val conditions:Conditions,val bodies:Map<String,BodyState>){
    val ms get()=(seconds*1000).roundToInt()
    fun scene(source:Scene)=source.copy(objects=source.objects.map{obj->
        val b=bodies.getValue(obj.id)
        if(obj.keys.isEmpty() && b.flight==null)obj else obj.copy(position=b.position,rotation=b.rotation,scale=b.scale)
    })
}

// Local coordinates. Rotations are Euler angles in degrees; rates are radians per second.
private fun SceneObject.stateAt(seconds:Double,mass:Double):BodyState{
    val ms=seconds*1000
    val index=keys.binarySearch{it.ms.toDouble().compareTo(ms)}
    val right=if(index>=0)index+1 else -index-1
    val a=keys.getOrNull(right-1)
    val b=keys.getOrNull(right)
    if(a==null || b==null){
        val k=a ?: b
        return BodyState(k?.position ?: position,Vec3(),k?.rotation ?: rotation,Vec3(),k?.scale ?: scale,mass)
    }
    val span=(b.ms-a.ms).toDouble()
    val f=(ms-a.ms)/span
    fun mix(u:Vec3,v:Vec3)=Vec3(u.x+(v.x-u.x)*f,u.y+(v.y-u.y)*f,u.z+(v.z-u.z)*f)
    fun derivative(u:Vec3,v:Vec3,k:Double)=Vec3((v.x-u.x)*k,(v.y-u.y)*k,(v.z-u.z)*k)
    return BodyState(mix(a.position,b.position),derivative(a.position,b.position,1000/span),
        mix(a.rotation,b.rotation),derivative(a.rotation,b.rotation,Math.PI/180*1000/span),
        mix(a.scale,b.scale),mass)
}

internal class Experiment(private val budget:Int=65536){
    private var source:Scene?=null
    private var conditions=Conditions(120,-9.81f,emptyMap())
    private val cache=java.util.TreeMap<Double,Snapshot>()
    private val marks=linkedMapOf<Int,Snapshot>()
    val savedTimes get()=marks.keys.sorted()
    val count get()=cache.size
    @Synchronized fun configure(scene:Scene,rate:Int,g:Float,at:Int,sec:Double=at/1000.0){
        require(rate in 1..1000 && g.isFinite())
        if(source!==scene){
            clear()
            val ids=scene.objects.map{it.id}.toSet()
            val old=source?.objects?.associateBy{it.id}
            val keep=scene.objects.filter{obj->
                obj.keys.isEmpty() && obj.parentId==null && old?.get(obj.id)?.position==obj.position
            }.map{it.id}.toSet()
            conditions=Conditions(rate,g,conditions.masses.filterKeys{it in ids},conditions.tracks.filterKeys{it in keep})
            source=scene
        }else if(rate!=conditions.hz || g!=conditions.gravity){
            cache.tailMap(sec,true).clear()
            val tracks=if(g==conditions.gravity)conditions.tracks else
                conditions.tracks.mapValues{it.value.reconfigure(sec,g=g)}
            conditions=conditions.copy(hz=rate,gravity=g,tracks=tracks)
        }
    }
    private fun invalidate(at:Int){cache.tailMap(at/1000.0,true).clear()}
    @Synchronized fun setMass(id:String,kg:Double,at:Int,sec:Double=at/1000.0){
        require(kg.isFinite() && kg>=1e-9 && source!!.objects.any{it.id==id})
        cache.tailMap(sec,true).clear()
        val old=conditions.tracks
        val next=old[id]?.reconfigure(sec,kg=kg)
        conditions=conditions.copy(masses=conditions.masses+(id to kg),
            tracks=if(next==null)old else old+(id to next))
    }
    @Synchronized fun physics(id:String,enabled:Boolean,sec:Double,force:Vec3?=null,velocity:Vec3?=null){
        val obj=requireNotNull(source?.objects?.find{it.id==id})
        require(!enabled || (obj.parentId==null && obj.keys.isEmpty())){"physics_requires_unkeyed_root"}
        val old=conditions.tracks
        val tracks=if(!enabled)old-id else {
            val trajectory=(old[id] ?: Trajectory()).change(sec,obj.position,
                conditions.masses[id] ?: 1.0,conditions.gravity,force,velocity)
            old+(id to trajectory)
        }
        cache.tailMap(sec,true).clear()
        conditions=conditions.copy(tracks=tracks)
    }
    @Synchronized fun clear(){cache.clear();marks.clear()}
    @Synchronized fun mark(ms:Int){
        val snap=state(ms/1000.0,true)
        saveSnapshot(snap)
    }
    @Synchronized fun saveSnapshot(snap:Snapshot){
        val ms=snap.ms
        require(snap.conditions==conditions)
        val limit=minOf(32,65536/maxOf(1,snap.bodies.size))
        require(limit>0){"장면이 시점 저장 한도를 초과했습니다"}
        if(marks.size>=limit && ms !in marks)marks.remove(marks.keys.first())
        marks[ms]=snap
    }
    @Synchronized fun restore(ms:Int):Snapshot{
        val snap=requireNotNull(marks[ms]){"저장된 시점이 없습니다"}
        conditions=snap.conditions
        invalidate(ms)
        remember(snap)
        return snap
    }
    private fun remember(snap:Snapshot){
        val limit=minOf(120,budget/(snap.bodies.size+16))
        if(limit==0)return
        cache[snap.seconds]=snap
        while(cache.size>limit)cache.pollFirstEntry()
    }
    private fun calculate(sec:Double):Snapshot{
        val bodies=requireNotNull(source).objects.associate{obj->
            val motion=conditions.tracks[obj.id]?.at(sec)
            val body=if(motion==null)obj.stateAt(sec,conditions.masses[obj.id] ?: 1.0)
                else BodyState(motion.positionAt(sec),motion.velocityAt(sec),obj.rotation,Vec3(),obj.scale,motion.mass,motion)
            obj.id to body
        }
        return Snapshot(sec,conditions,bodies)
    }
    @Synchronized fun state(sec:Double,force:Boolean=false):Snapshot{
        require(sec.isFinite() && sec>=0)
        cache[sec]?.takeIf{it.conditions==conditions}?.let{return it}
        val boundary=kotlin.math.floor(sec)
        if(boundary!=sec && !cache.containsKey(boundary))remember(calculate(boundary))
        val snap=calculate(sec)
        if(force || boundary==sec)remember(snap)
        return snap
    }
    fun sample(ms:Int,force:Boolean=false)=state(ms/1000.0,force).scene(requireNotNull(source))
}

internal class StepClock(val hz:Int,startMs:Int){
    init{require(hz in 1..1000 && startMs>=0)}
    private var ticks=0L
    private var remainder=0L
    private var start=startMs/1000.0
    fun resumeAt(sec:Double){require(sec>=0 && sec.isFinite());start=sec}
    val seconds get()=start+ticks.toDouble()/hz
    val ms get()=(seconds*1000).roundToInt()
    fun advance(elapsed:Long,speed:Double,step:(Long)->Unit){
        require(elapsed>=0 && speed in 0.1..10.0)
        remainder+=elapsed*(speed*10).roundToInt()*hz
        while(remainder>=10000 && ms<Int.MAX_VALUE){
            remainder-=10000
            step(++ticks)
        }
    }
}

internal class SimulationRunner(private val experiment:Experiment){
    private val executor=Executors.newSingleThreadScheduledExecutor()
    private val latest=AtomicReference<Snapshot?>()
    private var job:java.util.concurrent.Future<*>?=null
    private val guard=Any()
    private var epoch=0L
    @Volatile var speed=1.0
    @Volatile var failed=false
    fun take():Snapshot?=latest.getAndSet(null)
    fun stop():Snapshot?=synchronized(guard){
        epoch++;job?.cancel(false);job=null;latest.getAndSet(null)
    }
    fun start(seconds:Double,hz:Int,rate:Double){
        stop()
        failed=false;speed=rate
        val token=epoch
        val clock=StepClock(hz,0).apply{resumeAt(seconds)}
        var last=System.nanoTime()/1000000
        job=executor.scheduleWithFixedDelay({
            try {
                val now=System.nanoTime()/1000000
                val elapsed=(now-last).coerceIn(0L,250L)
                last+=elapsed
                // Keyframes are sampled analytically. Intermediate ticks do not feed the next one.
                var advanced=false
                clock.advance(elapsed,speed){advanced=true}
                if(advanced){
                    synchronized(guard){
                        if(epoch==token){
                            latest.set(experiment.state(clock.seconds))
                            if(clock.ms==Int.MAX_VALUE)job?.cancel(false)
                        }
                    }
                }
            }catch(e:Exception){
                synchronized(guard){if(epoch==token)failed=true}
                throw e
            }
        },0,2,TimeUnit.MILLISECONDS)
    }
    fun close(){stop();executor.shutdownNow()}
}
