package com.sihoo.blendermcp

import android.content.SharedPreferences
import org.json.JSONObject

/** Settings are expressed in user units, not allocated until an actual operation. */
internal enum class LimitField(val key: String, val label: String, val default: Long, val engine: Long, val minimum: Long = 1) {
    HEAP("runtime_heap_mib","QuickJS 메모리 (MiB)",64,128,16),
    VERTICES("vertices","정점",100000,250000,3),
    INDICES("indices","인덱스",600000,1500000,3),
    MESHES("meshes","신규 메시",256,512),
    CHANGES("changes","변경 명령",2048,4096),
    SNAPSHOT("snapshot_mib","스냅샷 (MiB)",8,16),
    RESULT("result_mib","내부 결과 (MiB)",32,64),
    SECONDS("execution_seconds","실행 시간 (초)",15,30),
    CODE("code_kib","코드 (KiB)",32,64),
    BATCH("batch","배치 코드",8,16),
    TARGETS("targets","범위 지정 ID",2048,4096);
    val maximum get() = default * 100L
}
internal class ScriptLimitSettings(private val values: Map<LimitField,Long>) {
    init { require(LimitField.entries.all { get(it) in it.minimum..it.maximum }) }
    operator fun get(field: LimitField): Long = values[field] ?: field.default
    fun effective(field: LimitField): Long = minOf(get(field),field.engine)
    fun toJson() = JSONObject().also { o -> LimitField.entries.forEach { f -> o.put(f.key,JSONObject().put("configured",get(f)).put("default",f.default).put("maximum",f.maximum).put("engine",f.engine).put("effective",effective(f))) } }
    fun save(prefs: SharedPreferences): Boolean = prefs.edit().also { editor -> LimitField.entries.forEach { f -> editor.putLong("limit_"+f.key,get(f)) } }.commit()
    companion object {
        fun defaults() = ScriptLimitSettings(emptyMap())
        fun load(prefs: SharedPreferences) = ScriptLimitSettings(LimitField.entries.associateWith { f ->
            runCatching { prefs.getLong("limit_"+f.key,f.default) }.getOrDefault(f.default).coerceIn(f.minimum,f.maximum)
        })
    }
}
/** Immutable per-run snapshot; values are checked independently in the sandbox and host parser. */
internal data class RunGeometryLimits(
    val changes: Int = ScriptLimits.CHANGES,
    val vertices: Int = ScriptLimits.VERTICES,
    val indices: Int = ScriptLimits.INDICES
) {
    init { require(changes in 1..ScriptLimits.CHANGES && vertices in 3..ScriptLimits.VERTICES && indices in 3..ScriptLimits.INDICES) }
}
