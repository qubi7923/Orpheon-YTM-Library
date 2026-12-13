package com.music.spotui.data.api

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.music.spotui.data.entity.SongsModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * ListenBrainz integration adapted to MetroOrpheon's existing Spotify/local playback model.
 * The personal token is encrypted with an Android Keystore AES-GCM key and never logged.
 */
object ListenBrainzScrobbler {
    private const val PREFS = "metroorpheon_listenbrainz"
    private const val TOKEN = "encrypted_token"
    private const val KEY_ALIAS = "metroorpheon.listenbrainz.token"
    private const val API = "https://api.listenbrainz.org/1"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var activeKey = ""
    private var activeTrack: SongsModel? = null
    private var accumulatedMs = 0L
    private var lastPositionMs = -1L
    private var scrobbled = false
    private var nowPlayingSentFor = ""

    fun isConnected(context: Context): Boolean = hasToken(context)

    private fun hasToken(context: Context): Boolean =
        !context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(TOKEN, null).isNullOrBlank()

    fun clearToken(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(TOKEN).apply()
        synchronized(lock) {
            activeKey = ""
            activeTrack = null
            accumulatedMs = 0L
            lastPositionMs = -1L
            scrobbled = false
            nowPlayingSentFor = ""
        }
    }

    fun saveToken(context: Context, token: String) {
        val clean = token.trim()
        require(clean.isNotBlank()) { "Token cannot be empty" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(clean.toByteArray(Charsets.UTF_8))
        val value = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(encrypted, Base64.NO_WRAP)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(TOKEN, value).apply()
    }

    suspend fun validateToken(token: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val connection = URL("$API/validate-token").openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "GET"
                connection.setRequestProperty("Authorization", "Token ${token.trim()}")
                connection.connectTimeout = 12_000
                connection.readTimeout = 12_000
                val body = (if (connection.responseCode in 200..299) connection.inputStream else connection.errorStream)
                    .bufferedReader().use { it.readText() }
                check(connection.responseCode in 200..299) { "ListenBrainz HTTP ${connection.responseCode}" }
                val json = JSONObject(body)
                check(json.optBoolean("valid")) { "Invalid ListenBrainz token" }
                json.optString("user_name").takeIf { it.isNotBlank() } ?: error("ListenBrainz did not return a username")
            } finally {
                connection.disconnect()
            }
        }
    }

    /** Called from both the Spotify Web Player state collector and the local/extension player. */
    fun onPlayback(song: SongsModel, isPlaying: Boolean, positionMs: Long, durationMs: Long) {
        if (song.isEpisode || song.title.isBlank() || song.singer.isBlank()) return
        val context = runCatching { com.music.spotui.di.Graph.app }.getOrNull() ?: return
        if (!hasToken(context)) return

        var sendNowPlaying = false
        var sendScrobble = false
        synchronized(lock) {
            val key = song.spotifyTrackId.ifBlank { "${song.title.lowercase()}|${song.singer.lowercase()}" }
            if (key != activeKey) {
                activeKey = key
                activeTrack = song
                accumulatedMs = 0L
                lastPositionMs = -1L
                scrobbled = false
                nowPlayingSentFor = ""
            } else {
                activeTrack = song
            }

            if (isPlaying) {
                if (lastPositionMs >= 0L) {
                    val delta = positionMs - lastPositionMs
                    if (delta in 1..5_000) accumulatedMs += delta
                }
                lastPositionMs = positionMs
                if (nowPlayingSentFor != key) {
                    nowPlayingSentFor = key
                    sendNowPlaying = true
                }
                val threshold = if (durationMs > 0L) minOf(240_000L, maxOf(30_000L, durationMs / 2L)) else 240_000L
                if (!scrobbled && accumulatedMs >= threshold) {
                    scrobbled = true
                    sendScrobble = true
                }
            } else {
                lastPositionMs = -1L
            }
        }

        if (sendNowPlaying) scope.launch { submit(context, song, "playing_now") }
        if (sendScrobble) scope.launch { submit(context, song, "single") }
    }

    private suspend fun submit(context: Context, song: SongsModel, listenType: String) {
        val token = readToken(context) ?: return
        runCatching {
            val metadata = JSONObject()
                .put("artist_name", song.singer)
                .put("track_name", song.title)
                .put("release_name", song.album)
                .put("additional_info", JSONObject()
                    .put("duration_ms", song.durationMs.coerceAtLeast(0))
                    .put("submission_client", "MetroOrpheon"))
            val listen = JSONObject().put("track_metadata", metadata)
            if (listenType == "single") listen.put("listened_at", System.currentTimeMillis() / 1000L)
            val payload = JSONObject()
                .put("listen_type", listenType)
                .put("payload", org.json.JSONArray().put(listen))
            val connection = URL("$API/submit-listens").openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.connectTimeout = 12_000
                connection.readTimeout = 12_000
                connection.setRequestProperty("Authorization", "Token $token")
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                val status = connection.responseCode
                val body = (if (status in 200..299) connection.inputStream else connection.errorStream)
                    .bufferedReader().use { it.readText() }
                check(status in 200..299) { "ListenBrainz HTTP $status: $body" }
                check(JSONObject(body).optString("status") == "ok") { "ListenBrainz rejected the listen" }
            } finally {
                connection.disconnect()
            }
        }
    }

    private fun readToken(context: Context): String? = runCatching {
        val stored = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(TOKEN, null) ?: return null
        val parts = stored.split(':', limit = 2)
        require(parts.size == 2)
        val iv = Base64.decode(parts[0], Base64.NO_WRAP)
        val encrypted = Base64.decode(parts[1], Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
        String(cipher.doFinal(encrypted), Charsets.UTF_8)
    }.getOrNull()

    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build())
        return generator.generateKey()
    }
}
