package com.sihoo.blendermcp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import java.lang.ref.WeakReference

internal fun canResumeRemote(enabled:Boolean,background:Boolean,editorOpen:Boolean):Boolean =
    enabled && background && !editorOpen

internal class EditorSession(context:android.content.Context,
    val controller:SceneController, val changes:SceneChanges, val store:SceneStore) {
    var view:Viewport?=null
    var repaint:(()->Unit)?=null
    var lastStatus="연결 안 됨"
    var display:((String)->Unit)?=null
    private val prefs=context.applicationContext.getSharedPreferences("simulation_defaults",android.content.Context.MODE_PRIVATE)
    private fun persist(){
        val scene=controller.getScene()
        if(changes.dirty(scene))store.saveRecovery(scene) else store.clearRecovery()
    }
    val timeline=SessionTimeline(controller,
        {prefs.getInt("steps",120) to prefs.getFloat("gravity_y",-9.81f)},
        {hz,g->prefs.edit().putInt("steps",hz).putFloat("gravity_y",g).apply()},
        ::persist)
    var timelineReady=true
    val remote=RemoteConnection(context.applicationContext,RemoteCommandHandler(controller),store,
        {view}, {
            val draw=repaint
            if(draw!=null) draw() else {
                timeline.pause()
                persist()
                timeline.configure()
            }
        }, {edit,p->
            require(timelineReady){"editor_unavailable"}
            timeline.command(edit,p)
        }, { value ->
            lastStatus=value
            display?.invoke(value)
            RemoteKeepAliveService.report(this,value)
        })
}

class RemoteKeepAliveService : Service() {
    companion object {
        private const val CHANNEL = "remote_session"
        private const val NOTICE = 1701
        private const val STOP = "com.sihoo.blendermcp.STOP_REMOTE"
        private var owner:WeakReference<MainActivity>?=null
        private var instance:RemoteKeepAliveService?=null
        private var wanted=false
        internal var editorOpen=false
        private var session:EditorSession?=null
        internal fun take(activity:MainActivity):EditorSession? {
            val live=session ?: return null
            if(!wanted || owner?.get()!=null)return null
            owner=WeakReference(activity)
            return live
        }
        internal fun detach(activity:MainActivity):Boolean {
            if(!requested(activity))return false
            owner=null
            return true
        }
        internal fun report(source:EditorSession,value:String) {
            if(session!==source)return
            status=value
            instance?.let{runCatching{it.manager().notify(NOTICE,it.notice())}}
        }
        private var status="연결 중"

        // All entry points are on the main thread.
        internal fun requested(activity:MainActivity)=wanted && owner?.get()===activity
        internal fun start(activity:MainActivity,editor:EditorSession):Boolean {
            if(requested(activity))return true
            session=editor;owner=WeakReference(activity);wanted=true;status="연결 중"
            return try {
                activity.startForegroundService(Intent(activity,RemoteKeepAliveService::class.java))
                true
            }catch(_:Exception){wanted=false;owner=null;session=null;false}
        }
        internal fun update(activity:MainActivity,value:String){
            if(!requested(activity))return
            status=value
            instance?.let{runCatching{it.manager().notify(NOTICE,it.notice())}}
        }
        internal fun stop(activity:MainActivity){
            if(owner?.get()!==activity)return
            wanted=false;owner=null;session=null
            // If the start has not reached onStartCommand yet, let it promote then stop.
            instance?.stopSelf()
        }
    }
    private fun manager()=getSystemService(NotificationManager::class.java)
    private fun notice():Notification {
        val open=PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop=PendingIntent.getService(this,1,Intent(this,RemoteKeepAliveService::class.java).setAction(STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this,CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Blender MCP 연결 유지")
            .setContentText(status)
            .setContentIntent(open)
            .setOngoing(true).setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null,"연결 중지",stop).build())
            .build()
    }
    override fun onBind(intent:Intent?):IBinder?=null
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        instance=this
        try {
            manager().createNotificationChannel(NotificationChannel(CHANNEL,"MCP 원격 연결",NotificationManager.IMPORTANCE_LOW))
            if(Build.VERSION.SDK_INT>=34)startForeground(NOTICE,notice(),ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(NOTICE,notice())
        }catch(_:Exception){
            endSession(false);return START_NOT_STICKY
        }
        if(intent?.action==STOP){endSession(true);return START_NOT_STICKY}
        if(intent==null && !wanted) {
            val creds=DeviceCredentials(this)
            val prefs=getSharedPreferences("remote_settings",MODE_PRIVATE)
            if(canResumeRemote(creds.enabled(),prefs.getBoolean("keep_background",true),editorOpen)) {
                wanted=true
                val disk=SceneStore(this)
                Thread {
                    val loaded=runCatching {
                        val saved=if(disk.hasSaved())disk.load() else Scene()
                        val scene=if(disk.hasRecovery())disk.loadRecovery() else saved
                        scene to saved
                    }
                    android.os.Handler(mainLooper).post {
                        if(instance!==this || !wanted || session!=null)return@post
                        if(!canResumeRemote(creds.enabled(),prefs.getBoolean("keep_background",true),editorOpen)){endSession(false);return@post}
                        runCatching {
                            val (scene,saved)=loaded.getOrThrow()
                            val dev=getSharedPreferences("developer",MODE_PRIVATE)
                            if(dev.getBoolean("script_in_flight",false))
                                dev.edit().putBoolean("remote_scripts_enabled",false).remove("script_in_flight").commit()
                            val live=EditorSession(this,SceneController(scene),SceneChanges(saved),disk)
                            session=live
                            live.remote.connect(creds.url(),requireNotNull(creds.token()))
                        }.onFailure{endSession(false)}
                    }
                }.start()
            }
        }
        if(!wanted){stopSelf(startId);return START_NOT_STICKY}
        return START_STICKY
    }
    private fun endSession(explicit:Boolean){
        val activity=owner?.get()
        wanted=false;owner=null
        val live=session;session=null
        if(activity==null){live?.remote?.disconnect();live?.timeline?.close()}
        if(explicit)DeviceCredentials(this).setEnabled(false)
        activity?.onRemoteServiceEnded(explicit)
        stopSelf()
    }
    override fun onDestroy(){
        if(instance===this){
            instance=null
            val activity=if(wanted)owner?.get() else null
            wanted=false;owner=null
            val live=session;session=null
            if(activity==null){live?.remote?.disconnect();live?.timeline?.close()}
            activity?.onRemoteServiceEnded(false)
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}
