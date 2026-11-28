package com.sihoo.blendermcp

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

/** Bounded byte transport; one chunk in flight, no partial result is usable. */
internal object ScriptResultTransfer {
    const val MAX_BYTES = ScriptLimits.RESULT
    const val CHUNK_BYTES = 128 * 1024
    const val BEGIN = 2
    const val CHUNK = 3
    const val ACK = 4
    const val SNAPSHOT_BEGIN = 5
    const val SNAPSHOT_CHUNK = 6
    const val SNAPSHOT_ACK = 7
    const val ACK_TIMEOUT_MS = 2000L
    const val TRANSFER_TIMEOUT_MS = 25000L
    fun count(size: Int): Int {
        require(size in 1..MAX_BYTES)
        return (size + CHUNK_BYTES - 1) / CHUNK_BYTES
    }
    fun hash(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
    fun decode(bytes: ByteArray): String = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes)).toString()

    class Receiver(size: Int, private val chunks: Int, hash: ByteArray) {
        init { require(chunks == count(size) && hash.size == 32) }
        private val expected = hash.copyOf()
        private val data = ByteArray(size)
        private var next = 0
        private var offset = 0
        private var ended = false
        fun append(seq: Int, bytes: ByteArray) {
            require(!ended && seq == next && next < chunks)
            require(bytes.size == minOf(CHUNK_BYTES, data.size - offset))
            bytes.copyInto(data, offset)
            offset += bytes.size
            next++
        }
        fun complete(): ByteArray {
            require(!ended && next == chunks && offset == data.size)
            ended = true
            return data
        }
        fun verifiedText(bytes: ByteArray): String {
            require(ended && bytes === data && MessageDigest.isEqual(expected, hash(bytes)))
            return decode(bytes)
        }
    }
}
