package com.sihoo.blendermcp

import kotlin.math.*

// Each vertex contains position followed by normal; the renderer packs tangent frames.
internal data class MeshData(val vertices: FloatArray, val indices: IntArray)
internal object PrimitiveMesh {
    private val cubeGeometry by lazy { makeCube() }
    private val sphereGeometry by lazy { makeSphere() }
    fun geometry(primitive: Primitive) = when (primitive) {
        Primitive.CUBE -> cubeGeometry
        Primitive.SPHERE -> sphereGeometry
        Primitive.MESH -> throw IllegalArgumentException("A mesh reference is required")
    }
    fun cube() = cubeGeometry.renderData()
    fun sphere() = sphereGeometry.renderData()

    private fun makeCube(): TriangleMesh {
        val vertices = mutableListOf<Vec3>(); val normals = mutableListOf<Vec3>(); val indices = mutableListOf<Int>()
        val faces = listOf(
            doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0), doubleArrayOf(-1.0, 0.0, 0.0, 0.0, 1.0, 0.0),
            doubleArrayOf(0.0, 1.0, 0.0, 1.0, 0.0, 0.0), doubleArrayOf(0.0, -1.0, 0.0, 1.0, 0.0, 0.0),
            doubleArrayOf(0.0, 0.0, 1.0, 1.0, 0.0, 0.0), doubleArrayOf(0.0, 0.0, -1.0, 1.0, 0.0, 0.0)
        )
        faces.forEachIndexed { face, f ->
            val nx=f[0]; val ny=f[1]; val nz=f[2]; val ux=f[3]; val uy=f[4]; val uz=f[5]
            val vx=ny*uz-nz*uy; val vy=nz*ux-nx*uz; val vz=nx*uy-ny*ux
            listOf(-1.0 to -1.0, 1.0 to -1.0, 1.0 to 1.0, -1.0 to 1.0).forEach { (a,b) ->
                vertices.add(Vec3((nx+a*ux+b*vx)*.5, (ny+a*uy+b*vy)*.5, (nz+a*uz+b*vz)*.5)); normals.add(Vec3(nx,ny,nz))
            }
            listOf(0,1,2,0,2,3).forEach { indices.add(face*4+it) }
        }
        return TriangleMesh(vertices, indices, normals)
    }

    private fun makeSphere(): TriangleMesh {
        val vertices = mutableListOf<Vec3>(); val normals = mutableListOf<Vec3>(); val indices = mutableListOf<Int>()
        val rows=16; val columns=24
        for (y in 0..rows) for (x in 0..columns) {
            val theta=PI*y/rows; val phi=2*PI*x/columns
            val nx=sin(theta)*cos(phi); val ny=cos(theta); val nz=sin(theta)*sin(phi)
            vertices.add(Vec3(nx*.5,ny*.5,nz*.5)); normals.add(Vec3(nx,ny,nz))
        }
        for (y in 0 until rows) for (x in 0 until columns) {
            val a=y*(columns+1)+x; val b=a+columns+1
            indices.addAll(listOf(a,a+1,b,a+1,b+1,b))
        }
        return TriangleMesh(vertices, indices, normals)
    }
}
