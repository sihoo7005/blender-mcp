package com.sihoo.blendermcp

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class PerformanceRegressionTest {
    private fun reference(o:SceneObject):DoubleArray {
        fun rot(angle:Double,axis:Int):DoubleArray {
            val c=cos(Math.toRadians(angle));val s=sin(Math.toRadians(angle))
            val m=doubleArrayOf(1.0,0.0,0.0,0.0,0.0,1.0,0.0,0.0,0.0,0.0,1.0,0.0,0.0,0.0,0.0,1.0)
            val i=(axis+1)%3;val j=(axis+2)%3
            m[i*4+i]=c;m[j*4+j]=c;m[i*4+j]=s;m[j*4+i]=-s
            return m
        }
        val t=doubleArrayOf(1.0,0.0,0.0,0.0,0.0,1.0,0.0,0.0,0.0,0.0,1.0,0.0,o.position.x,o.position.y,o.position.z,1.0)
        val s=doubleArrayOf(o.scale.x,0.0,0.0,0.0,0.0,o.scale.y,0.0,0.0,0.0,0.0,o.scale.z,0.0,0.0,0.0,0.0,1.0)
        return listOf(rot(o.rotation.z,2),rot(o.rotation.y,1),rot(o.rotation.x,0),s).fold(t,WorldTransforms::multiply)
    }
    @Test fun directMatrixMatchesReference(){
        val random=kotlin.random.Random(18)
        val objects=(0 until 1000).map{
            SceneObject(id="a$it",primitive=Primitive.CUBE,position=Vec3(random.nextDouble(-100.0,100.0),2.0,3.0),rotation=Vec3(random.nextDouble(-720.0,720.0),random.nextDouble(-720.0,720.0),random.nextDouble(-720.0,720.0)),scale=Vec3(-2.0,0.1,3.0))
        }
        val matrices=WorldTransforms.calculate(Scene(objects))
        for(o in objects)assertArrayEquals(reference(o),matrices.getValue(o.id),1e-12)
    }
    @Test fun retainedCacheTracksUndoRedoAndDiscard(){
        val mesh=TriangleMesh(listOf(Vec3(),Vec3(1.0,0.0,0.0),Vec3(0.0,1.0,0.0)),listOf(0,1,2))
        val c=SceneController()
        assertEquals(0L,c.retainedMeshBytes())
        c.createMesh(mesh);assertEquals(mesh.packedBytes,c.retainedMeshBytes())
        c.undo();assertEquals(mesh.packedBytes,c.retainedMeshBytes())
        c.redo();assertEquals(mesh.packedBytes,c.retainedMeshBytes())
        c.undo();c.create(Primitive.CUBE);assertEquals(0L,c.retainedMeshBytes())
        c.restore(SceneController.State(Scene()),emptyList(),emptyList());assertEquals(0L,c.retainedMeshBytes())
    }
}
