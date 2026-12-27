package com.sihoo.blendermcp
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.*
import kotlin.math.*

internal class TrackView(context:Context):View(context){
    private val d=resources.displayMetrics.density
    private val edge=90*d
    private val ruler=34*d
    private val row=38*d
    private val ink=Paint(Paint.ANTI_ALIAS_FLAG).apply{textSize=12*d}
    private val blue=0xff68b5ff.toInt()
    private val muted=0xffb8c7db.toInt()
    private val amber=0xffffc458.toInt()
    private val origin get()=cursor-(width/2f-edge)/unit
    private var unit=0.06*d
    private var scroll=0f
    private var tracks=listOf<SceneObject>()
    private var selected:String?=null
    var pause:()->Unit={}
    var go:(Int)->Unit={}
    var pick:(String)->Unit={}
    var move:(SceneObject,Int,Int)->Unit={_,_,_->}
    private var cursor=0
    private var held:SceneObject?=null
    private var key=-1
    private var target=0
    private var mode=0
    private var dx=0f
    private var dy=0f
    private var startLeft=0.0
    private var startScroll=0f
    fun bind(scene:Scene,id:String?){
        selected=id
        tracks=scene.objects.filter{it.keys.isNotEmpty() || it.id==id}
        scroll=scroll.coerceIn(0f,maxScroll())
        invalidate()
    }
    private fun maxScroll()=max(0f,tracks.size*row-height+ruler)
    private fun x(ms:Number)=edge+((ms.toDouble()-origin)*unit).toFloat()
    private fun time(px:Float)=(origin+(px-edge)/unit).coerceIn(0.0,Int.MAX_VALUE.toDouble()).roundToInt()
    fun show(ms:Int){cursor=ms;invalidate()}
    override fun onDraw(c:Canvas){
        val w=width.toFloat()
        val h=height.toFloat()
        fun box(l:Float,t:Float,r:Float,b:Float,color:Int){ink.color=color;c.drawRect(l,t,r,b,ink)}
        fun text(s:String,px:Float,y:Float,color:Int){ink.color=color;c.drawText(s,px,y,ink)}
        c.drawColor(0xff17191e.toInt())
        box(0f,0f,w,ruler,0xff272a31.toInt())
        val first=(scroll/row).toInt()
        val last=min(tracks.size,first+(height/row).toInt()+2)
        for(i in first until last){
            val y=ruler+i*row-scroll
            if(tracks[i].id==selected)box(0f,max(ruler,y),w,y+row,0xff233b55.toInt())
            box(0f,y+row-1,w,y+row,0xff344053.toInt())
        }
        text("시간 · 초",9*d,22*d,blue)
        c.save()
        c.clipRect(edge,0f,w,h)
        box(edge,0f,x(0).coerceIn(edge,w.coerceAtLeast(edge)),h,0x60000000)
        val base=1.0
        val desired=70*d/(unit*base)
        val power=10.0.pow(floor(log10(max(1.0,desired))))
        val stride=(listOf(1,2,5,10).first{it*power>=desired}*power).toLong()
        var n=floor(max(0.0,origin)/base/stride).toLong()*stride
        while(x(n*base)<w){
            val px=x(n*base)
            box(px,0f,px+1,h,0xff3c404a.toInt())
            text("%.3f".format(java.util.Locale.ROOT,n/1000.0).trimEnd('0').trimEnd('.'),px+4*d,20*d,muted)
            for(j in 1..4){
                val m=x((n+stride*j/5.0)*base)
                if(stride>=5L)box(m,ruler-6*d,m+1,ruler,muted)
            }
            n+=stride
        }
        c.clipRect(edge,ruler,w,h)
        for(i in first until last){
            val obj=tracks[i]
            val y=ruler+(i+0.5f)*row-scroll
            if(obj.keys.size>1)box(x(obj.keys.first().ms),y-d,x(obj.keys.last().ms),y+d,0xff987848.toInt())
            for(k in obj.keys){
                val px=x(if(held===obj && key==k.ms)target else k.ms)
                if(px<edge-10*d || px>w+10*d)continue
                c.save();c.rotate(45f,px,y)
                box(px-5*d,y-5*d,px+5*d,y+5*d,if(k.ms==cursor)blue else amber)
                c.restore()
            }
        }
        c.restore()
        c.save();c.clipRect(0f,ruler,edge,h)
        for(i in first until last)text(tracks[i].name,7*d,ruler+(i+0.63f)*row-scroll,if(tracks[i].id==selected)blue else muted)
        c.restore()
        if(tracks.isEmpty())text("객체를 선택한 뒤 키를 추가하십시오",10*d,ruler+25*d,muted)
        val px=width/2f
        if(px>=edge){box(px-d,0f,px+d,h,blue);box(px-5*d,0f,px+5*d,7*d,blue)}
    }
    private val zoom=ScaleGestureDetector(context,object:ScaleGestureDetector.SimpleOnScaleGestureListener(){
        override fun onScale(detector:ScaleGestureDetector):Boolean{

            unit=(unit*detector.scaleFactor).coerceIn(0.0002*d,50.0*d)

            invalidate()
            return true
        }
    })
    override fun onTouchEvent(e:MotionEvent):Boolean{
        zoom.onTouchEvent(e)
        when(e.actionMasked){
            MotionEvent.ACTION_DOWN->{
                pause()
                parent.requestDisallowInterceptTouchEvent(true)
                dx=e.x;dy=e.y;startLeft=cursor.toDouble();startScroll=scroll
                held=if(dy>=ruler)tracks.getOrNull(((dy-ruler+scroll)/row).toInt()) else null
                val near=held?.keys?.minByOrNull{abs(x(it.ms)-dx)}
                mode=when{
                    dy<ruler && dx<edge->1
                    dy<ruler->2
                    dx<edge->3
                    near!=null && abs(x(near.ms)-dx)<14*d->4
                    else->5
                }
                if(mode==4){key=near!!.ms;target=key}

            }
            MotionEvent.ACTION_POINTER_DOWN,MotionEvent.ACTION_CANCEL->{mode=0;held=null;key=-1}
            MotionEvent.ACTION_MOVE->when(mode){
                2->go(dragTime(startLeft,dx-e.x,unit))
                3,5->{
                    scroll=(startScroll+dy-e.y).coerceIn(0f,maxScroll())
                    if(mode==5)go(dragTime(startLeft,dx-e.x,unit))
                }
                4->if(abs(e.x-dx)>3*d)target=time(x(key)+e.x-dx)
            }
            MotionEvent.ACTION_UP->{
                val tap=abs(e.x-dx)+abs(e.y-dy)<6*d
                when(mode){
                    2->if(tap)go((startLeft+(dx-width/2f)/unit).roundToInt().coerceAtLeast(0))
                    3->if(tap)held?.let{pick(it.id)}
                    4->held?.let{move(it,key,target)}
                    5->if(tap){held?.let{pick(it.id)};go(time(e.x))}
                }
                held=null;key=-1;mode=0
            }
        }
        invalidate()
        return true
    }
}
