package com.sihoo.blendermcp

import org.json.JSONObject
import org.json.JSONArray

internal object RemoteOrigin {
    fun query(scene:Scene,p:JSONObject):JSONObject {
        return when(p.getString("action")){
            "pivot"->{require(p.keys().asSequence().toSet()==setOf("action"));scene.pivot.json()}
            "origin"->{require(p.keys().asSequence().toSet()==setOf("action","object_id"))
                val id=id(p.get("object_id"));val pt=OriginPivot.origin(scene,id)
                JSONObject().put("object_id",id).put("point",JSONArray(listOf(pt.x,pt.y,pt.z)))}
            else->error("invalid_transform_request")
        }
    }
    private fun id(v:Any)=(v as? String ?: error("invalid_id")).also{require(it.matches(Regex("[A-Za-z0-9_-]{1,64}")))}
    fun edit(handler:RemoteCommandHandler,p:JSONObject,budget:Long){
        fun keys(vararg names:String){require(p.keys().asSequence().toSet()==names.toSet()+"action")}
        when(p.getString("action")){
            "reset_origin"->{keys("object_id","mode","point")
                val mode=OriginMode.valueOf(p.getString("mode").uppercase(java.util.Locale.ROOT))
                handler.resetOrigin(id(p.get("object_id")),mode,if(p.isNull("point"))null else PivotSettings.readPoint(p.getJSONArray("point")),budget)}
            "set_pivot"->{keys("mode","point");handler.setPivot(PivotSettings.parse(JSONObject().put("mode",p.get("mode")).put("point",p.get("point"))))}
            "transform"->{keys("object_ids","axis","mode","amount","active_id")
                val a=p.getJSONArray("object_ids");require(a.length() in 1..256)
                val ids=(0 until a.length()).map{id(a.get(it))}.toSet();require(ids.size==a.length())
                val axis=p.get("axis") as? Int ?: error("invalid_axis");require(axis in 0..2)
                val amount=(p.get("amount") as? Number ?: error("invalid_amount")).toDouble();require(amount.isFinite()&&kotlin.math.abs(amount)<=1e6)
                val active=if(p.isNull("active_id"))null else id(p.get("active_id"));require(active==null||active in ids)
                val mode=GizmoMode.valueOf(p.getString("mode").uppercase(java.util.Locale.ROOT))
                if(mode==GizmoMode.SCALE)require(amount in -4.0..4.0)
                handler.pivotTransform(ids,axis,mode,amount,active)}
            else->error("invalid_transform_request")
        }
    }
}
