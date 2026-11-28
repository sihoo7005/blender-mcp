package com.sihoo.blendermcp

import android.content.SharedPreferences
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy

class SnapSettingsTest {
    @Test fun decimalNudgesPreserveGridAndArbitraryStart() {
        var value = 0.0
        repeat(1000) { value = PositionMath.nudge(value, 1) }
        assertEquals(100.0, value, 0.0)
        repeat(1000) { value = PositionMath.nudge(value, -1) }
        assertEquals(0.0, value, 0.0)
        assertEquals(-0.3, PositionMath.nudge(-0.2, -1), 0.0)
        val precise = 0.123456789
        assertEquals(precise, PositionMath.nudge(PositionMath.nudge(precise, 1), -1), 0.0)
    }
    @Test fun freeDragDoesNotQuantize() {
        val start = Vec3(-0.123456789, 1.23456789, -2.75)
        val free = PositionMath.drag(start, 0, .137)
        assertEquals(start.x + .137, free.x, 0.0)
        assertEquals(start.y, free.y, 0.0); assertEquals(start.z, free.z, 0.0)
    }
    @Test fun validateAndPersistSettings() {
        for (bad in listOf("", "0", "-0.1", "NaN", "Infinity", "1e999", ".", "1,2", "0." + "0".repeat(40)))
            assertFalse(bad, SnapSettings.validInterval(bad))
        for (good in listOf(".01", "0.05", "0.1", "0.25", "0.5", "1")) assertTrue(good, SnapSettings.validInterval(good))
        val map = mutableMapOf<String, Any?>()
        lateinit var editor: SharedPreferences.Editor
        editor = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { _, method, args ->
            when (method.name) {
                "putString", "putBoolean" -> { map[args[0] as String] = args[1]; editor }
                "commit" -> true
                else -> throw UnsupportedOperationException(method.name)
            }
        } as SharedPreferences.Editor
        val prefs = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "getString", "getBoolean" -> map[args[0]] ?: args[1]
                "edit" -> editor
                else -> throw UnsupportedOperationException(method.name)
            }
        } as SharedPreferences
        assertEquals(SnapSettings(), SnapPreferences(prefs).load())
        SnapPreferences(prefs).save(SnapSettings(true, "0.05"))
        assertEquals(SnapSettings(true, "0.05"), SnapPreferences(prefs).load())
        SnapPreferences(prefs).save(SnapSettings(false, "0.05"))
        assertEquals(SnapSettings(false, "0.05"), SnapPreferences(prefs).load())
        map["interval"] = "NaN"
        assertEquals(SnapSettings(false, "0.1"), SnapPreferences(prefs).load())
    }
    @Test fun doubleCoordinatesSurviveSceneAndRemoteEditing() {
        val c = SceneController(); c.create(Primitive.CUBE)
        val obj = c.getScene().objects.single()
        val precise = Vec3(.123456789123, -.987654321987, 0.0000000001)
        RemoteCommandHandler(c).execute(RemoteCommand.Transform(obj.id, precise, obj.rotation, obj.scale))
        assertEquals(precise, SceneJson.decode(SceneJson.encode(c.getScene())).objects.single().position)
        val snapped = PositionMath.drag(precise, 0, .13)
        c.setTransform(obj.id, snapped, obj.rotation, obj.scale)
        c.undo(); assertEquals(precise, c.getScene().objects.single().position)
        c.redo(); assertEquals(snapped, c.getScene().objects.single().position)
    }
}
