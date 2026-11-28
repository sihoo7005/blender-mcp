package com.sihoo.blendermcp

/** Structural ceilings; device memory budgets may lower actual capacity. */
internal object ScriptLimits {
    const val MIB = 1024 * 1024
    const val CODE_BYTES = 64 * 1024
    const val SAVED_CODE_BYTES = 8192
    const val BATCH = 16
    const val SAVED_BATCH = 4
    const val MESHES = 512
    const val SAVED_MESHES = 16
    const val CHANGES = 4096
    const val VERTICES = 250_000
    const val INDICES = 1_500_000
    const val TARGETS = 4096
    const val SNAPSHOT = 16 * MIB
    const val RESULT = 64 * MIB
    const val QUICKJS = 128L * MIB
    const val EVALUATE_MS = 30_000L
    const val HOST_MS = 100_000L
    const val ID_PREVIEW = 16
    fun javaAvailable(): Long {
        val r = Runtime.getRuntime()
        return (r.maxMemory() - (r.totalMemory() - r.freeMemory())).coerceAtLeast(0)
    }
    fun snapshotBudget(available: Long = javaAvailable()) = (available / 8).coerceIn(0, SNAPSHOT.toLong()).toInt()
    fun resultBudget(available: Long = javaAvailable()) = (available / 6).coerceIn(0, RESULT.toLong()).toInt()
    fun runtimeBudget(systemAvailable: Long) = (systemAvailable / 8).coerceIn(16L * MIB, QUICKJS)
    fun meshPeak(vertices: Long, indices: Long): Long = vertices * 88 + indices * 8
}
