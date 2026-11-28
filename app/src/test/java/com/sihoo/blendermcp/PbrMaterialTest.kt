package com.sihoo.blendermcp

import org.junit.Assert.*
import org.junit.Test

class PbrMaterialTest {
    @Test fun legacySceneGetsDefaultsAndMaterialRoundTrips() {
        val old = """{"version":1,"objects":[{"id":"legacy","primitive":"CUBE","position":[0,0,0],"rotation":[0,0,0],"scale":[1,1,1]}]}"""
        val legacy = SceneJson.decode(old)
        assertEquals(PbrMaterial(), legacy.objects.single().material)
        val changed = legacy.copy(objects = legacy.objects.map { it.copy(material = PbrMaterial(Vec4(.1,.2,.3,.4),.6,.2,Vec3(2.0,1.0,0.0))) })
        assertEquals(changed, SceneJson.decode(SceneJson.encode(changed)))
    }
    @Test fun materialBoundsAndSelectionUndoRedo() {
        val c = SceneController(); c.create(Primitive.CUBE); val first = c.state.selected!!
        c.create(Primitive.SPHERE); val second = c.state.selected!!; c.toggleSelection(first)
        val value = PbrMaterial(Vec4(.2,.4,.6,.75),.3,.5,Vec3(1.0,2.0,3.0))
        c.setMaterial(c.state.selection, value)
        assertTrue(c.getScene().objects.all { it.material == value })
        c.undo(); assertTrue(c.getScene().objects.all { it.material == PbrMaterial() })
        c.redo(); assertTrue(c.getScene().objects.all { it.material == value })
        assertNotNull(second)
        assertThrows(IllegalArgumentException::class.java) { value.copy(metallic=1.1).validate() }
        assertThrows(IllegalArgumentException::class.java) { value.copy(baseColor=Vec4(0.0,Double.NaN,0.0,1.0)).validate() }
        assertThrows(IllegalArgumentException::class.java) { value.copy(emissive=Vec3(-1.0,0.0,0.0)).validate() }
    }
}
