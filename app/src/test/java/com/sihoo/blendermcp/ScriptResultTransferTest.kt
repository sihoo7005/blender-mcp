package com.sihoo.blendermcp

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ScriptResultTransferTest {
    private fun receiver(bytes: ByteArray) = ScriptResultTransfer.Receiver(bytes.size,
        ScriptResultTransfer.count(bytes.size), ScriptResultTransfer.hash(bytes))
    private fun feed(r: ScriptResultTransfer.Receiver, bytes: ByteArray) {
        for (i in 0 until ScriptResultTransfer.count(bytes.size)) {
            val start = i * ScriptResultTransfer.CHUNK_BYTES
            r.append(i, bytes.copyOfRange(start, minOf(bytes.size, start + ScriptResultTransfer.CHUNK_BYTES)))
        }
    }
    @Test fun fullSixteenMiBAndUtf8BoundaryRoundTrip() {
        val size = 16 * 1024 * 1024
        val bytes = ByteArray(size) { 65 }
        val crossing = "가".toByteArray(Charsets.UTF_8)
        crossing.copyInto(bytes, ScriptResultTransfer.CHUNK_BYTES - 1)
        assertEquals(128, ScriptResultTransfer.count(size))
        val r = receiver(bytes)
        feed(r, bytes)
        val result = r.complete()
        assertArrayEquals(bytes, result)
        assertEquals(String(bytes, Charsets.UTF_8), r.verifiedText(result))
        assertThrows(IllegalArgumentException::class.java) { ScriptResultTransfer.count(ScriptResultTransfer.MAX_BYTES + 1) }
        assertThrows(IllegalArgumentException::class.java) { r.complete() }
    }
    @Test fun incompleteDuplicateWrongLengthAndCorruptReject() {
        val bytes = ByteArray(ScriptResultTransfer.CHUNK_BYTES + 1) { 65 }
        val r = receiver(bytes)
        assertThrows(IllegalArgumentException::class.java) { r.complete() }
        assertThrows(IllegalArgumentException::class.java) { r.append(1, byteArrayOf(65)) }
        assertThrows(IllegalArgumentException::class.java) { r.append(0, byteArrayOf(65)) }
        r.append(0, bytes.copyOfRange(0,ScriptResultTransfer.CHUNK_BYTES))
        assertThrows(IllegalArgumentException::class.java) { r.append(0, bytes.copyOfRange(0,ScriptResultTransfer.CHUNK_BYTES)) }
        r.append(1, byteArrayOf(66))
        val result = r.complete()
        assertThrows(IllegalArgumentException::class.java) { r.verifiedText(result) }
        val invalid = byteArrayOf(0xc3.toByte())
        val u = receiver(invalid); feed(u, invalid)
        assertThrows(Exception::class.java) { u.verifiedText(u.complete()) }
        assertThrows(IllegalArgumentException::class.java) { ScriptResultTransfer.Receiver(ScriptResultTransfer.CHUNK_BYTES + 1,1,ByteArray(32)) }
    }
    @Test fun meshAboveOldLimitParsesAndAppliesAtomically() = runBlocking {
        val source = """
            const v=[], f=[];
            for(let i=0;i<1800;i++){
              const j=v.length,x=i*.01234567;
              v.push([x,0,0],[x+.005,0,0],[x,.005,0]); f.push(j,j+1,j+2);
            }
            model.mesh('dense',v,f,{origin:'center'});
        """.trimIndent()
        val output = ScriptRuntime.execute(source)
        val bytes = output.toByteArray(Charsets.UTF_8)
        assertTrue(bytes.size > 65536)
        val r=receiver(bytes); feed(r,bytes)
        val parsed = ScriptResultParser.parseChanges(r.verifiedText(r.complete()))
        val c=SceneController(); val before=c.getScene()
        c.applyScriptChanges(before,parsed.changes)
        assertEquals(5400,c.getScene().meshes.values.single().vertices.size)
        c.undo(); assertEquals(before,c.getScene())
    }
}
