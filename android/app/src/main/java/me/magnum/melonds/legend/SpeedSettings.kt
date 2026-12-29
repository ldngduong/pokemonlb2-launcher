package me.magnum.melonds.legend

import android.content.Context
import androidx.core.content.edit
import androidx.preference.PreferenceManager

enum class FastForwardSpeed(
    val prefValue: String,
    val label: String,
) {
    SPEED_1_5X("1.5", "1.5×"),
    SPEED_2X("2", "2×"),
    SPEED_3X("3", "3×"),
    SPEED_4X("4", "4×"),
    /** No limit in both cores. */
    MAX("-1", "Max"),
}

object SpeedSettings {
    const val PREF_FAST_FORWARD_MULTIPLIER = "fast_forward_speed_multiplier"
    const val PREF_AUTO_FAST_FORWARD = "legend_auto_fast_forward"

    const val DEFAULT_AUTO_FAST_FORWARD = false

    fun ensureDefaults(context: Context) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        if (FastForwardSpeed.entries.none { it.prefValue == prefs.getString(PREF_FAST_FORWARD_MULTIPLIER, null) }) {
            setSpeed(context, FastForwardSpeed.SPEED_3X)
        }
    }

    fun getRawMultiplier(context: Context): String = getSelectedSpeed(context).prefValue

    fun getSelectedSpeed(context: Context): FastForwardSpeed {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val raw = prefs.getString(PREF_FAST_FORWARD_MULTIPLIER, null)
        return FastForwardSpeed.entries.firstOrNull { it.prefValue == raw }
            ?: FastForwardSpeed.SPEED_3X
    }

    fun getSpeedDisplayLabel(context: Context): String = getSelectedSpeed(context).label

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
