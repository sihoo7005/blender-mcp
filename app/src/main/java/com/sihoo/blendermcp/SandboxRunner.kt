package com.sihoo.blendermcp

import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.ComponentName
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import org.json.JSONObject

/** Main-thread owner. A late result can never complete a newer or cancelled request. */
internal class SandboxRunner(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private var generation = 0
    private var connection: ServiceConnection? = null
    private var done: ((ScriptBatch?, String?, JSONObject?) -> Unit)? = null
    private var timeout: Runnable? = null
    private var waiting = false
    val isRunning get() = done != null

    fun start(sources: List<String>, batch: Boolean, snapshot: String, meshLimit: Int, runtimeHeap: Long, resultLimit: Int, geometry: RunGeometryLimits, executionMsLimit: Long, callback: (ScriptBatch?, String?, JSONObject?) -> Unit): Boolean {
        if (done != null || resultLimit < 1) return false
        if (sources.size !in 1..ScriptLimits.BATCH || sources.any { it.isEmpty() } || sources.sumOf { it.toByteArray(Charsets.UTF_8).size } > ScriptRuntime.MAX_CODE_BYTES) return false
        val id = ++generation
        done = callback; waiting = true
        var receiver: ScriptResultTransfer.Receiver? = null
        var ackTo: Messenger? = null
        val inputBytes = snapshot.toByteArray(Charsets.UTF_8)
        if (inputBytes.size !in 2..ScriptResultParser.MAX_SNAPSHOT_BYTES) {
            done = null; waiting = false; return false
        }
        val inputCount = ScriptResultTransfer.count(inputBytes.size)
        var inputSent = 0
        var inputAcked = 0
        var inputTo: Messenger? = null
        var inputAckDeadline: Runnable? = null
        var inputDeadline: Runnable? = null
        fun sendInputChunk() {
            val seq = inputSent++
            val start = seq * ScriptResultTransfer.CHUNK_BYTES
            requireNotNull(inputTo).send(Message.obtain().apply {
                what = ScriptResultTransfer.SNAPSHOT_CHUNK; arg1 = seq
                data = Bundle().apply { putByteArray("bytes", inputBytes.copyOfRange(start, minOf(inputBytes.size, start + ScriptResultTransfer.CHUNK_BYTES))) }
            })
        }
        fun finish(drafts: ScriptBatch?, error: String?, detail: JSONObject? = null) {
            if (id != generation || done == null) return
            val completion = done; done = null; waiting = false; receiver = null; ackTo = null
            inputAckDeadline?.let(main::removeCallbacks); inputDeadline?.let(main::removeCallbacks); inputTo = null
            timeout?.let(main::removeCallbacks); timeout = null
            connection?.let { runCatching { context.unbindService(it) } }; connection = null
            completion?.invoke(drafts, error, detail)
        }
        val reply = Messenger(Handler(Looper.getMainLooper()) { message ->
            if (id != generation || done == null || !waiting) return@Handler true
            if (message.what == ScriptResultTransfer.SNAPSHOT_ACK) {
                try {
                    require(message.arg1 == inputAcked && inputSent == inputAcked + 1 && inputAcked < inputCount)
                    inputAckDeadline?.let(main::removeCallbacks)
                    inputAcked++
                    if (inputAcked < inputCount) {
                        sendInputChunk()
                        inputAckDeadline = Runnable { finish(null, "sandbox_timeout") }.also { main.postDelayed(it, ScriptResultTransfer.ACK_TIMEOUT_MS) }
                    } else {
                        inputDeadline?.let(main::removeCallbacks); inputTo = null
                    }
                } catch (_: Exception) { finish(null, "sandbox_failure") }
                return@Handler true
            }
            if (inputAcked != inputCount) { finish(null, "sandbox_failure"); return@Handler true }
            if (message.what == ScriptResultTransfer.BEGIN || message.what == ScriptResultTransfer.CHUNK) {
                try {
                    if (message.what == ScriptResultTransfer.BEGIN) {
                        require(receiver == null)
                        ackTo = requireNotNull(message.replyTo)
                        require(message.data.getInt("size") in 1..resultLimit)
                        receiver = ScriptResultTransfer.Receiver(message.data.getInt("size"),
                            message.data.getInt("chunks"), requireNotNull(message.data.getByteArray("sha256")))
                    } else {
                        requireNotNull(receiver).append(message.arg1, requireNotNull(message.data.getByteArray("bytes")))
                        requireNotNull(ackTo).send(Message.obtain().apply {
                            what = ScriptResultTransfer.ACK; arg1 = message.arg1
                        })
                    }
                } catch (_: Exception) {
                    finish(null, "invalid_result", ScriptErrorDetail("ValidationError", "invalid_result_transfer", "validation").json())
                }
                return@Handler true
            }
            waiting = false
            val status = runCatching { message.data.getString("status") }.getOrNull()
            val detail = runCatching { message.data.getString("error_detail")?.let(::JSONObject) }.getOrNull()
            val executionMs = runCatching { message.data.getLong("execution_ms").coerceIn(0, ScriptLimits.EVALUATE_MS) }.getOrNull()
            if (message.what != 1 || status !in setOf("completed", "script_error", "invalid_result", "sandbox_failure", "change_limit", "mesh_count_limit", "vertex_limit", "index_limit")) {
                finish(null, "sandbox_failure")
            } else if (status != "completed") {
                val errorDetail = detail ?: ScriptErrorDetail("unknown", "격리 실행 실패",
                    if (status == "invalid_result") "validation" else "runtime").json()
                if (errorDetail.optString("stage") != "result" && !errorDetail.has("limit")) errorDetail.put("execution_ms", executionMs ?: JSONObject.NULL)
                finish(null, status, errorDetail)
            } else {
                val transfer = receiver
                val bytes = runCatching { requireNotNull(transfer).complete() }.getOrNull()
                receiver = null; ackTo = null
                if (bytes == null || transfer == null) {
                    finish(null, "invalid_result", ScriptErrorDetail("ValidationError", "incomplete_result_transfer", "validation").json())
                    return@Handler true
                }
                // Hash, decode and parse off the UI thread.
                Thread {
                    val validationStart = android.os.SystemClock.elapsedRealtime()
                    val parsed = runCatching { ScriptResultParser.parseChanges(transfer.verifiedText(bytes), if (batch) sources.size else null, meshLimit, geometry) }
                    val validationMs = (android.os.SystemClock.elapsedRealtime() - validationStart).coerceIn(0, ScriptLimits.EVALUATE_MS)
                    val failure = parsed.exceptionOrNull()
                    val validationDetail = when (failure) {
                        is ScriptValidationException -> ScriptErrorDetail("ValidationError", failure.safeCode, "validation",
                            objectIndex = failure.objectIndex, vertexIndex = failure.vertexIndex, indexIndex = failure.indexIndex).json()
                        null -> null
                        else -> ScriptErrorDetail("ValidationError", "메시 결과 검증 실패", "validation").json()
                    }
                    validationDetail?.put("execution_ms", executionMs ?: JSONObject.NULL)
                        ?.put("validation_ms", validationMs)
                    main.post {
                        if (parsed.isSuccess) finish(parsed.getOrThrow().copy(executionMs = executionMs, validationMs = validationMs), null)
                        else finish(null, if (failure is Exception) "invalid_result" else "sandbox_failure", validationDetail)
                    }
                }.start()
            }
            true
        })
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (id != generation || done == null || binder == null) { finish(null, "sandbox_unavailable"); return }
                val message = Message.obtain().apply {
                    what = ScriptResultTransfer.SNAPSHOT_BEGIN; replyTo = reply
                    data = Bundle().apply {
                        putStringArrayList("sources", ArrayList(sources)); putBoolean("batch", batch)
                        putInt("mesh_limit",meshLimit); putLong("runtime_heap",runtimeHeap); putInt("result_limit",resultLimit)
                        putInt("changes",geometry.changes); putInt("vertices",geometry.vertices); putInt("indices",geometry.indices); putLong("execution_limit_ms",executionMsLimit)
                        putInt("size", inputBytes.size); putInt("chunks", inputCount)
                        putByteArray("sha256", ScriptResultTransfer.hash(inputBytes))
                    }
                }
                try {
                    inputTo = Messenger(binder)
                    requireNotNull(inputTo).send(message)
                    sendInputChunk()
                    inputAckDeadline = Runnable { finish(null, "sandbox_timeout") }.also { main.postDelayed(it, ScriptResultTransfer.ACK_TIMEOUT_MS) }
                    inputDeadline = Runnable { finish(null, "sandbox_timeout") }.also { main.postDelayed(it, ScriptResultTransfer.TRANSFER_TIMEOUT_MS) }
                } catch (_: Exception) { finish(null, "sandbox_unavailable") }
            }
            override fun onServiceDisconnected(name: ComponentName?) { if (waiting) finish(null, "sandbox_terminated") }
            override fun onBindingDied(name: ComponentName?) { if (waiting) finish(null, "sandbox_terminated") }
            override fun onNullBinding(name: ComponentName?) { finish(null, "sandbox_unavailable") }
        }
        connection = conn
        val deadline = Runnable { finish(null, "sandbox_timeout") }; timeout = deadline
        main.postDelayed(deadline, ScriptLimits.HOST_MS)
        val bound = runCatching { context.bindService(Intent(context, ScriptSandboxService::class.java), conn, Context.BIND_AUTO_CREATE) }.getOrDefault(false)
        if (!bound) { connection = null; finish(null, "sandbox_unavailable") }
        return true
    }
    fun cancel() {
        if (done == null) return
        generation++
        val completion = done; done = null; waiting = false
        timeout?.let(main::removeCallbacks); timeout = null
        connection?.let { runCatching { context.unbindService(it) } }; connection = null
        completion?.invoke(null, "cancelled", null)
    }
}
