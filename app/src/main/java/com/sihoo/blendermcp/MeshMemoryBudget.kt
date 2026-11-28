package com.sihoo.blendermcp

internal data class MeshMemorySnapshot(val javaAvailable: Long, val systemAvailable: Long) {
    val operationBytes: Long get() = minOf(javaAvailable * 55 / 100, systemAvailable * 12 / 100)
    val retainedMeshBytes: Long get() = minOf(javaAvailable * 30 / 100, systemAvailable * 6 / 100)
}

internal object MeshMemoryBudget {
    private const val FIXED_MARGIN = 16L * 1024 * 1024

    fun requiredPeakBytes(fileBytes: Long, vertices: Long, indices: Long): Long {
        require(fileBytes in 0..GlbImporter.MAX_FILE_BYTES.toLong() && vertices in 0..GlbImporter.MAX_VERTICES.toLong() && indices in 0..GlbImporter.MAX_INDICES.toLong())
        // ByteArrayOutputStream growth/copy, double-precision packed source, generated-normal scratch and Filament buffers.
        return Math.addExact(FIXED_MARGIN, Math.addExact(Math.multiplyExact(fileBytes, 3),
            Math.addExact(Math.multiplyExact(vertices, 88), Math.multiplyExact(indices, 8))))
    }

    fun requireFits(snapshot: MeshMemorySnapshot, fileBytes: Long, vertices: Long, indices: Long) {
        require(requiredPeakBytes(fileBytes, vertices, indices) <= snapshot.operationBytes) { "메모리 예산에 맞지 않아 GLB 가져오기를 중단했습니다" }
    }

    fun requiredPackedReadBytes(fileBytes: Long): Long {
        require(fileBytes in 1..SceneBinary.MAX_BYTES)
        return Math.addExact(FIXED_MARGIN, Math.multiplyExact(fileBytes, 2))
    }

    fun requirePackedReadFits(snapshot: MeshMemorySnapshot, fileBytes: Long) {
        require(requiredPackedReadBytes(fileBytes) <= snapshot.operationBytes) { "장면 복원이 현재 메모리 예산을 초과합니다. 저장 파일은 보존됩니다." }
    }
}
