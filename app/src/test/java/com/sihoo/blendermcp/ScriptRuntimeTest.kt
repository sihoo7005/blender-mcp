package com.sihoo.blendermcp

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ScriptRuntimeTest {
    @Test fun loopsAndMathProduceAtomicMeshBatch() = runBlocking {
        val code = """
            if (typeof fetch !== 'undefined' || typeof XMLHttpRequest !== 'undefined' ||
                typeof Java !== 'undefined' || typeof Packages !== 'undefined' ||
                typeof require !== 'undefined' || typeof std !== 'undefined' || typeof os !== 'undefined') {
                throw new Error('unexpected host binding');
            }
            const vertices = [];
            for (let i = 0; i < 3; i++) vertices.push([Math.cos(i*2*Math.PI/3), Math.sin(i*2*Math.PI/3), 0]);
            model.mesh('triangle', vertices, [0, 1, 2]);
        """.trimIndent()
        val drafts = ScriptResultParser.parseChanges(ScriptRuntime.execute(code)).changes.map { (it as ScriptChange.Mesh).draft }
        val controller = SceneController(); val before = controller.getScene()
        controller.createMeshBatch(before, drafts)
        assertEquals(3, controller.getScene().meshes.values.single().vertices.size)
        controller.undo(); assertEquals(before, controller.getScene())
    }
    @Test fun torusScriptProducesValidGeometry() = runBlocking {
        val code = """
            const vertices=[], indices=[], N=18, M=10, R=1.0, r=0.3;
            for(let i=0;i<N;i++) for(let j=0;j<M;j++) {
              const u=2*Math.PI*i/N, v=2*Math.PI*j/M;
              vertices.push([(R+r*Math.cos(v))*Math.cos(u), r*Math.sin(v), (R+r*Math.cos(v))*Math.sin(u)]);
            }
            for(let i=0;i<N;i++) for(let j=0;j<M;j++) {
              const a=i*M+j,b=((i+1)%N)*M+j,c=((i+1)%N)*M+(j+1)%M,d=i*M+(j+1)%M;
              indices.push(a,c,b,a,d,c);
            }
            model.mesh('Torus',vertices,indices);
        """.trimIndent()
        val draft = ScriptResultParser.parseChanges(ScriptRuntime.execute(code)).changes.map { (it as ScriptChange.Mesh).draft }.single()
        assertEquals(180, draft.mesh.vertices.size)
        assertEquals(1080, draft.mesh.indices.size)
        val geom = draft.mesh
        val a = geom.vertices[geom.indices[0]]; val b = geom.vertices[geom.indices[1]]; val c = geom.vertices[geom.indices[2]]
        val outwardX = (b.y-a.y)*(c.z-a.z)-(b.z-a.z)*(c.y-a.y)
        assertTrue(outwardX > 0.0)
        val controller = SceneController(); val before=controller.getScene()
        controller.createMeshBatch(before, listOf(draft))
        assertEquals(controller.getScene(), SceneJson.decode(SceneJson.encode(controller.getScene())))
        controller.undo(); assertEquals(before, controller.getScene())
    }
    @Test fun meshOriginCenterPreservesWorldGeometry() = runBlocking {
        val controller = SceneController()
        val before = controller.getScene()
        val source = "model.mesh('centered',[[4,2,3],[8,2,3],[4,6,3]],[0,1,2],{origin:'center'});"
        val changes = ScriptResultParser.parseChanges(ScriptRuntime.execute(source)).changes
        controller.applyScriptChanges(before, changes)
        val after = controller.getScene()
        val obj = after.objects.single()
        assertEquals(Vec3(6.0,4.0,3.0), obj.position)
        val points = after.meshes.getValue(requireNotNull(obj.meshId)).vertices
        assertEquals(Vec3(-2.0,-2.0,0.0), points[0])
        assertEquals(Vec3(2.0,-2.0,0.0), points[1])
        assertEquals(Vec3(-2.0,2.0,0.0), points[2])
        assertEquals(after, SceneJson.decode(SceneJson.encode(after)))
        controller.undo(); assertEquals(before, controller.getScene())
        controller.redo(); assertEquals(after, controller.getScene())
    }
    @Test fun originKeepDefaultAndBatchSnapshot() = runBlocking {
        val source = "model.mesh('legacy',[[4,2,3],[8,2,3],[4,6,3]],[0,1,2]);"
        val legacy = ScriptResultParser.parseChanges(ScriptRuntime.execute(source)).changes.single() as ScriptChange.Mesh
        assertNull(legacy.position)
        assertEquals(Vec3(4.0,2.0,3.0), legacy.draft.mesh.vertices.first())
        val keep = source.replace("[0,1,2]);", "[0,1,2],{origin:'keep'});")
        assertEquals(legacy, ScriptResultParser.parseChanges(ScriptRuntime.execute(keep)).changes.single())
        val centered = source.replace("[0,1,2]);", "[0,1,2],{origin:'center'});")
        val batch = ScriptResultParser.parseChanges(ScriptRuntime.executeSources(listOf(centered,
            "const p=model.list()[0].position;if(p[0]!==6||p[1]!==4||p[2]!==3)throw Error('pivot');"), "[]", true), 2)
        assertEquals(Vec3(6.0,4.0,3.0), (batch.changes.single() as ScriptChange.Mesh).position)
        assertThrows(Exception::class.java) { runBlocking { ScriptRuntime.execute(source.replace("[0,1,2]);", "[0,1,2],{origin:'invalid'});")) } }
        Unit
    }
    @Test fun malformedResultIsRejected() {
        assertThrows(Exception::class.java) { ScriptResultParser.parse("""[{"name":"x","vertices":[[0,0,0],[1,0,0],[0,1,0]],"indices":[0,1,2.5]}]""") }
        assertThrows(Exception::class.java) { ScriptResultParser.parse("[]") }
        assertThrows(Exception::class.java) { runBlocking { ScriptRuntime.execute("x".repeat(ScriptRuntime.MAX_CODE_BYTES + 1)) } }
    }
}
