package com.sihoo.blendermcp

import com.dokar.quickjs.QuickJsException
import org.json.JSONObject

internal data class ScriptErrorDetail(
    val kind: String = "unknown",
    val message: String = "실행 오류",
    val stage: String,
    val codeIndex: Int? = null,
    val objectIndex: Int? = null,
    val vertexIndex: Int? = null,
    val indexIndex: Int? = null,
    val line: Int? = null,
    val column: Int? = null,
    val stackFrames: Int? = null
) {
    fun json(): JSONObject = JSONObject().put("kind", kind).put("message", ScriptSafety.safeMessage(message)).put("stage", stage)
        .put("script_index", codeIndex ?: JSONObject.NULL).put("object_index", objectIndex ?: JSONObject.NULL)
        .put("vertex_index", vertexIndex ?: JSONObject.NULL).put("index_index", indexIndex ?: JSONObject.NULL)
        .put("line", line ?: JSONObject.NULL).put("column", column ?: JSONObject.NULL)
        .put("stack_frames", stackFrames ?: JSONObject.NULL)
}
internal class ScriptResultSizeException(val current: Int, val maximum: Int = ScriptLimits.RESULT) : IllegalArgumentException("result_too_large")
internal class ScriptLimitException(val code: String, val current: Int, val maximum: Int, val functionName: String, val scriptIndex: Int) : IllegalArgumentException(code) {
    fun json() = JSONObject().put("stage", "runtime").put("limit", code).put("current", current).put("maximum", maximum)
        .put("unit", if (code == "vertex_limit") "vertices" else if (code == "index_limit") "indices" else if (code == "mesh_count_limit") "meshes" else "changes")
        .put("function", functionName).put("script_index", scriptIndex)
    companion object {
        fun fromJson(o: JSONObject, meshLimit: Int, geometry: RunGeometryLimits = RunGeometryLimits()): ScriptLimitException {
            val code = o.optString("limit")
            val max = when (code) {
                "change_limit" -> geometry.changes
                "vertex_limit" -> geometry.vertices
                "index_limit" -> geometry.indices
                "mesh_count_limit" -> meshLimit
                else -> throw IllegalArgumentException("invalid limit")
            }
            val n = o.getInt("current"); val fn = o.getString("function"); val i = o.getInt("script_index")
            require(o.getInt("maximum") == max && n > max && n <= 100_000_000 && i in 0 until ScriptLimits.BATCH &&
                fn in setOf("mesh","setTransform","setMaterial","setParent","setVisible","rename","delete"))
            return ScriptLimitException(code,n,max,fn,i)
        }
    }
}
internal class ScriptReportedException(val detail: ScriptErrorDetail) : Exception("script_error")
internal class ScriptValidationException(val safeCode: String, val objectIndex: Int? = null,
                                         val vertexIndex: Int? = null, val indexIndex: Int? = null) : IllegalArgumentException(safeCode)

/** Unknown runtime failures fail closed; ordinary JS and input errors do not change the switch. */
internal object ScriptSafety {
    fun runtimeFailure(error: Throwable): String {
        if (error is ScriptLimitException) return error.code
        if (error is ScriptReportedException) return if (error.detail.stage == "validation") "invalid_result" else "script_error"
        if (error is QuickJsException) {
            val message = error.message?.lowercase() ?: return "sandbox_failure"
            if (message.isBlank() || listOf("out of memory", "stack overflow", "interrupted", "internalerror").any { it in message }) return "sandbox_failure"
            return "script_error"
        }
        if (error is IllegalArgumentException && error.message in setOf("code_too_large", "result_too_large")) return "invalid_result"
        return "sandbox_failure"
    }
    fun disables(error: String): Boolean = error !in setOf("script_error", "invalid_result", "cancelled", "expired", "scene_conflict_or_invalid_result", "change_limit", "mesh_count_limit", "vertex_limit", "index_limit")

    fun fromRuntimeJson(error: JSONObject): ScriptErrorDetail {
        val kind = error.optString("kind", "unknown").takeIf { it in setOf("SyntaxError", "TypeError", "ReferenceError", "RangeError", "Error", "InternalError", "ValidationError") } ?: "unknown"
        fun boundedIndex(key: String, max: Int): Int? {
            val value = error.opt(key) as? Number ?: return null
            val number = value.toDouble()
            return if (number.isFinite() && number % 1.0 == 0.0 && number >= 0 && number < max) number.toInt() else null
        }
        val index = error.optInt("script_index", -1).takeIf { it in 0 until ScriptLimits.BATCH }
        val line = error.optInt("line", -1).takeIf { it in 1..100_000 }
        val column = error.optInt("column", -1).takeIf { it in 1..100_000 }
        val frames = error.optInt("stack_frames", -1).takeIf { it in 0..16 }
        return ScriptErrorDetail(kind, safeMessage(error.optString("message", "실행 오류")),
            if (kind == "ValidationError") "validation" else "runtime", index,
            objectIndex = boundedIndex("object_index", ScriptLimits.CHANGES), vertexIndex = boundedIndex("vertex_index", ScriptLimits.VERTICES),
            indexIndex = boundedIndex("index_index", ScriptLimits.INDICES), line = line, column = column, stackFrames = frames)
    }

    fun safeMessage(value: String): String {
        var safe = value.replace(Regex("(?i)bearer\\s+[A-Za-z0-9._~-]+"), "Bearer [redacted]")
            .replace(Regex("(?i)(token|secret|password|api[_-]?key)\\s*[:=]\\s*[^\\s,;]+")) { "${it.groupValues[1]}=[redacted]" }
            .replace(Regex("https?://\\S+"), "[url]")
            .replace(Regex("(?:[A-Za-z]:)?/(?:[^\\s/:]+/)+[^\\s/:]*"), "[path]")
            .replace(Regex("(?i)\\b(?:[a-f0-9]{32,}|[A-Za-z0-9_-]{48,})\\b"), "[redacted]")
            .replace(Regex("[\\r\\n\\t\\p{Cntrl}]"), " ").trim()
        if (safe.isEmpty()) safe = "실행 오류"
        return safe.take(240)
    }
}
