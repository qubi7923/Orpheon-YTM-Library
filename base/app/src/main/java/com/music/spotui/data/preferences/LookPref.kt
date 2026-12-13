package com.music.spotui.data.preferences

/*
 * MetroOrpheon uses the Immersive interface exclusively.
 */

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Kept for legacy code paths; the app always presents Immersive. */
enum class Look {
    CLASSIC, IMMERSIVE;

    companion object {
        fun of(name: String?): Look = IMMERSIVE
    }
}

object LookPref {
    private const val PREF = "settings_prefs"
    private const val KEY = "look"
    private const val KEY_CHOSEN = "look_chosen"
    private const val KEY_OFFERED = "look_offered"

    /** Existing installations are migrated to Immersive as soon as this preference is read. */
    var look by mutableStateOf(Look.IMMERSIVE)
        private set

    fun set(c: Context, value: Look) {
        look = Look.IMMERSIVE
        prefs(c).edit().putString(KEY, Look.IMMERSIVE.name).apply()
    }

    fun isChosen(c: Context): Boolean = prefs(c).getBoolean(KEY_CHOSEN, false)
    fun setChosen(c: Context) {
        prefs(c).edit().putBoolean(KEY_CHOSEN, true).putBoolean(KEY_OFFERED, true)
            .putString(KEY, Look.IMMERSIVE.name).apply()
        offered = true
    }

    var offered by mutableStateOf(prefs(com.music.spotui.di.Graph.app).getBoolean(KEY_OFFERED, false))
        private set
    fun isOffered(c: Context): Boolean = prefs(c).getBoolean(KEY_OFFERED, false)
    fun setOffered(c: Context) {
        prefs(c).edit().putBoolean(KEY_OFFERED, true).putString(KEY, Look.IMMERSIVE.name).apply()
        offered = true
    }
    fun clearOffered(c: Context) {
        prefs(c).edit().remove(KEY_OFFERED).apply()
        offered = false
    }

    private fun prefs(c: Context) = c.getSharedPreferences(PREF, Context.MODE_PRIVATE)
}
