package com.sihoo.blendermcp

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class SceneGroup(val id: String, val name: String, val parentId: String? = null)

/** Group membership is independent of transform parenting and script ownership. */
internal object SceneGroups {
    private val idPattern=Regex("[A-Za-z0-9_-]{1,64}")
    const val MAX_GROUPS=4096
    fun all(scene: Scene): Map<String,SceneGroup> {
        val map=scene.groups.toMutableMap()
        for(id in scene.objects.mapNotNull{it.groupId}.distinct()) map.putIfAbsent(id,SceneGroup(id,"그룹 "+id.take(6)))
        return map
    }
    fun validate(scene: Scene) {
        val groups=all(scene)
        require(groups.size<=MAX_GROUPS)
        for((id,g) in groups){
            require(id==g.id && id.matches(idPattern) && validateObjectName(g.name)==g.name)
            var p=g.parentId; val seen=mutableSetOf(id)
            while(p!=null){require(seen.add(p) && seen.size<=65){"group_cycle_or_depth"};p=requireNotNull(groups[p]){"group_not_found"}.parentId}
        }
    }
    fun descendants(scene: Scene,id: String): Set<String> {
        val groups=all(scene); require(id in groups){"group_not_found"}
        val byParent=groups.values.groupBy{it.parentId}; val out=mutableSetOf(id); val queue=ArrayDeque<String>();queue.add(id)
        while(queue.isNotEmpty()) for(g in byParent[queue.removeFirst()].orEmpty()) if(out.add(g.id))queue.add(g.id)
        return out
    }
    fun members(scene: Scene,id: String): Set<String> {
        val ids=descendants(scene,id)
        return scene.objects.filter{it.groupId in ids}.map{it.id}.toSet()
    }
    fun create(scene: Scene,name: String,parentId: String?,objects: Set<String> = emptySet(),children: Set<String> = emptySet(),id: String=UUID.randomUUID().toString()): Scene {
        val groups=all(scene)
        require(id !in groups && (parentId==null || parentId in groups) && children.all{it in groups})
        require(objects.all{v->scene.objects.any{it.id==v}})
        val next=scene.groups.toMutableMap(); if(parentId!=null)next.putIfAbsent(parentId,groups.getValue(parentId)); next[id]=SceneGroup(id,validateObjectName(name),parentId)
        for(child in children)next[child]=groups.getValue(child).copy(parentId=id)
        return scene.copy(objects=scene.objects.map{if(it.id in objects)it.copy(groupId=id) else it},groups=next).also(::validate)
    }
    fun rename(scene: Scene,id: String,name: String): Scene {
        val g=requireNotNull(all(scene)[id]){"group_not_found"}
        return scene.copy(groups=scene.groups+(id to g.copy(name=validateObjectName(name)))).also(::validate)
    }
    fun move(scene: Scene,id: String,parent: String?): Scene {
        val groups=all(scene); val g=requireNotNull(groups[id]){"group_not_found"}
        require(parent==null || parent in groups){"group_not_found"}
        val map=scene.groups.toMutableMap()
        if(parent!=null)map.putIfAbsent(parent,groups.getValue(parent))
        map[id]=g.copy(parentId=parent)
        return scene.copy(groups=map).also(::validate)
    }
    fun assign(scene: Scene,objects: Set<String>,group: String?): Scene {
        require(objects.isNotEmpty() && objects.all{v->scene.objects.any{it.id==v}})
        val groups=all(scene);require(group==null || group in groups){"group_not_found"}
        val next=scene.groups.toMutableMap()
        if(group!=null)next.putIfAbsent(group,groups.getValue(group))
        return scene.copy(objects=scene.objects.map{if(it.id in objects)it.copy(groupId=group)else it},groups=next).also(::validate)
    }
    fun dissolve(scene: Scene,id: String): Scene {
        val groups=all(scene);val g=requireNotNull(groups[id]){"group_not_found"}
        val next=(scene.groups-id).toMutableMap(); if(g.parentId!=null)next.putIfAbsent(g.parentId,groups.getValue(g.parentId))
        for(child in groups.values.filter{it.parentId==id})next[child.id]=child.copy(parentId=g.parentId)
        return scene.copy(objects=scene.objects.map{if(it.groupId==id)it.copy(groupId=g.parentId)else it},groups=next).also(::validate)
    }
    fun json(g: SceneGroup)=JSONObject().put("id",g.id).put("name",g.name).put("parent_id",g.parentId?:JSONObject.NULL)
    fun encode(groups: Map<String,SceneGroup>)=JSONArray().also{a->groups.values.forEach{a.put(json(it))}}
    fun decode(a: JSONArray): Map<String,SceneGroup>{
        require(a.length()<=MAX_GROUPS)
        val result=linkedMapOf<String,SceneGroup>()
        for(i in 0 until a.length()){
            val o=a.getJSONObject(i);require(o.keys().asSequence().toSet()==setOf("id","name","parent_id"))
            val id=o.getString("id");require(id !in result)
            result[id]=SceneGroup(id,o.getString("name"),if(o.isNull("parent_id"))null else o.getString("parent_id"))
        }
        return result
    }
    fun execute(scene: Scene,p: JSONObject): Pair<Scene,String?> {
        fun keys(vararg names:String) { require(p.keys().asSequence().toSet()==names.toSet()+"action") }
        fun id(k:String):String=(p.get(k) as? String ?: error("invalid_group_request")).also{require(it.matches(idPattern))}
        fun nullable(k:String):String?=if(p.isNull(k))null else id(k)
        fun ids(k:String):Set<String> { val a=p.getJSONArray(k);require(a.length() in 0..256)
            return (0 until a.length()).map{(a.get(it) as? String ?: error("invalid_group_request")).also{v->require(v.matches(idPattern))}}.also{require(it.distinct().size==it.size)}.toSet() }
        fun name()=validateObjectName(p.get("name") as? String ?: error("invalid_group_request"))
        return when(p.getString("action")){
            "create"->{keys("name","parent_id","object_ids","child_group_ids");val newId=UUID.randomUUID().toString();create(scene,name(),nullable("parent_id"),ids("object_ids"),ids("child_group_ids"),newId) to newId}
            "rename"->{keys("group_id","name");val g=id("group_id");rename(scene,g,name()) to g}
            "move"->{keys("group_id","parent_id");val g=id("group_id");move(scene,g,nullable("parent_id")) to g}
            "assign"->{keys("object_ids","group_id");val g=nullable("group_id");assign(scene,ids("object_ids"),g) to g}
            "dissolve"->{keys("group_id");val g=id("group_id");dissolve(scene,g) to null}
            else->throw IllegalArgumentException("invalid_group_request")
        }
    }
    fun query(scene: Scene,p: JSONObject): JSONObject {
        val action=p.getString("action")
        val offset=p.optInt("offset",0); val limit=p.optInt("limit",25)
        require(offset>=0 && limit in 1..50)
        val groups=all(scene)
        val groupId=if(p.has("group_id"))p.getString("group_id")else null
        val counts=scene.objects.groupingBy{it.groupId}.eachCount(); val children=groups.values.groupingBy{it.parentId}.eachCount()
        val items=when(action){
            "groups" -> groups.values.sortedBy{it.id}.map{g->json(g).put("direct_count",counts[g.id]?:0).put("child_count",children[g.id]?:0)}
            "group_members" -> members(scene,requireNotNull(groupId)).sorted().map{JSONObject().put("id",it)}
            else->throw IllegalArgumentException("invalid_group_query")
        }
        val page=items.drop(offset).take(limit)
        return JSONObject().put("total",items.size).put("items",JSONArray(page)).put("next_offset",if(offset.toLong()+page.size<items.size)offset+page.size else JSONObject.NULL)
    }
}
