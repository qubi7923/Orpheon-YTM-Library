package com.music.spotui.data.preferences

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import app.myspoti.api.account.AccountProviders

/**
 * "Music account": the account provider the account's library and the first metadata provider use
 * (Spotify, YouTube Music, or none), one at a time. Spotify for an install from before, which only
 * had Spotify.
 */
object AccountProviderPref {
    private const val KEY = "account_provider"
    private fun prefs(c: Context) = c.getSharedPreferences("settings_prefs", Context.MODE_PRIVATE)

    var id by androidx.compose.runtime.mutableStateOf(initial(com.music.spotui.di.Graph.app))
        private set

    private fun initial(c: Context): String =
        AccountProviders.normalized(prefs(c).getString(KEY, null))

    fun set(c: Context, value: String) {
        val v = AccountProviders.normalized(value)
        if (v == id) return
        id = v
        prefs(c).edit().putString(KEY, v).apply()
        // The library, liked songs and playlist caches belong to the previous account/provider.
        com.music.spotui.data.api.Api.HomeCache.clear()
        com.music.spotui.di.YtmRuntime.startIfChosen()
    }
}
