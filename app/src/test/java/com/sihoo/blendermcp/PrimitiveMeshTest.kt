package com.sihoo.blendermcp

import org.junit.Assert.*
import org.junit.Test

class PrimitiveMeshTest {
    @Test fun meshesHaveValidIndicesAndOutwardFaces() {
        listOf(PrimitiveMesh.cube(), PrimitiveMesh.sphere()).forEach { mesh ->
            val v = mesh.vertices
            assertEquals(0, v.size % 6)
            assertEquals(0, mesh.indices.size % 3)
            assertTrue(mesh.indices.all { it.toInt() in 0 until v.size / 6 })
            mesh.indices.asList().chunked(3).forEach { triangle ->
                val a = triangle[0].toInt() * 6; val b = triangle[1].toInt() * 6; val c = triangle[2].toInt() * 6
                val ux = v[b] - v[a]; val uy = v[b+1] - v[a+1]; val uz = v[b+2] - v[a+2]
                val vx = v[c] - v[a]; val vy = v[c+1] - v[a+1]; val vz = v[c+2] - v[a+2]
                val dot = (uy*vz-uz*vy)*v[a+3] + (uz*vx-ux*vz)*v[a+4] + (ux*vy-uy*vx)*v[a+5]
                assertTrue("faces must not wind inward: $dot", dot >= -0.00001f)
            }
        }
    }
}
