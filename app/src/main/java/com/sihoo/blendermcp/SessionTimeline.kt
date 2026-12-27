package com.sihoo.blendermcp

// Owned by the editor session. Only the drawing callback belongs to an Activity.
internal class SessionTimeline(
    private val controller:SceneController,
    private val defaults:()->Pair<Int,Float>,
    private val writeDefaults:(Int,Float)->Unit,
    private val persist:()->Unit
) {
    val experiment=Experiment()
    val runner=SimulationRunner(experiment)
    val rates=doubleArrayOf(0.1,0.5,1.0,2.0,5.0,10.0)
    var rateIndex=2
        set(value){field=value;runner.speed=rates[value]}
    var running=false
        private set
    var preview=false
    var timeMs=0
    var shown:Snapshot?=null
    var changed:(()->Unit)?=null

    init { configure() }

    private val currentSeconds get()=shown?.takeIf{preview && it.ms==timeMs}?.seconds ?: timeMs/1000.0
    fun setMass(id:String,kg:Double){
        experiment.setMass(id,kg,timeMs,currentSeconds)
    }
    fun configure(){
        val (hz,g)=defaults()
        val sec=currentSeconds
        experiment.configure(controller.getScene(),hz,g,timeMs,sec)
        shown=if(preview)experiment.state(sec) else null
    }
    fun show(state:Snapshot){
        shown=state
        timeMs=state.ms
        preview=true
    }
    private fun seek(ms:Int)=show(experiment.state(ms/1000.0))
    fun sync(){
        if(!running)return
        runner.take()?.let(::show)
        if(runner.failed || timeMs==Int.MAX_VALUE)pause()
    }
    fun play(){
        if(running || timeMs==Int.MAX_VALUE)return
        val start=if(preview)shown?.seconds else null
        runner.start(start ?: timeMs/1000.0,defaults().first,rates[rateIndex])
        running=true
    }
    fun pause(){
        if(!running)return
        running=false
        runner.stop()?.let(::show)
    }
    fun close(){
        changed=null
        running=false
        runner.close()
    }
    fun savePoint(){
        pause()
        val snap=if(preview)shown else null
        if(snap!=null)experiment.saveSnapshot(snap) else experiment.mark(timeMs)
    }
    fun restorePoint(ms:Int){
        require(ms in experiment.savedTimes)
        pause()
        val state=experiment.restore(ms)
        writeDefaults(state.conditions.hz,state.conditions.gravity)
        show(state)
    }
    fun physics(id:String,enabled:Boolean,force:Vec3?=null,velocity:Vec3?=null){
        pause()
        val sec=currentSeconds
        experiment.physics(id,enabled,sec,force,velocity)
        show(experiment.state(sec))
    }
    fun command(edit:Boolean,p:org.json.JSONObject):org.json.JSONObject {
        sync()
        val op=if(edit)p.getString("op") else "status"
        val id=if(p.has("object_id"))p.getString("object_id") else null
        val obj=id?.let{target->requireNotNull(controller.getScene().objects.find{it.id==target}){"object_not_found"}}
        val at=if(p.has("ms"))p.getLong("ms").also{require(it in 0L..Int.MAX_VALUE.toLong())}.toInt() else timeMs
        fun vector(field:String,base:Vec3):Vec3 {
            if(!p.has(field))return base
            val v=p.getJSONArray(field)
            require(v.length()==3)
            return Vec3(v.getDouble(0),v.getDouble(1),v.getDouble(2))
        }
        val (hz,gravity)=defaults()
        if(edit)when(op){
            "play"->play()
            "pause"->pause()
            "seek"->{require(p.has("ms"));pause();seek(at)}
            "save"->savePoint()
            "restore"->{require(p.has("ms"));restorePoint(at)}
            "reset"->{pause();experiment.clear();timeMs=0;preview=false;shown=null}
            "physics"->{
                val enabled=p.getBoolean("enabled")
                require(enabled || (!p.has("force_n") && !p.has("velocity_m_s")))
                physics(requireNotNull(obj).id,enabled,
                    if(p.has("force_n"))vector("force_n",Vec3()) else null,
                    if(p.has("velocity_m_s"))vector("velocity_m_s",Vec3()) else null)
            }
            "configure"->{
                val g=p.optDouble("gravity_y",gravity.toDouble()).toFloat()
                val rate=p.optInt("hz",hz)
                require(rate in listOf(60,120,240,480) && g.isFinite() && kotlin.math.abs(g)<=1e6)
                pause()
                if(p.has("mass_kg"))setMass(requireNotNull(obj).id,p.getDouble("mass_kg"))
                writeDefaults(rate,g)
                configure()
            }
            "key","delete_key"->{
                val original=requireNotNull(obj)
                require(p.has("ms"))
                val sample=original.atTime(at)
                val key=if(op=="key")PoseKey(at,vector("position",sample.position),vector("rotation",sample.rotation),vector("scale",sample.scale)) else null
                if(key==null)require(original.keys.any{it.ms==at})
                pause()
                val prev=controller.state
                val undo=controller.history()
                val redo=controller.redoHistory()
                controller.key(original.id,at,key)
                val updated=controller.getScene()
                try{persist();configure();seek(at)}catch(e:Exception){
                    if(prev.scene!==updated)controller.restore(prev,undo,redo)
                    configure();throw e
                }
            }
            else->error("invalid_timeline_request")
        }
        if(edit)changed?.invoke()
        val state=if(preview)shown ?: experiment.state(timeMs/1000.0) else experiment.state(timeMs/1000.0)
        val answer=org.json.JSONObject().put("ms",timeMs).put("seconds",state.seconds)
            .put("playing",running).put("preview",preview).put("hz",state.conditions.hz)
            .put("gravity_y",state.conditions.gravity.toDouble()).put("marks",org.json.JSONArray(experiment.savedTimes))
            .put("motion",if(state.conditions.tracks.isEmpty())"keyframes" else "physics")
            .put("dynamic_count",state.conditions.tracks.size).put("scale_rate",runner.speed)
        if(id!=null){
            val body=state.bodies.getValue(id)
            val source=controller.getScene().objects.first{it.id==id}
            fun vec(v:Vec3)=org.json.JSONArray(listOf(v.x,v.y,v.z))
            val flight=body.flight
            answer.put("physics_enabled",id in state.conditions.tracks).put("physics_active",flight!=null)
                .put("force_n",vec(flight?.force ?: Vec3()))
                .put("acceleration_m_s2",if(flight!=null)vec(flight.acceleration) else org.json.JSONObject.NULL)
                .put("object_motion",if(flight!=null)"physics" else if(source.keys.isEmpty())"static" else "keyframes")
            answer.put("object_id",id).put("mass_kg",body.massKg).put("original_position",vec(source.position))
                .put("position",vec(body.position)).put("velocity",vec(body.velocity))
                .put("rotation_deg",vec(body.rotation)).put("euler_rates_rad_s",vec(body.angularVelocity))
                .put("scale",vec(body.scale)).put("key_count",source.keys.size)
                .put("key_ms",org.json.JSONArray(source.keys.take(64).map{it.ms}))
        }
        return answer
    }
}
