package com.sihoo.blendermcp

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import kotlin.math.*

internal class FlightJoystick(context:Context,private val change:(Double,Double)->Unit):View(context){
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
    private var pointer=-1
    private var x=0.0;private var y=0.0
    init {contentDescription="비행 방향 조이스틱";isClickable=true}
    private fun radius()=min(width,height)*.36f
    override fun onDraw(canvas:Canvas){
        val r=radius();val cx=width*.5f;val cy=height*.5f
        paint.color=0x99303946.toInt();canvas.drawCircle(cx,cy,r,paint)
        paint.style=Paint.Style.STROKE;paint.color=0xffabb9cc.toInt();paint.strokeWidth=2f*resources.displayMetrics.density
        canvas.drawCircle(cx,cy,r,paint);paint.style=Paint.Style.FILL
        paint.color=Color.WHITE;canvas.drawCircle(cx+(x*r).toFloat(),cy-(y*r).toFloat(),r*.31f,paint)
    }
    private fun move(px:Float,py:Float){
        val r=radius().coerceAtLeast(1f)
        val a=(px-width*.5f)/r;val b=(height*.5f-py)/r
        val scale=hypot(a,b).coerceAtLeast(1f)
        x=(a/scale).toDouble();y=(b/scale).toDouble();change(x,y);invalidate()
    }
    fun reset(){pointer=-1;x=0.0;y=0.0;change(0.0,0.0);invalidate()}
    override fun performClick():Boolean {super.performClick();return true}
    override fun onTouchEvent(e:MotionEvent):Boolean {
        when(e.actionMasked){
            MotionEvent.ACTION_DOWN->{pointer=e.getPointerId(0);parent?.requestDisallowInterceptTouchEvent(true);move(e.x,e.y)}
            MotionEvent.ACTION_MOVE->{val i=e.findPointerIndex(pointer);if(i>=0)move(e.getX(i),e.getY(i))else reset()}
            MotionEvent.ACTION_POINTER_UP->{if(e.getPointerId(e.actionIndex)==pointer)reset()}
            MotionEvent.ACTION_UP->{reset();performClick();parent?.requestDisallowInterceptTouchEvent(false)}
            MotionEvent.ACTION_CANCEL->{reset();parent?.requestDisallowInterceptTouchEvent(false)}
        }
        return true
    }
    override fun onDetachedFromWindow(){reset();super.onDetachedFromWindow()}
}
