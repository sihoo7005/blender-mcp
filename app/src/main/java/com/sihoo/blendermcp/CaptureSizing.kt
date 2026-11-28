package com.sihoo.blendermcp

internal object CaptureSizing {
    fun dimensions(width: Int, height: Int): Pair<Int, Int> {
        require(width > 0 && height > 0)
        val factor = minOf(1.0, 640.0 / maxOf(width, height))
        return (width * factor).toInt().coerceAtLeast(1) to (height * factor).toInt().coerceAtLeast(1)
    }
}
