package com.sihoo.blendermcp

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.Base64
import org.json.JSONObject

/** Bound to one authenticated WebSocket; only a verified complete payload can be consumed. */
internal class ScriptUpload {
    companion object { const val MAX_BYTES = 512 * 1024; const val CHUNK_BYTES = 8192 }
    private data class Pending(val deadline: Long, val bytes: ByteArrayOutputStream = ByteArrayOutputStream(), var seq: Int = 0)
    private val pending = mutableMapOf<String, Pending>()
    fun clear() = pending.clear()
    fun expire(now: Long): List<String> {
        val expired = pending.filterValues { it.deadline <= now }.keys.toList()
        expired.forEach(pending::remove)
        return expired
    }
    fun has(id: String) = pending.containsKey(id)
    fun discard(id: String) { pending.remove(id) }
    fun append(frame: JSONObject, now: Long) {
        val id = frame.getString("id")
        try {
            require(frame.keys().asSequence().toSet() == setOf("id", "kind", "seq", "data", "deadline_ms"))
            val deadline = frame.getLong("deadline_ms")
            require(deadline > now && deadline <= now + 120_000)
            val seq = frame.get("seq") as? Int ?: error("invalid sequence")
            val item = pending[id] ?: run {
                require(seq == 0 && pending.size < 2)
                Pending(deadline).also { pending[id] = it }
            }
            require(item.deadline == deadline && seq == item.seq && seq < MAX_BYTES / CHUNK_BYTES)
            val text = frame.get("data") as? String ?: error("invalid data")
            require(text.length <= 10924)
            val bytes = Base64.getDecoder().decode(text)
            require(bytes.isNotEmpty() && bytes.size <= CHUNK_BYTES && item.bytes.size() + bytes.size <= MAX_BYTES)
            item.bytes.write(bytes); item.seq++
        } catch (failure: Exception) {
            pending.remove(id)
            throw IllegalArgumentException("invalid_upload", failure)
        }
    }
    fun consume(id: String, deadline: Long, manifest: JSONObject, now: Long): JSONObject {
        val item = pending.remove(id) ?: throw IllegalArgumentException("missing_upload")
        require(item.deadline == deadline && deadline > now)
        require(manifest.keys().asSequence().toSet() == setOf("upload_size", "chunks", "sha256"))
        val data = item.bytes.toByteArray()
        val hash = manifest.get("sha256") as? String ?: error("invalid hash")
        require(hash.matches(Regex("[a-f0-9]{64}")) && manifest.get("upload_size") == data.size && manifest.get("chunks") == item.seq)
        val actual = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it.toInt() and 255) }
        require(MessageDigest.isEqual(actual.toByteArray(Charsets.US_ASCII), hash.toByteArray(Charsets.US_ASCII)))
        val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data)).toString()
        return JSONObject(text)
    }
}
