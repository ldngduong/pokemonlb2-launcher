package me.magnum.melonds.legend

import android.content.Context
import androidx.core.content.edit
import androidx.preference.PreferenceManager

enum class FastForwardSpeed(
    val prefValue: String,
    val label: String,
) {
    SPEED_2X("2", "2x (120 FPS)"),
    SPEED_3X("3", "3x (180 FPS)"),
    SPEED_MAX("-1", "Max");

    companion object {
        fun fromPrefValue(value: String?): FastForwardSpeed? {
            return entries.firstOrNull { it.prefValue == value }
        }
    }
}

object SpeedSettings {
    const val PREF_FAST_FORWARD_MULTIPLIER = "fast_forward_speed_multiplier"
    const val PREF_AUTO_FAST_FORWARD = "legend_auto_fast_forward"

    const val DEFAULT_FAST_FORWARD_MULTIPLIER = "3"
    const val DEFAULT_AUTO_FAST_FORWARD = false

    fun ensureDefaults(context: Context) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        if (!prefs.contains(PREF_FAST_FORWARD_MULTIPLIER)) {
            prefs.edit {
                putString(PREF_FAST_FORWARD_MULTIPLIER, DEFAULT_FAST_FORWARD_MULTIPLIER)
            }
        }
    }

    fun getRawMultiplier(context: Context): String {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        return prefs.getString(PREF_FAST_FORWARD_MULTIPLIER, DEFAULT_FAST_FORWARD_MULTIPLIER)
            ?: DEFAULT_FAST_FORWARD_MULTIPLIER
    }

    fun getSelectedSpeed(context: Context): FastForwardSpeed? {
        return FastForwardSpeed.fromPrefValue(getRawMultiplier(context))
    }

    fun getSpeedDisplayLabel(context: Context): String {
        val raw = getRawMultiplier(context)
        return FastForwardSpeed.fromPrefValue(raw)?.label ?: when (raw) {
            "-1" -> "Max"
            else -> "${raw}x"
        }
    }

    fun setSpeed(context: Context, speed: FastForwardSpeed) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        prefs.edit {
            putString(PREF_FAST_FORWARD_MULTIPLIER, speed.prefValue)
        }
    }

    fun isAutoFastForwardEnabled(context: Context): Boolean {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        return prefs.getBoolean(PREF_AUTO_FAST_FORWARD, DEFAULT_AUTO_FAST_FORWARD)
    }

    fun setAutoFastForwardEnabled(context: Context, enabled: Boolean) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        prefs.edit {
            putBoolean(PREF_AUTO_FAST_FORWARD, enabled)
        }
    }
}
