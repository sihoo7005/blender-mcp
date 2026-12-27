package com.sihoo.blendermcp

// Per connection, main thread only. Losing a cached reply must never repeat a live edit.
internal class RequestHistory(private val capacity:Int=4096,private val replies:Int=256) {
    private val deadlines=mutableMapOf<String,Long>()
    private val completed=linkedMapOf<String,String>()
    fun clear(){
        deadlines.clear()
        completed.clear()
    }
    fun containsKey(id:String)=id in deadlines
    operator fun get(id:String)=completed[id]
    fun reserve(id:String,deadline:Long,now:Long):Boolean {
        if(id in deadlines)return false
        if(deadlines.size>=capacity){
            val it=deadlines.entries.iterator()
            while(it.hasNext()){
                val entry=it.next()
                if(entry.value<=now){
                    completed.remove(entry.key)
                    it.remove()
                }
            }
            if(deadlines.size>=capacity)return false
        }
        deadlines[id]=deadline.coerceIn(now,now+120000L)
        return true
    }
    fun complete(id:String,result:String){
        if(id !in deadlines)return
        completed[id]=result
        if(completed.size>replies)completed.remove(completed.keys.first())
    }
}
