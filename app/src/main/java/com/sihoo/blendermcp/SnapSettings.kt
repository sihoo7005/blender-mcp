package com.sihoo.blendermcp

import android.content.SharedPreferences
import java.math.BigDecimal

data class SnapSettings(val enabled: Boolean = false, val interval: String = "0.1") {
    init { require(validInterval(interval)) { "간격은 0보다 큰 십진수여야 합니다" } }
    companion object {
        fun validInterval(text: String): Boolean {
            if (text.length !in 1..32 || !text.matches(Regex("(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)"))) return false
            val number = text.toDoubleOrNull() ?: return false
            return number.isFinite() && number > 0.0
        }
    }
}

class SnapPreferences(private val prefs: SharedPreferences) {
    fun load(): SnapSettings {
        val interval = prefs.getString("interval", "0.1") ?: "0.1"
        return SnapSettings(prefs.getBoolean("enabled", false), interval.takeIf(SnapSettings::validInterval) ?: "0.1")
    }
    fun save(settings: SnapSettings) {
        check(prefs.edit().putBoolean("enabled", settings.enabled).putString("interval", settings.interval).commit())
    }
}

internal object PositionMath {
    fun nudge(value: Double, direction: Int): Double {
        require(value.isFinite() && direction in listOf(-1, 1))
        return BigDecimal.valueOf(value).add(BigDecimal.valueOf(direction.toLong()).movePointLeft(1)).toDouble()
    }
    fun drag(start: Vec3, axis: Int, delta: Double): Vec3 {
        require(axis in 0..2 && delta.isFinite())
        val original = when (axis) { 0 -> start.x; 1 -> start.y; else -> start.z }
        val moved = original + delta
        require(moved.isFinite())
        return when (axis) { 0 -> start.copy(x = moved); 1 -> start.copy(y = moved); else -> start.copy(z = moved) }
    }
}
