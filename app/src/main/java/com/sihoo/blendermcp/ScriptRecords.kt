package com.sihoo.blendermcp

import org.json.JSONArray
import org.json.JSONObject

/** Local scene metadata; never executed when a scene is loaded. */
internal object ScriptRecords {
    const val MAX_SCRIPTS = 32
    const val MAX_REVISIONS = 4
    const val MAX_RUNS = 16
    fun validateSource(source: String) {
        require(source.isNotEmpty() && source.toByteArray(Charsets.UTF_8).size <= 8192)
    }
    fun encode(scripts: List<SavedScript>): JSONArray = JSONArray().also { arr ->
        scripts.forEach { script ->
            val revisions = JSONArray(); script.revisions.forEach { revisions.put(JSONObject().put("version", it.version).put("source", it.source)) }
            val runs = JSONArray(); script.runs.forEach { run ->
                val item = JSONObject().put("version", run.version).put("created_ids", JSONArray(run.createdIds))
                if (run.mode == "update") item.put("mode", run.mode).put("target_ids", JSONArray(run.targetIds))
                if (run.mode == "replace") item.put("mode", run.mode).put("removed_ids", JSONArray(run.removedIds))
                runs.put(item)
            }
            arr.put(JSONObject().put("id", script.id).put("revisions", revisions).put("runs", runs))
        }
    }
    fun decode(data: JSONArray): List<SavedScript> {
        require(data.length() <= MAX_SCRIPTS)
        val scripts = (0 until data.length()).map { i ->
            val obj = data.getJSONObject(i); val id = obj.getString("id")
            require(id.matches(Regex("[A-Za-z0-9_-]{1,64}")))
            val revs = obj.getJSONArray("revisions"); require(revs.length() in 1..MAX_REVISIONS)
            val revisions = (0 until revs.length()).map { j ->
                val rev = revs.getJSONObject(j); val version = rev.getInt("version"); val source = rev.getString("source")
                require(version == j + 1); validateSource(source); ScriptRevision(version, source)
            }
            val dataRuns = obj.getJSONArray("runs"); require(dataRuns.length() <= MAX_RUNS)
            val runs = (0 until dataRuns.length()).map { j ->
                val run = dataRuns.getJSONObject(j); val version = run.getInt("version"); require(version in 1..revisions.size)
                val ids = run.getJSONArray("created_ids"); require(ids.length() <= 16)
                val values = (0 until ids.length()).map { k -> ids.getString(k).also { require(it.matches(Regex("[A-Za-z0-9_-]{1,64}"))) } }
                require(values.toSet().size == values.size)
                val mode = if (run.has("mode")) run.getString("mode") else "append"
                require(mode in setOf("append", "update", "replace"))
                val targetIds = if (mode == "update") {
                    require(values.isEmpty())
                    val targets = run.getJSONArray("target_ids"); require(targets.length() in 1..16)
                    (0 until targets.length()).map { k -> targets.getString(k).also { require(it.matches(Regex("[A-Za-z0-9_-]{1,64}"))) } }.also { require(it.toSet().size == it.size) }
                } else { require(!run.has("target_ids")); emptyList() }
                val removedIds = if (mode == "replace") {
                    val removed = run.getJSONArray("removed_ids"); require(removed.length() in 1..256)
                    (0 until removed.length()).map { k -> removed.getString(k).also { require(it.matches(Regex("[A-Za-z0-9_-]{1,64}"))) } }.also { require(it.toSet().size == it.size) }
                } else { require(!run.has("removed_ids")); emptyList() }
                ScriptRun(version, values, mode, targetIds, removedIds)
            }
            SavedScript(id, revisions, runs)
        }
        require(scripts.map { it.id }.toSet().size == scripts.size)
        return scripts
    }
}
