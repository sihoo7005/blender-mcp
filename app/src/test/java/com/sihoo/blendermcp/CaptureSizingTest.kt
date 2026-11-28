package com.sihoo.blendermcp

import org.junit.Assert.*
import org.junit.Test

class CaptureSizingTest {
    @Test fun preservesAspectAndBounds() {
        assertEquals(640 to 400, CaptureSizing.dimensions(1600, 1000))
        assertEquals(320 to 640, CaptureSizing.dimensions(400, 800))
        assertEquals(200 to 100, CaptureSizing.dimensions(200, 100))
        assertEquals(1 to 640, CaptureSizing.dimensions(1, 100000))
        assertThrows(IllegalArgumentException::class.java) { CaptureSizing.dimensions(0, 42) }
    }
}
