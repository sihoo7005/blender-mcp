package com.sihoo.blendermcp

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import kotlin.math.ln

class OriginPivotTest {
    private fun near(a:D3,b:D3){assertEquals(a.x,b.x,1e-8);assertEquals(a.y,b.y,1e-8);assertEquals(a.z,b.z,1e-8)}
    @Test fun resetPreservesGeometrySharedMeshAndChildren(){
        val mesh=TriangleMesh(listOf(Vec3(0.0,0.0,0.0),Vec3(2.0,0.0,0.0),Vec3(0.0,2.0,0.0)),listOf(0,1,2))
        val parent=SceneObject(id="p",primitive=Primitive.CUBE,rotation=Vec3(15.0,20.0,5.0),scale=Vec3(2.0,3.0,4.0))
        val obj=SceneObject(id="a",primitive=Primitive.MESH,meshId="m",parentId="p",rotation=Vec3(10.0,15.0,25.0),position=Vec3(1.0,2.0,3.0))
        val child=SceneObject(id="b",primitive=Primitive.CUBE,parentId="a",position=Vec3(2.0,3.0,4.0))
        val shared=obj.copy(id="shared",parentId=null)
        val scene=Scene(listOf(parent,obj,child,shared),mapOf("m" to mesh))
        val old=WorldTransforms.calculate(scene)
        val ctl=SceneController(scene)
        ctl.resetOrigin("a",OriginMode.CUSTOM,Vec3(1.0,2.0,3.0),100000)
        val next=ctl.getScene();val m=WorldTransforms.calculate(next)
        val shifted=next.meshes.getValue(next.objects[1].meshId!!)
        for(i in 0 until mesh.vertexCount){
            val a=mesh.vertices[i];val b=shifted.vertices[i]
            near(WorldTransforms.transform(old.getValue("a"),D3(a.x,a.y,a.z),1.0),WorldTransforms.transform(m.getValue("a"),D3(b.x,b.y,b.z),1.0))
        }
        for(i in 0..15)assertEquals(old.getValue("b")[i],m.getValue("b")[i],1e-8)
        near(D3(1.0,2.0,3.0),OriginPivot.center(next,setOf("a"),"a"))
        assertSame(mesh,next.meshes["m"]);assertEquals(shared,next.objects.last());ctl.undo();assertEquals(scene,ctl.getScene());ctl.redo();assertEquals(next,ctl.getScene())
    }
    @Test fun primitiveBottomAndPivotPersist(){
        val scene=Scene(listOf(SceneObject(id="a",primitive=Primitive.CUBE)))
        val next=OriginPivot.reset(scene,"a",OriginMode.BOTTOM,null,1000000)
        assertEquals(Primitive.MESH,next.objects.single().primitive)
        assertEquals(-.5,OriginPivot.origin(next,"a").y,1e-8)
        val pivot=next.copy(pivot=PivotSettings(PivotMode.CUSTOM,Vec3(2.0,3.0,4.0)))
        val stream=ByteArrayOutputStream();SceneBinary.write(pivot,stream)
        val bytes=stream.toByteArray();assertEquals(pivot,SceneBinary.read(ByteArrayInputStream(bytes),bytes.size.toLong()))
        assertEquals(pivot,SceneJson.decode(SceneJson.encode(pivot)))
        assertThrows(IllegalArgumentException::class.java){OriginPivot.reset(scene,"a",OriginMode.BOTTOM,null,0)}
    }
    @Test fun pivotsRotateAndScaleWithSharedOrIndividualCenters(){
        val scene=Scene(listOf(SceneObject(id="a",primitive=Primitive.CUBE,position=Vec3(2.0,0.0,0.0)),SceneObject(id="b",primitive=Primitive.CUBE,position=Vec3(4.0,0.0,0.0))))
        val ids=setOf("a","b")
        val custom=BatchTransform.transformWorld(scene,ids,2,GizmoMode.ROTATE,90.0,PivotSettings(PivotMode.CUSTOM))
        assertEquals(2.0,custom.objects[0].position.y,1e-8);assertEquals(4.0,custom.objects[1].position.y,1e-8)
        val active=BatchTransform.transformWorld(scene,ids,0,GizmoMode.SCALE,ln(2.0),PivotSettings(PivotMode.ACTIVE),"a")
        assertEquals(2.0,active.objects[0].position.x,1e-8);assertEquals(6.0,active.objects[1].position.x,1e-8)
        val individual=BatchTransform.transformWorld(scene,ids,2,GizmoMode.ROTATE,90.0,PivotSettings(PivotMode.INDIVIDUAL))
        scene.objects.zip(individual.objects).forEach{(a,b)->near(D3(a.position.x,a.position.y,a.position.z),D3(b.position.x,b.position.y,b.position.z))}
    }
    @Test fun flatAndNestedMeshCountChecksAgree()=runBlocking {
        for(vertices in listOf("[0,0,0,1,0,0,0,1,0]","[[0,0,0],[1,0,0],[0,1,0]]")){
            val e=assertThrows(ScriptLimitException::class.java){runBlocking{ScriptRuntime.executeSources(listOf("for(let i=0;i<2;i++)model.mesh('a',$vertices,[0,1,2]);"),"[]",false,meshLimit=1,geometry=RunGeometryLimits(1,3,3))}}
            assertEquals("mesh_count_limit",e.code)
        }
    }
}
