package com.sihoo.blendermcp

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest
import java.util.Base64

class ScriptUploadTest {
    private fun hash(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun frame(id: String, seq: Int, data: ByteArray) = JSONObject().put("id", id).put("kind", "script_upload_chunk").put("seq", seq).put("deadline_ms", 1000L).put("data", Base64.getEncoder().encodeToString(data))
    @Test fun longUtf8RequestIsVerifiedAndExecuted() = runBlocking {
        val code = "/*" + "가".repeat(3000) + "*/model.output(42);"
        assertTrue(code.toByteArray(Charsets.UTF_8).size > 8192)
        val data = JSONObject().put("code", code).toString().toByteArray(Charsets.UTF_8)
        val upload = ScriptUpload()
        data.asList().chunked(8192).forEachIndexed { i, chunk -> upload.append(frame("one", i, chunk.toByteArray()), 100) }
        val manifest = JSONObject().put("upload_size", data.size).put("chunks", (data.size+8191)/8192).put("sha256",hash(data))
        val params = upload.consume("one",1000L,manifest,100)
        assertEquals(code,params.getString("code"))
        assertEquals(42, JSONObject(ScriptRuntime.execute(params.getString("code"))).getInt("output"))
        assertThrows(IllegalArgumentException::class.java) { upload.consume("one",1000L,manifest,100) }
        Unit
    }
    @Test fun duplicateMissingCorruptionAndExpiryReject() {
        val data="hello".toByteArray(); val upload=ScriptUpload(); val manifest=JSONObject().put("upload_size",5).put("chunks",1).put("sha256",hash(data))
        upload.append(frame("a",0,data),100)
        assertThrows(IllegalArgumentException::class.java) { upload.append(frame("a",0,data),100) }
        assertThrows(IllegalArgumentException::class.java) { upload.consume("a",1000,manifest,100) }
        upload.append(frame("b",0,data),100)
        assertThrows(IllegalArgumentException::class.java) { upload.consume("b",1000,JSONObject(manifest.toString()).put("sha256","0".repeat(64)),100) }
        upload.append(frame("c",0,data),100); upload.expire(1000)
        assertThrows(IllegalArgumentException::class.java) { upload.consume("c",1000,manifest,1000) }
        upload.append(frame("d",0,data),100); upload.clear()
        assertThrows(IllegalArgumentException::class.java) { upload.consume("d",1000,manifest,100) }
    }
}
