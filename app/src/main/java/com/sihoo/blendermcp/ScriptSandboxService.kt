package com.sihoo.blendermcp

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout

/** Single-use isolated process. Its main-thread watchdog kills even a stuck native evaluation. */
class ScriptSandboxService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var started = false
    private val acks = Channel<Int>(1)
    private val evaluateWatchdog = Runnable { Process.killProcess(Process.myPid()) }
    private val transferWatchdog = Runnable { Process.killProcess(Process.myPid()) }
    private var input: ScriptResultTransfer.Receiver? = null
    private var inputSources: List<String>? = null
    private var inputBatch = false
    private var meshLimit = ScriptLimits.MESHES
    private var runtimeHeap = ScriptLimits.QUICKJS
    private var resultLimit = ScriptLimits.RESULT
    private var geometry = RunGeometryLimits()
    private var executionMsLimit = ScriptLimits.EVALUATE_MS
    private var inputReply: Messenger? = null
    private var inputChunks = 0
    private var inputNext = 0
    private val messenger: Messenger by lazy { Messenger(Handler(Looper.getMainLooper()) { message ->
        try {
            when (message.what) {
                ScriptResultTransfer.ACK -> {
                    require(started)
                    require(acks.trySend(message.arg1).isSuccess)
                }
                ScriptResultTransfer.SNAPSHOT_BEGIN -> {
                    require(!started && input == null)
                    val reply = requireNotNull(message.replyTo)
                    val sources = requireNotNull(message.data.getStringArrayList("sources"))
                    val batch = message.data.getBoolean("batch")
                    require(sources.size in 1..ScriptLimits.BATCH && sources.none { it.isEmpty() } &&
                        sources.sumOf { it.toByteArray(Charsets.UTF_8).size } <= ScriptRuntime.MAX_CODE_BYTES && (batch || sources.size == 1))
                    meshLimit = message.data.getInt("mesh_limit")
                    runtimeHeap = message.data.getLong("runtime_heap")
                    resultLimit = minOf(message.data.getInt("result_limit"), ScriptLimits.resultBudget())
                    require(meshLimit in 1..ScriptLimits.MESHES && runtimeHeap in 16L*ScriptLimits.MIB..ScriptLimits.QUICKJS && resultLimit in 1..ScriptLimits.RESULT)
                    geometry = RunGeometryLimits(message.data.getInt("changes"),message.data.getInt("vertices"),message.data.getInt("indices"))
                    executionMsLimit = message.data.getLong("execution_limit_ms").also { require(it in 1000..ScriptLimits.EVALUATE_MS) }
                    val size = message.data.getInt("size")
                    require(size in 2..ScriptResultParser.MAX_SNAPSHOT_BYTES)
                    inputChunks = message.data.getInt("chunks")
                    input = ScriptResultTransfer.Receiver(size, inputChunks, requireNotNull(message.data.getByteArray("sha256")))
                    inputSources = sources; inputBatch = batch; inputReply = reply; inputNext = 0
                    main.postDelayed(transferWatchdog, ScriptResultTransfer.TRANSFER_TIMEOUT_MS)
                }
                ScriptResultTransfer.SNAPSHOT_CHUNK -> {
                    require(!started && message.arg1 == inputNext)
                    val receiver = requireNotNull(input)
                    receiver.append(message.arg1, requireNotNull(message.data.getByteArray("bytes")))
                    inputNext++
                    val reply = requireNotNull(inputReply)
                    reply.send(Message.obtain().apply { what = ScriptResultTransfer.SNAPSHOT_ACK; arg1 = message.arg1 })
                    if (inputNext == inputChunks) {
                        val bytes = receiver.complete()
                        val sources = requireNotNull(inputSources)
                        val batch = inputBatch
                        input = null; inputSources = null; inputReply = null
                        main.removeCallbacks(transferWatchdog)
                        started = true
                        runScript(sources, batch, reply) { receiver.verifiedText(bytes) }
                    }
                }
                else -> error("invalid snapshot transfer")
            }
        } catch (_: Exception) {
            Process.killProcess(Process.myPid())
        }
        true
    }) }
    private fun runScript(sources: List<String>, batch: Boolean, reply: Messenger, decodeSnapshot: () -> String) {
            val startedAt = android.os.SystemClock.elapsedRealtime()
            // This handler runs independently of the native evaluation thread.
            main.postDelayed(evaluateWatchdog, executionMsLimit)
            scope.launch {
                val result = runCatching { ScriptRuntime.executeSources(sources, decodeSnapshot(), batch, meshLimit, runtimeHeap, resultLimit, geometry) }
                val executionMs = (android.os.SystemClock.elapsedRealtime() - startedAt).coerceIn(0, ScriptLimits.EVALUATE_MS)
                main.removeCallbacks(evaluateWatchdog)
                main.postDelayed(transferWatchdog, ScriptResultTransfer.TRANSFER_TIMEOUT_MS)
                val failure = result.exceptionOrNull()
                if (failure == null) {
                    runCatching {
                        withTimeout(ScriptResultTransfer.TRANSFER_TIMEOUT_MS) {
                            val bytes = requireNotNull(result.getOrNull()).toByteArray(Charsets.UTF_8)
                            val count = ScriptResultTransfer.count(bytes.size)
                            reply.send(Message.obtain().apply {
                                what = ScriptResultTransfer.BEGIN
                                replyTo = messenger
                                data = Bundle().apply {
                                    putInt("size", bytes.size); putInt("chunks", count)
                                    putByteArray("sha256", ScriptResultTransfer.hash(bytes))
                                }
                            })
                            for (seq in 0 until count) {
                                val start = seq * ScriptResultTransfer.CHUNK_BYTES
                                val part = bytes.copyOfRange(start, minOf(bytes.size, start + ScriptResultTransfer.CHUNK_BYTES))
                                reply.send(Message.obtain().apply {
                                    what = ScriptResultTransfer.CHUNK; arg1 = seq
                                    data = Bundle().apply { putByteArray("bytes", part) }
                                })
                                require(withTimeout(ScriptResultTransfer.ACK_TIMEOUT_MS) { acks.receive() } == seq)
                            }
                            reply.send(Message.obtain().apply {
                                what = 1
                                data = Bundle().apply { putString("status", "completed"); putLong("execution_ms", executionMs) }
                            })
                        }
                    }
                } else {
                    runCatching {
                        reply.send(Message.obtain().apply {
                            what = 1
                            data = Bundle().apply {
                                putString("status", ScriptSafety.runtimeFailure(failure))
                                putLong("execution_ms", executionMs)
                                (failure as? ScriptLimitException)?.let { putString("error_detail", it.json().toString()) }
                                (failure as? ScriptReportedException)?.let { putString("error_detail", it.detail.json().toString()) }
                                (failure as? ScriptResultSizeException)?.let {
                                    putString("error_detail", org.json.JSONObject().put("stage", "result")
                                        .put("current", it.current).put("maximum", it.maximum)
                                        .put("unit", "bytes").toString())
                                }
                            }
                        })
                    }
                }
                main.removeCallbacks(transferWatchdog)
                main.postDelayed({ Process.killProcess(Process.myPid()) }, 250)
            }
    }
    override fun onBind(intent: Intent?): IBinder = messenger.binder
    override fun onDestroy() { super.onDestroy(); Process.killProcess(Process.myPid()) }
}
