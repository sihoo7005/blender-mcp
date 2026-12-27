package com.sihoo.blendermcp

import android.app.Activity
import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import org.json.JSONObject
import org.json.JSONArray
import java.util.concurrent.TimeUnit

class RemoteConnection(private val activity: android.content.Context, private val handler: RemoteCommandHandler,
                       private val store: SceneStore, private val currentViewport: () -> Viewport?, private val refresh: () -> Unit,
                       private val timeline:(Boolean,JSONObject)->JSONObject,
                       private val status: (String) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val sandbox = SandboxRunner(activity)
    private fun systemAvailable(): Long {
        val info = android.app.ActivityManager.MemoryInfo()
        (activity.getSystemService(Activity.ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(info)
        return (info.availMem - info.threshold).coerceAtLeast(0)
    }
    private fun runtimeHeap(s: ScriptLimitSettings = ScriptLimitSettings.load(developer)) = minOf(s.effective(LimitField.HEAP)*ScriptLimits.MIB, ScriptLimits.runtimeBudget(systemAvailable()), (ScriptLimits.javaAvailable()/2).coerceAtLeast(16L*ScriptLimits.MIB))
    private fun snapshotBudget(s: ScriptLimitSettings = ScriptLimitSettings.load(developer)) = minOf((s.effective(LimitField.SNAPSHOT)*ScriptLimits.MIB).toInt(), ScriptLimits.snapshotBudget(), (runtimeHeap(s)/8).toInt())
    private fun resultBudget(s: ScriptLimitSettings = ScriptLimitSettings.load(developer)) = minOf((s.effective(LimitField.RESULT)*ScriptLimits.MIB).toInt(), ScriptLimits.resultBudget(), (systemAvailable()/10).coerceAtMost(ScriptLimits.RESULT.toLong()).toInt())
    private fun limitCapabilities(s: ScriptLimitSettings): JSONObject {
        val o = s.toJson()
        o.getJSONObject(LimitField.HEAP.key).put("effective",runtimeHeap(s)/ScriptLimits.MIB)
        o.getJSONObject(LimitField.SNAPSHOT.key).put("effective",snapshotBudget(s)/ScriptLimits.MIB.toDouble())
        o.getJSONObject(LimitField.RESULT.key).put("effective",resultBudget(s)/ScriptLimits.MIB.toDouble())
        return o
    }
    private val developer = activity.getSharedPreferences("developer", Activity.MODE_PRIVATE)
    fun cancelScripts() { sandbox.cancel() }
    private val client = OkHttpClient.Builder().pingInterval(25, TimeUnit.SECONDS).retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false).build()
    private var socket: WebSocket? = null
    private var active = false
    private val seen = RequestHistory()
    private val uploads = ScriptUpload()
    private var spatialBusy=false
    private var lastSpatialDiagnostic=JSONObject().put("status","unknown")
    private var lastScriptDiagnostic = JSONObject().put("status", "unknown")

    private var desired = false
    private var retrySeconds = 1L
    private var targetUrl = ""
    private var targetToken = ""
    private var retry: Runnable? = null
    private var lastDisconnectReason = "none"
    private var lastDisconnectAt = 0L

    private fun baseUrl(url: String): okhttp3.HttpUrl {
        val parsed = url.toHttpUrlOrNull() ?: error("주소 오류")
        require(parsed.scheme == "https" && parsed.username.isEmpty() && parsed.password.isEmpty() && parsed.query == null && parsed.fragment == null && parsed.encodedPath.endsWith("/"))
        return parsed
    }
    fun pair(url: String, code: String, done: (String?) -> Unit) {
        val base = baseUrl(url)
        require(code.matches(Regex("[A-Z2-9]{20}")))
        val body = JSONObject().put("code", code).toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url(base.newBuilder().addPathSegment("pair").build()).post(body).build()
        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { main.post { done(null) } }
            override fun onResponse(call: Call, response: Response) {
                val token = response.use {
                    try {
                        val source = it.body?.source() ?: return@use null
                        source.request(4097)
                        if (!it.isSuccessful || source.buffer.size > 4096) return@use null
                        JSONObject(source.readUtf8()).getString("token").takeIf { value -> value.matches(Regex("[0-9a-f]{64}")) }
                    } catch (_: Exception) { null }
                }
                main.post { done(token) }
            }
        })
    }
    fun connect(url: String, token: String) {
        val base = baseUrl(url)
        require(token.matches(Regex("[0-9a-f]{64}")))
        val nextUrl = base.newBuilder().addPathSegment("ws").build().toString().replaceFirst("https://", "wss://")
        if (desired && targetUrl == nextUrl && targetToken == token) return
        disconnect()
        targetUrl = nextUrl
        targetToken = token; desired = true; retrySeconds = 1; open()
    }
    private fun open() {
        if (!desired) return
        active = true; seen.clear(); status("연결 중")
        val request = Request.Builder().url(targetUrl).header("Authorization", "Bearer $targetToken").build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { main.post { if (active && socket === webSocket) { retrySeconds = 1; status("연결됨") } } }
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.toByteArray(Charsets.UTF_8).size > 32768) { webSocket.close(1009, "message too large"); return }
                main.post { if (active && socket === webSocket) receive(webSocket, text) }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code=response?.code
                main.post { ended(webSocket, if(code!=null)"http_$code" else "network_failure", code==401||code==403) }
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { main.post { ended(webSocket,"close_$code") } }
        })
    }
    private fun ended(ws: WebSocket, reason: String, authRejected:Boolean=false) {
        if (socket !== ws) return
        lastDisconnectReason=reason;lastDisconnectAt=System.currentTimeMillis()
        active = false; socket = null; uploads.clear(); sandbox.cancel()
        if(authRejected){
            desired=false;targetToken="";targetUrl=""
            status("인증 거부 · 서버 등록 및 기기 정보 확인")
            return
        }
        if (desired) {
            status("연결 끊김 · 재시도 대기")
            val task = Runnable { open() }; retry = task
            main.postDelayed(task, retrySeconds * 1000)
            retrySeconds = (retrySeconds * 2).coerceAtMost(60)
        }
    }
    fun disconnect() {
        desired = false; active = false; retry?.let { main.removeCallbacks(it) }; retry = null
        socket?.close(1000, "closed"); socket = null; sandbox.cancel()
        uploads.clear(); targetToken = ""; targetUrl = ""; status("연결 안 됨")
    }

    private fun receive(ws: WebSocket, text: String) {
        fun expireUploads() {
            uploads.expire(System.currentTimeMillis()).forEach { expiredId ->
                val response = JSONObject().put("id", expiredId).put("ok", false).put("error", "expired").toString()
                val now=System.currentTimeMillis()
                if(seen.reserve(expiredId,now,now))seen.complete(expiredId,response)
                if (active && socket === ws) ws.send(response)
            }
        }
        expireUploads()
        val json = try { JSONObject(text) } catch (_: Exception) { ws.close(1003, "invalid json"); return }
        val id = json.optString("id", "")
        if (!id.matches(Regex("[A-Za-z0-9_-]{1,64}"))) { ws.close(1008, "invalid id"); return }
        if (json.optString("kind") == "script_upload_chunk") {
            if (seen.containsKey(id)) return
            try {
                uploads.append(json, System.currentTimeMillis())
                main.postDelayed({ if (active && socket === ws) expireUploads() }, (json.getLong("deadline_ms") - System.currentTimeMillis()).coerceAtLeast(0))
            }
            catch (_: Exception) {
                val response = JSONObject().put("id", id).put("ok", false).put("error", "invalid_upload").toString()
                if(seen.reserve(id,json.optLong("deadline_ms",0),System.currentTimeMillis()))seen.complete(id,response)
                ws.send(response)
            }
            return
        }
        if (seen.containsKey(id)) { seen[id]?.let { ws.send(it) }; return }
        val deadline = json.optLong("deadline_ms", 0)
        fun error(code: String, detail: JSONObject? = null): String {
            val value = if (detail == null) code else JSONObject().put("code", code).put("details", detail)
            return JSONObject().put("id", id).put("ok", false).put("error", value).toString()
        }
        if(!seen.reserve(id,deadline,System.currentTimeMillis())){
            uploads.discard(id)
            ws.send(error("too_many_requests"))
            return
        }
        fun respond(result: String) { if (active && socket === ws) { seen.complete(id,result); ws.send(result) } }
        if (deadline <= System.currentTimeMillis() || deadline > System.currentTimeMillis() + 120_000) { respond(error("expired")); return }
        val type = json.optString("command", "")
        if (uploads.has(id) && (type != "execute_scripts" || !json.optJSONObject("params").let { it != null && it.has("upload_size") })) {
            uploads.discard(id); respond(error("invalid_upload")); return
        }
        if(type=="timeline" || type=="timeline_edit"){
            val editing=type=="timeline_edit"
            if(editing && !developer.getBoolean("remote_scripts_enabled",false)){respond(error("scripts_disabled"));return}
            if(editing && sandbox.isRunning){respond(error("sandbox_busy"));return}
            try{
                val data=timeline(editing,json.getJSONObject("params"))
                respond(JSONObject().put("id",id).put("ok",true).put("result",data).toString())
            }catch(e:Exception){
                respond(error(e.message?.takeIf{it in setOf("editor_unavailable","object_not_found","physics_requires_unkeyed_root")} ?: "invalid_timeline_request"))
            }
            return
        }
        if(type=="query_spatial"){
            if(spatialBusy){respond(error("spatial_busy"));return}
            try {
                require(json.keys().asSequence().toSet()==setOf("id","deadline_ms","command","params"))
                val snapshot=handler.getScene()
                val params=json.getJSONObject("params")
                spatialBusy=true
                try {
                    Thread({
                        val start=android.os.SystemClock.elapsedRealtime()
                        val response=try {
                            val result=SpatialQuery.query(snapshot,params)
                            JSONObject().put("id",id).put("ok",true).put("result",result).toString()
                        }catch(e:Exception){error(e.message?.takeIf{it in setOf("object_not_found","group_not_found","spatial_work_limit")}?: "invalid_spatial_request")}
                        catch(e:OutOfMemoryError){error("spatial_memory_budget")}
                        val elapsed=android.os.SystemClock.elapsedRealtime()-start
                        main.post {
                            spatialBusy=false
                            if(active&&socket===ws){
                                val expired=deadline<=System.currentTimeMillis()
                                val stale=handler.getScene()!==snapshot
                                lastSpatialDiagnostic=JSONObject().put("status",if(expired)"expired" else if(stale)"scene_changed" else "measured").put("elapsed_ms",elapsed)
                                respond(if(expired)error("expired") else if(stale)error("scene_changed") else response)
                            }
                        }
                    },"spatial-query").start()
                }catch(e:Exception){spatialBusy=false;respond(error("spatial_unavailable"))}
            }catch(e:Exception){respond(error("invalid_spatial_request"))}
            return
        }
        if (type in setOf("mesh_detail", "studio", "mesh_edit", "studio_edit")) {
            val editing = type.endsWith("_edit")
            try {
                json.fields("id", "deadline_ms", "command", "params")
                val params = json.getJSONObject("params")
                val result = if (editing) {
                    if (!developer.getBoolean("remote_scripts_enabled", false)) { respond(error("scripts_disabled")); return }
                    if (sandbox.isRunning) { respond(error("sandbox_busy")); return }
                    val memory = MeshMemorySnapshot(ScriptLimits.javaAvailable(), systemAvailable())
                    val budget = minOf(memory.operationBytes, (memory.retainedMeshBytes - handler.retainedMeshBytes()).coerceAtLeast(0))
                    handler.editSceneDetails(type, params, budget, refresh)
                } else RemoteSceneDetails.query(handler.getScene(), type, params)
                respond(JSONObject().put("id", id).put("ok", true).put("result", result).toString())
            } catch (failure: Exception) {
                val known = setOf("object_not_found", "object_hidden", "mesh_required", "face_index_out_of_range",
                    "vertex_memory_budget", "scene_mesh_limit", "vertex_render_failed", "degenerate_face", "surface_budget")
                respond(error(failure.message?.takeIf { it in known } ?: "invalid_scene_detail_request"))
            }
            return
        }
        if (type == "query_vertex" || type == "move_vertex") {
            val moving = type == "move_vertex"
            try {
                if (moving && !developer.getBoolean("remote_scripts_enabled", false)) { respond(error("scripts_disabled")); return }
                if (moving && sandbox.isRunning) { respond(error("sandbox_busy")); return }
                require(json.keys().asSequence().toSet() == setOf("id", "deadline_ms", "command", "params"))
                val params = json.getJSONObject("params")
                require(params.keys().asSequence().toSet() == setOf("object_id", "vertex_index") +
                    if (moving) setOf("position") else emptySet())
                val objectId = params.get("object_id") as? String
                require(objectId != null && objectId.matches(Regex("[A-Za-z0-9_-]{1,64}")))
                val index = params.get("vertex_index") as? Int ?: throw IllegalArgumentException()
                val original = handler.getScene()
                val (_, mesh) = vertexMesh(original, objectId)
                val point = if (moving) {
                    val position = params.getJSONArray("position")
                    require(position.length() == 3)
                    fun coordinate(i: Int) = (position.get(i) as? Number)?.toDouble() ?: throw IllegalArgumentException()
                    val next = Vec3(coordinate(0), coordinate(1), coordinate(2))
                    val memory = MeshMemorySnapshot(ScriptLimits.javaAvailable(), systemAvailable())
                    handler.moveVertex(objectId, index, next, minOf(memory.operationBytes,
                        (memory.retainedMeshBytes - handler.retainedMeshBytes()).coerceAtLeast(0)), refresh)
                    next
                } else vertexPosition(mesh, index)
                val data = JSONObject().put("object_id", objectId).put("vertex_index", index)
                    .put("position", JSONArray(listOf(point.x, point.y, point.z))).put("vertex_count", mesh.vertexCount)
                respond(JSONObject().put("id", id).put("ok", true).put("result", data).toString())
            } catch (failure: Exception) {
                val known = setOf("object_not_found", "object_hidden", "mesh_required", "vertex_index_out_of_range",
                    "invalid_vertex_position", "vertex_memory_budget", "scene_mesh_limit", "vertex_render_failed")
                respond(error(failure.message?.takeIf { it in known } ?: "invalid_vertex_request"))
            }
            return
        }
        if(type=="query_origin" || type=="transform_edit"){
            val original=handler.getScene()
            try {
                require(json.keys().asSequence().toSet()==setOf("id","deadline_ms","command","params"))
                val p=json.getJSONObject("params")
                val result=if(type=="query_origin") RemoteOrigin.query(original,p) else {
                    if(!developer.getBoolean("remote_scripts_enabled",false)){respond(error("scripts_disabled"));return}
                    if(sandbox.isRunning){respond(error("sandbox_busy"));return}
                    val mem=MeshMemorySnapshot(ScriptLimits.javaAvailable(),systemAvailable())
                    RemoteOrigin.edit(handler,p,minOf(mem.operationBytes,(mem.retainedMeshBytes-handler.retainedMeshBytes()).coerceAtLeast(0)))
                    val applied=handler.getScene()
                    try{refresh()}catch(e:Throwable){if(applied!==original)handler.rollbackLastEditIfSceneIs(applied);runCatching{refresh()};throw IllegalArgumentException("transform_render_failed")}
                    JSONObject().put("updated_count",original.objects.zip(applied.objects).count{(a,b)->a!=b}).put("pivot",applied.pivot.json())
                }
                respond(JSONObject().put("id",id).put("ok",true).put("result",result).toString())
            }catch(e:Exception){respond(error(e.message?.takeIf{it in setOf("object_not_found","singular_transform","origin_memory_budget","origin_out_of_range","scene_mesh_limit","transform_render_failed","object_hidden")}?: "invalid_transform_request"))}
            return
        }
        if (type == "query_groups" || type == "group_edit") {
            try {
                require(json.keys().asSequence().toSet()==setOf("id","deadline_ms","command","params"))
                val p=json.getJSONObject("params")
                val result=if(type=="query_groups") {
                    val action=p.getString("action")
                    require(p.keys().asSequence().toSet()==setOf("action","offset","limit")+(if(action=="group_members")setOf("group_id")else emptySet()))
                    SceneGroups.query(handler.getScene(),p)
                } else {
                    if(!developer.getBoolean("remote_scripts_enabled",false)){respond(error("scripts_disabled"));return}
                    if(sandbox.isRunning){respond(error("sandbox_busy"));return}
                    val original=handler.getScene()
                    val (next,gid)=SceneGroups.execute(original,p)
                    handler.applyGroupEdit(next)
                    val applied=handler.getScene()
                    try {refresh()} catch(e:Throwable){if(applied!==original)handler.rollbackLastEditIfSceneIs(applied);runCatching{refresh()};throw IllegalArgumentException("group_render_failed")}
                    JSONObject().put("group_id",gid?:JSONObject.NULL).put("group_count",SceneGroups.all(applied).size)
                        .put("updated_count",original.objects.zip(applied.objects).count{(a,b)->a!=b})
                }
                respond(JSONObject().put("id",id).put("ok",true).put("result",result).toString())
            } catch(e:Exception){respond(error(e.message?.takeIf{it in setOf("group_not_found","group_cycle_or_depth","group_render_failed")} ?: "invalid_group_request"))}
            return
        }
        if (type == "query_scene") {
            try {
                require(json.keys().asSequence().toSet() == setOf("id", "deadline_ms", "command", "params"))
                val p = json.getJSONObject("params")
                require(p.keys().asSequence().toSet() == setOf("action", "offset", "limit", "primitive"))
                val primitive = if (p.isNull("primitive")) null else p.getString("primitive")
                val value = SceneQuery.query(handler.getScene(), p.getString("action"), p.getInt("offset"), p.getInt("limit"), primitive, id)
                respond(JSONObject().put("id", id).put("ok", true).put("result", value).toString())
            } catch (_: Exception) { respond(error("invalid_scene_query")) }
            return
        }
        if (type == "capture_viewport") {
            val spec = try {
                require(json.keys().asSequence().toSet() == setOf("id", "deadline_ms", "command", "params"))
                val p=json.getJSONObject("params"); if(p.length()==0) null else ObservationSpec.parse(p)
            } catch (_: Exception) { respond(error("invalid_command")); return }
            val done: (ByteArray?,String?) -> Unit = capture@{ bytes, failure ->
                if (!active || socket !== ws) return@capture
                if (failure != null || bytes == null) { respond(error(failure ?: "capture_failed")); return@capture }
                Thread {
                    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
                    val chunks = (bytes.indices step 12288).map { offset ->
                        android.util.Base64.encodeToString(bytes, offset, minOf(12288, bytes.size - offset), android.util.Base64.NO_WRAP)
                    }
                    main.post {
                        if (!active || socket !== ws) return@post
                        if (System.currentTimeMillis() >= deadline) { respond(error("capture_timeout")); return@post }
                        for ((seq, chunk) in chunks.withIndex()) {
                            val frame = JSONObject().put("id", id).put("kind", "capture_chunk").put("seq", seq).put("data", chunk).toString()
                            if (!ws.send(frame)) { ws.close(1011, "capture send failed"); return@post }
                        }
                        respond(JSONObject().put("id", id).put("ok", true).put("result", JSONObject()
                            .put("mime", "image/jpeg").put("size", bytes.size).put("chunks", chunks.size).put("sha256", digest)).toString())
                    }
                }.start()
            }
            val viewport = currentViewport() ?: return respond(error("viewport_unavailable"))
            if(spec==null) viewport.captureViewport(done) else viewport.captureObservation(spec,done)
            return
        }
        if (type == "diagnostics") {
            try {
                require(json.keys().asSequence().toSet() == setOf("id", "deadline_ms", "command", "params"))
                require(json.getJSONObject("params").length() == 0)
                val scene = handler.getScene()
                val runtime = Runtime.getRuntime()
                val info = android.os.Debug.MemoryInfo()
                android.os.Debug.getMemoryInfo(info)
                val vertices = scene.objects.sumOf { obj -> obj.meshId?.let { scene.meshes[it]?.vertexCount?.toLong() } ?: 0L }
                val indices = scene.objects.sumOf { obj -> obj.meshId?.let { scene.meshes[it]?.indexCount?.toLong() } ?: 0L }
                val response = JSONObject().put("id", id).put("ok", true).put("result", JSONObject()
                    .put("status", "measured").put("measured_at_ms", System.currentTimeMillis())
                    .put("app_process", JSONObject().put("pss_kib", android.os.Debug.getPss())
                        .put("java_heap_used_bytes", runtime.totalMemory() - runtime.freeMemory())
                        .put("java_heap_committed_bytes", runtime.totalMemory()).put("java_heap_max_bytes", runtime.maxMemory()))
                    .put("isolated_process", JSONObject().put("status", "unknown").put("reason", "runtime_heap_metrics_not_exposed"))
                    .put("scene", JSONObject().put("object_count", scene.objects.size).put("mesh_vertex_count", vertices).put("mesh_index_count", indices))
                    .put("last_script", lastScriptDiagnostic)
                    .put("last_spatial",lastSpatialDiagnostic)
                    .put("connection",JSONObject().put("last_disconnect_reason",lastDisconnectReason)
                        .put("last_disconnect_at_ms",lastDisconnectAt).put("retry_seconds",retrySeconds))
                    .put("retained_mesh_bytes",handler.retainedMeshBytes())
                    .put("fps", JSONObject().put("status", "unknown").put("reason", "not_sampled")))
                respond(response.toString())
            } catch (_: Exception) { respond(error("diagnostics_unavailable")) }
            return
        }
        if (type == "query_scripts" || type == "update_script" || type == "delete_script") {
            try {
                require(json.keys().asSequence().toSet() == setOf("id", "deadline_ms", "command", "params"))
                val params = json.getJSONObject("params")
                val result = if (type == "query_scripts") {
                    when (params.getString("action")) {
                        "list" -> {
                            require(params.keys().asSequence().toSet() == setOf("action", "offset", "limit"))
                            val offset = params.getInt("offset"); val limit = params.getInt("limit")
                            require(offset >= 0 && limit in 1..10)
                            val all = handler.getScene().scripts
                            val items = org.json.JSONArray()
                            all.drop(offset).take(limit).forEach { item -> items.put(JSONObject().put("id", item.id).put("version", item.revisions.last().version).put("runs", item.runs.size)) }
                            JSONObject().put("scripts", items).put("offset", offset).put("total", all.size)
                        }
                        "get" -> {
                            require(params.keys().asSequence().toSet() == setOf("action", "script_id"))
                            val script = requireNotNull(handler.getScene().scripts.find { it.id == params.getString("script_id") })
                            JSONObject().put("script", ScriptRecords.encode(listOf(script)).getJSONObject(0))
                        }
                        else -> throw IllegalArgumentException("unsupported")
                    }
                } else {
                    require(developer.getBoolean("remote_scripts_enabled", false))
                    val scriptId = params.getString("script_id"); val version = params.getInt("expected_version")
                    if (type == "delete_script") {
                        require(params.keys().asSequence().toSet() == setOf("script_id", "expected_version"))
                        handler.deleteScript(scriptId, version); refresh()
                        JSONObject().put("script_id", scriptId).put("deleted", true)
                    } else {
                        require(params.keys().asSequence().toSet() == setOf("script_id", "expected_version", "code"))
                        handler.updateScript(scriptId, version, params.getString("code")); refresh()
                        JSONObject().put("script_id", scriptId).put("version", version + 1)
                    }
                }
                val response = JSONObject().put("id", id).put("ok", true).put("result", result).toString()
                require(response.toByteArray(Charsets.UTF_8).size <= 32768)
                respond(response)
            } catch (_: Exception) { respond(error(if (type != "query_scripts") "script_update_rejected" else "invalid_script_query")) }
            return
        }
        if (type == "script_capabilities" || type == "execute_scripts" || type == "save_scripts" || type == "run_saved") {
            val params = try {
                require(json.keys().asSequence().toSet() == setOf("id", "deadline_ms", "command", "params"))
                val p = json.getJSONObject("params")
                if (type == "execute_scripts" && p.has("upload_size")) {
                    try { uploads.consume(id, deadline, p, System.currentTimeMillis()) }
                    catch (_: Exception) { respond(error("invalid_upload")); return }
                } else p
            } catch (_: Exception) { respond(error("invalid_command")); return }
            if (type == "script_capabilities") {
                if (params.length() != 0) { respond(error("invalid_command")); return }
                val limits = ScriptLimitSettings.load(developer)
                respond(JSONObject().put("id", id).put("ok", true).put("result", JSONObject()
                    .put("app_version", activity.packageManager.getPackageInfo(activity.packageName,0).versionName).put("limit_settings_version",1).put("limit_settings",limitCapabilities(limits))
                    .put("enabled", developer.getBoolean("remote_scripts_enabled", false))
                    .put("language", "javascript").put("api", "model.mesh,list,get,setTransform,setMaterial,setParent,setVisible,rename,delete,output").put("api_version", 7).put("hierarchy_functions", JSONObject().put("setParent(childId,parentIdOrNull)", "keep-world; rejects cycle, singular parent and shear").put("setVisible(id,boolean)", "sets local visibility; parent hide propagates")) .put("materials", true).put("material_fields", "baseColor[rgba],metallic,roughness,emissive[rgb]").put("batch_scripts", true).put("saved_scripts", true).put("update_scripts", true).put("replace_scripts", true).put("delete_scripts", true).put("code_bytes", ScriptRuntime.MAX_CODE_BYTES).put("script_upload_version", 2).put("script_upload_max_payload_bytes", ScriptUpload.MAX_BYTES).put("large_run_version", 1).put("max_changes", ScriptLimits.CHANGES).put("max_meshes", ScriptLimits.MESHES).put("max_vertices", ScriptLimits.VERTICES).put("max_indices", ScriptLimits.INDICES).put("max_targets", ScriptLimits.TARGETS).put("max_batch_codes", ScriptLimits.BATCH).put("runtime_heap_bytes", runtimeHeap()).put("runtime_heap_ceiling_bytes", ScriptLimits.QUICKJS).put("result_budget_bytes", resultBudget()).put("execution_timeout_ms", ScriptLimits.EVALUATE_MS).put("packed_geometry", true).put("result_counts", true).put("mesh_origin_center", true).put("snapshot_upload_version", 1).put("snapshot_bytes", ScriptResultParser.MAX_SNAPSHOT_BYTES).put("snapshot_transport_bytes", ScriptResultTransfer.MAX_BYTES).put("snapshot_chunk_bytes", ScriptResultTransfer.CHUNK_BYTES).put("snapshot_budget_bytes", snapshotBudget()).put("snapshot_scope", true).put("snapshot_empty", true).put("snapshot_fields", true).put("result_bytes", ScriptResultTransfer.MAX_BYTES).put("result_chunk_bytes", ScriptResultTransfer.CHUNK_BYTES).put("capture_viewport", true).put("viewport_attached",currentViewport()!=null).put("timeline_version",3).put("scene_detail_version",1).put("vertex_edit_version",1).put("origin_pivot_version",1).put("spatial_query_version",1).put("group_api_version",1).put("flat_vertices",true).put("partial_material",true).put("mesh_counts",true).put("observation_version",1).put("capture_max_dimension",2048).put("capture_max_bytes",2097152)
                    .put("structured_errors", JSONObject().put("status", "supported").put("message_max_chars", 240).put("raw_source_or_stack", false).put("unknown_fields", "null"))
                    .put("diagnostics", JSONObject().put("status", "supported").put("fps", "unknown").put("isolated_process_heap", "unknown"))
                    .put("local_glb_import", JSONObject().put("status", "supported").put("max_file_bytes", GlbImporter.MAX_FILE_BYTES).put("max_vertices", GlbImporter.MAX_VERTICES).put("max_indices", GlbImporter.MAX_INDICES).put("max_primitives", GlbImporter.MAX_PRIMITIVES).put("streaming", false).put("cancel", true))).toString())
                return
            }
            if (!developer.getBoolean("remote_scripts_enabled", false)) { respond(error("scripts_disabled")); return }
            val limits = ScriptLimitSettings.load(developer)
            val geometry = RunGeometryLimits(limits.effective(LimitField.CHANGES).toInt(), limits.effective(LimitField.VERTICES).toInt(), limits.effective(LimitField.INDICES).toInt())
            val saved = type == "save_scripts"
            val rerun = type == "run_saved"
            val batch = saved || rerun || params.has("codes")
            val rerunId: String?
            var updateTargets: Set<String>? = null
            var scopeTargets: Set<String>? = null
            var returnIds = false
            var replacing = false
            fun rejectLimit(code:String,current:Int,maximum:Int,unit:String):Boolean {
                if(current<=maximum)return false
                respond(error(code,JSONObject().put("stage","request").put("current",current).put("maximum",maximum).put("unit",unit)))
                return true
            }
            val sources = try {
                if (type == "execute_scripts" && params.has("return_ids")) returnIds = params.get("return_ids") as? Boolean ?: throw IllegalArgumentException("invalid return_ids")
                if (type == "execute_scripts" && params.has("target_ids")) {
                    val ids = params.getJSONArray("target_ids")
                    if(rejectLimit("target_limit",ids.length(),limits.effective(LimitField.TARGETS).toInt(),"objects"))return
                    val values = (0 until ids.length()).map { ids.get(it) as? String ?: error("invalid") }
                    require(values.all { it.matches(Regex("[A-Za-z0-9_-]{1,64}")) } && values.toSet().size == values.size)
                    scopeTargets = values.toSet()
                }
                rerunId = if (rerun) {
                    val mode = params.getString("mode")
                    if (mode == "update") {
                        require(params.keys().asSequence().toSet() == setOf("script_id", "mode", "target_ids"))
                        val targets = params.getJSONArray("target_ids"); require(targets.length()>=1)
                        if(rejectLimit("target_limit",targets.length(),minOf(16,limits.effective(LimitField.TARGETS).toInt()),"objects"))return
                        val list = (0 until targets.length()).map { targets.get(it) as? String ?: error("invalid") }
                        require(list.all { it.matches(Regex("[A-Za-z0-9_-]{1,64}")) } && list.toSet().size == list.size)
                        updateTargets = list.toSet()
                    } else { require(mode in setOf("append", "replace") && params.keys().asSequence().toSet() == setOf("script_id", "mode")); replacing = mode == "replace" }
                    params.getString("script_id")
                } else null
                if (rerun) {
                    val script = requireNotNull(handler.getScene().scripts.find { it.id == rerunId })
                    require(script.runs.size < ScriptRecords.MAX_RUNS)
                    listOf(script.revisions.last().source)
                } else if (batch) {
                    require(params.keys().asSequence().toSet() == setOf("codes") + (if (scopeTargets != null) setOf("target_ids") else emptySet()) + (if (type == "execute_scripts" && params.has("return_ids")) setOf("return_ids") else emptySet()))
                    val array = params.getJSONArray("codes"); require(array.length()>=1)
                    if(rejectLimit("batch_limit",array.length(),minOf(if(saved)ScriptLimits.SAVED_BATCH else ScriptLimits.BATCH,limits.effective(LimitField.BATCH).toInt()),"scripts"))return
                    (0 until array.length()).map { array.get(it) as? String ?: error("invalid") }
                } else {
                    require(params.keys().asSequence().toSet() == setOf("code") + (if (scopeTargets != null) setOf("target_ids") else emptySet()) + (if (type == "execute_scripts" && params.has("return_ids")) setOf("return_ids") else emptySet()))
                    listOf(params.get("code") as? String ?: error("invalid"))
                }.also { require(it.all { source -> source.isNotEmpty() }); if(rejectLimit("code_too_large",it.sumOf{source->source.toByteArray(Charsets.UTF_8).size},minOf(if(saved||rerun)8192 else ScriptRuntime.MAX_CODE_BYTES,(limits.effective(LimitField.CODE)*1024).toInt()),"bytes"))return }
            } catch (_: Exception) { respond(error("invalid_command")); return }
            val original = handler.getScene()
            val replaced = if (replacing) try { replaceTargets(original, requireNotNull(rerunId)) } catch (_: Exception) { respond(error("replace_conflict")); return } else null
            val snapshotScene = if (replaced == null) original else original.copy(objects = original.objects.filterNot { it.id in replaced })
            val snapshot = try { ScriptResultParser.snapshot(snapshotScene, scopeTargets, snapshotBudget(limits)) }
            catch (limit: ScriptResultParser.LimitExceeded) { respond(error("snapshot_too_large", JSONObject().put("stage", "snapshot").put("current", limit.current).put("maximum", limit.maximum).put("unit", limit.unit))); return }
            catch (_: Exception) { respond(error("invalid_scope")); return }
            if (sandbox.isRunning) { respond(error("sandbox_busy")); return }
            if (!developer.edit().putBoolean("script_in_flight", true).commit()) { developer.edit().putBoolean("remote_scripts_enabled", false).commit(); respond(error("sandbox_unavailable")); return }
            val resultLimit = resultBudget(limits)
            if (resultLimit < 65536) { developer.edit().remove("script_in_flight").commit(); respond(error("memory_budget", JSONObject().put("stage","result").put("current",65536).put("maximum",resultLimit).put("unit","bytes"))); return }
            val started = sandbox.start(sources, batch, snapshot, minOf(if (saved || rerun) ScriptLimits.SAVED_MESHES else ScriptLimits.MESHES, limits.effective(LimitField.MESHES).toInt()), runtimeHeap(limits), resultLimit, geometry, limits.effective(LimitField.SECONDS)*1000L) { drafts, failure, errorDetail ->
                val editor = developer.edit().remove("script_in_flight")
                if (failure != null && ScriptSafety.disables(failure)) editor.putBoolean("remote_scripts_enabled", false)
                editor.commit()
                if (!active || socket !== ws) return@start
                if (failure != null) {
                    lastScriptDiagnostic = JSONObject().put("status", "failed").put("error_code", failure)
                        .put("details", errorDetail ?: JSONObject().put("stage", "unknown"))
                    respond(error(failure, errorDetail)); return@start
                }
                if (System.currentTimeMillis() >= deadline || !developer.getBoolean("remote_scripts_enabled", false)) {
                    respond(error("expired")); return@start
                }
                var applyMs: Long? = null
                try {
                    val newMeshes = requireNotNull(drafts).changes.filterIsInstance<ScriptChange.Mesh>()
                    val peak = ScriptLimits.meshPeak(newMeshes.sumOf { it.draft.mesh.vertexCount.toLong() }, newMeshes.sumOf { it.draft.mesh.indexCount.toLong() })
                    val available = minOf(ScriptLimits.javaAvailable()/2, systemAvailable()/8)
                    if (peak > available) { respond(error("memory_budget", JSONObject().put("stage","apply").put("current",peak).put("maximum",available.coerceAtMost(100_000_000L)).put("unit","bytes"))); return@start }
                    val applyStart = android.os.SystemClock.elapsedRealtime()
                    val ids = handler.applyScriptChanges(original, requireNotNull(drafts).changes, if (saved) sources else null, rerunId, updateTargets, replaced, scopeTargets)
                    applyMs = (android.os.SystemClock.elapsedRealtime() - applyStart).coerceIn(0, ScriptLimits.HOST_MS)
                    val appliedScene = handler.getScene()
                    val appliedById = appliedScene.objects.associateBy { it.id }
                    val createdLive = if (saved || rerun) ids else ids.filter { it in appliedById }
                    val createdPreview = createdLive.take(ScriptLimits.ID_PREVIEW)
                    val updatedIds = original.objects.filter { obj -> appliedById[obj.id]?.let { it != obj } == true }.map { it.id }
                    val deletedIds = original.objects.filter { it.id !in appliedById }.map { it.id }
                    val output = if (batch) {
                        val reports = drafts.output as org.json.JSONArray
                        val byScript = List(sources.size) { org.json.JSONArray() }
                        val meshes = drafts.changes.filterIsInstance<ScriptChange.Mesh>()
                        val counts = IntArray(sources.size)
                        val previewSet = createdPreview.toSet(); val liveSet = createdLive.toSet()
                        meshes.forEachIndexed { index, mesh ->
                            val group = requireNotNull(mesh.group); val createdId = ids[index]
                            if (createdId in liveSet) counts[group]++
                            if (createdId in previewSet) byScript[group].put(createdId)
                        }
                        org.json.JSONArray().also { result -> sources.indices.forEach { index ->
                            result.put(JSONObject().put("index", index).put("created_ids", byScript[index]).put("created_count", counts[index]).put("output", reports.get(index)))
                        } }
                    } else drafts.output
                    try { refresh() } catch (renderFailure: Throwable) {
                        handler.rollbackLastEditIfSceneIs(appliedScene)
                        runCatching { refresh() }
                        throw IllegalStateException("Filament rejected staged scene", renderFailure)
                    }
                    val meshChanges = drafts.changes.filterIsInstance<ScriptChange.Mesh>()
                    lastScriptDiagnostic = JSONObject().put("status", "completed")
                        .put("execution_ms", drafts.executionMs ?: JSONObject.NULL).put("validation_ms", drafts.validationMs ?: JSONObject.NULL)
                        .put("apply_ms", applyMs).put("objects_changed", updatedIds.size).put("change_commands", drafts.changes.size).put("deleted_objects", deletedIds.size)
                        .put("created_meshes", meshChanges.size)
                        .put("created_vertices", meshChanges.sumOf { it.draft.mesh.vertices.size.toLong() })
                        .put("created_indices", meshChanges.sumOf { it.draft.mesh.indices.size.toLong() })
                    val result = JSONObject().put("created_ids", org.json.JSONArray(createdPreview)).put("created_count", createdLive.size).put("created_ids_truncated", createdPreview.size < createdLive.size).put("output", output)
                        .put("updated_count", updatedIds.size).put("deleted_count", deletedIds.size)
                    if (returnIds) {
                        result.put("updated_ids", org.json.JSONArray(updatedIds.take(ScriptLimits.ID_PREVIEW))).put("updated_ids_truncated", updatedIds.size > ScriptLimits.ID_PREVIEW)
                            .put("deleted_ids", org.json.JSONArray(deletedIds.take(ScriptLimits.ID_PREVIEW))).put("deleted_ids_truncated", deletedIds.size > ScriptLimits.ID_PREVIEW)
                    }
                    if (saved || rerun) result.put("script_ids", org.json.JSONArray(if (saved) handler.getScene().scripts.takeLast(sources.size).map { it.id } else listOf(rerunId)))
                    if (replaced != null) result.put("replaced_ids", org.json.JSONArray(replaced.sorted()))
                    respond(JSONObject().put("id", id).put("ok", true).put("result", result).toString())
                } catch (failure: IllegalArgumentException) {
                    val safeReasons = setOf("객체를 찾을 수 없습니다", "부모가 없거나 순환 또는 계층 깊이 제한을 초과합니다", "부모 변환의 역행렬을 구할 수 없습니다", "객체 변환의 크기가 0이거나 너무 작습니다", "shear가 생겨 위치·회전·크기로 정확히 표현할 수 없습니다", "unknown handle", "update_target_violation", "append_cannot_modify_existing", "scope_target_violation", "scene_mesh_limit", "mesh_limit")
                    val reason = failure.message?.takeIf { it in safeReasons } ?: "장면 변경 충돌 또는 적용 검증 실패"
                    val detail = ScriptErrorDetail("ValidationError", reason, "apply").json()
                        .put("execution_ms", drafts?.executionMs ?: JSONObject.NULL).put("validation_ms", drafts?.validationMs ?: JSONObject.NULL)
                        .put("apply_ms", applyMs ?: JSONObject.NULL)
                    lastScriptDiagnostic = JSONObject().put("status", "failed").put("error_code", "scene_conflict_or_invalid_result").put("details", detail)
                    respond(error("scene_conflict_or_invalid_result", detail))
                } catch (_: Exception) {
                    developer.edit().putBoolean("remote_scripts_enabled", false).commit()
                    val detail = ScriptErrorDetail("unknown", "적용을 완료하지 못했습니다", "apply").json()
                        .put("execution_ms", drafts?.executionMs ?: JSONObject.NULL).put("validation_ms", drafts?.validationMs ?: JSONObject.NULL)
                        .put("apply_ms", applyMs ?: JSONObject.NULL)
                    lastScriptDiagnostic = JSONObject().put("status", "failed").put("error_code", "operation_failed").put("details", detail)
                    respond(error("operation_failed", detail))
                }
            }
            if (!started) { developer.edit().remove("script_in_flight").commit(); respond(error("sandbox_busy")) }
            return
        }
        val command = try { parse(json) } catch (_: Exception) { respond(error("invalid_command")); return }
        fun run() {
            if (!active || socket !== ws || System.currentTimeMillis() >= deadline) { respond(error("expired")); return }
            try {
                val scene = handler.execute(command)
                if(command !is RemoteCommand.GetScene)refresh()
                if(scene.objects.size>1000){respond(error(if(command is RemoteCommand.GetScene)"scene_response_too_large" else "legacy_edit_applied_response_too_large"));return}
                val response=JSONObject().put("id", id).put("ok", true).put("scene", JSONObject(store.encodeRemote(scene))).toString()
                if(response.toByteArray(Charsets.UTF_8).size>30000){respond(error(if(command is RemoteCommand.GetScene)"scene_response_too_large" else "legacy_edit_applied_response_too_large"));return}
                respond(response)
            } catch (_: IllegalArgumentException) { respond(error("invalid_operation")) }
            catch (_: Exception) { respond(error("operation_failed")) }
        }
        run()
    }
    private fun parse(o: JSONObject): RemoteCommand {
        val type = o.getString("command")
        val p = o.getJSONObject("params")
        fun keys(expected: Set<String>) { require(p.keys().asSequence().toSet() == expected) }
        fun id(): String = p.getString("object_id").also { require(it.matches(Regex("[A-Za-z0-9_-]{1,64}"))) }
        fun vec(name: String): Vec3 {
            val a = p.getJSONArray(name); require(a.length() == 3)
            val v = (0..2).map { i -> (a.get(i) as? Number)?.toDouble()?.also { require(it.isFinite() && kotlin.math.abs(it) <= 1_000_000) } ?: error("number") }
            return Vec3(v[0], v[1], v[2])
        }
        require(o.keys().asSequence().toSet() == setOf("id", "deadline_ms", "command", "params"))
        return when (type) {
            "get_scene" -> { keys(emptySet()); RemoteCommand.GetScene }
            "create_object" -> { keys(setOf("primitive")); RemoteCommand.Create(Primitive.valueOf(p.getString("primitive"))) }
            "delete_object" -> { keys(setOf("object_id")); RemoteCommand.Delete(id()) }
            "set_transform" -> { keys(setOf("object_id", "position", "rotation", "scale")); RemoteCommand.Transform(id(), vec("position"), vec("rotation"), vec("scale")) }
            else -> error("unsupported")
        }
    }
}
