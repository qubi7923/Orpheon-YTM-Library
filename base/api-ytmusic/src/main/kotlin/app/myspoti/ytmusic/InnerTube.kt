/* SPDX-License-Identifier: GPL-3.0-only
 *
 * The request shape (the WEB_REMIX client, the X-Origin and auth headers) follows InnerTune
 * (https://github.com/z-huang/InnerTune, GPL-3.0, innertube/.../InnerTube.kt). No API key is sent.
 */
package app.myspoti.ytmusic

import app.myspoti.api.account.SignedOut
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.add
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/**
 * The web app's own API (`music.youtube.com/youtubei/v1/…`) on the user's session: the cookies of
 * their sign-in ([cookies], read from the host's browser when asked) for music metadata and library
 * operations. Playback resolution additionally tries public Android player identity separately;
 * native Android requests do not reuse browser cookies or SAPISID auth.
 */
class InnerTube(
    private val http: OkHttpClient,
    private val cookies: suspend () -> String?,
    private val clientVersion: () -> String = { DEFAULT_CLIENT_VERSION },
    private val language: () -> String = { "en" },
    private val country: () -> String = { "US" },
    private val userAgent: String = DESKTOP_USER_AGENT,
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
    private val apiKey: () -> String? = { null },
) {
    private data class PlayerClient(
        val name: String,
        val version: String,
        val headerName: String,
        val userAgent: String,
        val origin: String? = null,
        val endpoint: String = Ytm.ORIGIN,
        val requiresAuth: Boolean = true,
        val apiKey: Boolean = false,
    )

    private fun webRemix() = PlayerClient("WEB_REMIX", clientVersion(), "67", userAgent, Ytm.ORIGIN)

    // The standard TV client is a separate fallback: unlike ANDROID_MUSIC it does not require
    // a signed-in music-client session, and can still return direct audio formats.
    // Standard YouTube Android player identity. This is NOT ANDROID_MUSIC: it uses the
    // public Android client context and must not inherit the browser's SAPISID cookies.
    private val android = PlayerClient(
        name = "ANDROID",
        version = "20.01.35",
        headerName = "3",
        userAgent = "com.google.android.youtube/20.01.35 (Linux; U; Android 15; en_US; 23030RAC7Y Build/AP3A.241005.015) gzip",
        endpoint = "https://www.youtube.com",
        requiresAuth = false,
        apiKey = true,
    )

    // The Android Music player profile still returns ordinary adaptive audio URLs for many
    // sessions where the newer WEB_REMIX player response only advertises SABR formats.
    private val androidMusic = PlayerClient(
        name = "ANDROID_MUSIC",
        version = "8.39.42",
        headerName = "21",
        userAgent = "com.google.android.apps.youtube.music/8.39.42 (Linux; U; Android 15; en_US; Pixel 9 Pro; Build/AP4A.250205.002) gzip",
    )

    private fun context(profile: PlayerClient = webRemix()) = buildJsonObject {
        putJsonObject("context") {
            putJsonObject("client") {
                put("clientName", profile.name)
                put("clientVersion", profile.version)
                put("hl", language())
                put("gl", country())
                if (profile.name == "ANDROID") {
                    put("androidSdkVersion", 35)
                    put("osName", "Android")
                    put("osVersion", "15")
                    put("platform", "MOBILE")
                    put("deviceMake", "Xiaomi")
                    put("deviceModel", "23030RAC7Y")
                }
            }
        }
    }

    suspend fun browse(browseId: String): JsonObject = post("browse", body { put("browseId", browseId) })

    /** The next page of a list, by the token its previous page gave. */
    suspend fun browseMore(token: String): JsonObject = post("browse", body { put("continuation", token) }, mapOf("ctoken" to token, "continuation" to token, "type" to "next"))

    suspend fun search(query: String): JsonObject = post("search", body { put("query", query) })

    /** The watch-next list of a song: its own row first (title, artists, album, length). */
    suspend fun next(videoId: String): JsonObject = post("next", body { put("videoId", videoId); put("isAudioOnly", true) })

    /** Requests an audio-only player response using a specific YouTube client profile. */
    private suspend fun player(videoId: String, profile: PlayerClient): JsonObject = post("player", body(profile) {
        put("videoId", videoId)
        put("contentCheckOk", true)
        put("racyCheckOk", true)
        put("isAudioOnly", true)
    }, profile = profile)

    /** Keeps WEB_REMIX available for callers that need its player metadata. */
    suspend fun player(videoId: String): JsonObject = player(videoId, webRemix())

    /** Resolves a direct audio URL using the Music and standard Android player identities. */
    suspend fun audioStream(videoId: String): YtmAudioStream {
        val failures = mutableListOf<String>()
        for (profile in listOf(androidMusic, webRemix(), android)) {
            // Try the authenticated Music client, the authenticated web Music client, then
            // the standard Android YouTube client. The latter is a distinct unauthenticated
            // player identity; never send it the WebView's cookies.
            val response = try {
                player(videoId, profile)
            } catch (e: IOException) {
                failures += "${profile.name}: ${e.message}"
                continue
            }
            val playability = response["playabilityStatus"]?.jsonObject
            val status = playability?.get("status")?.jsonPrimitive?.contentOrNull
            val reason = playability?.get("reason")?.jsonPrimitive?.contentOrNull
            if (status != null && status != "OK") {
                failures += "${profile.name}: ${reason ?: status}"
                continue
            }
            val formats = response["streamingData"]?.jsonObject
                ?.get("adaptiveFormats")?.jsonArray.orEmpty()
            val candidates = formats.mapNotNull { value ->
                val format = value.jsonObject
                val mime = format["mimeType"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                if (!mime.startsWith("audio/")) return@mapNotNull null
                val url = format["url"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                YtmAudioStream(
                    url = url,
                    mimeType = mime.substringBefore(';'),
                    bitrate = format["bitrate"]?.jsonPrimitive?.intOrNull ?: 0,
                    contentLength = format["contentLength"]?.jsonPrimitive?.longOrNull,
                    expiresAtEpochSeconds = Regex("[?&]expire=(\\d+)")
                        .find(url)?.groupValues?.getOrNull(1)?.toLongOrNull(),
                )
            }
            candidates.maxByOrNull { it.bitrate }?.let { return it }
            failures += "${profile.name}: no direct audio URL (SABR/cipher-only response)"
        }
        throw IOException(
            "YouTube Music could not resolve a direct audio URL: " +
                (failures.joinToString("; ").ifBlank { "ANDROID_MUSIC and WEB_REMIX returned no usable stream" }),
        )
    }

    /** Save or remove a song from the account's Liked Music collection. */
    suspend fun likeTrack(videoId: String): JsonObject =
        post("like/like", body { putJsonObject("target") { put("videoId", videoId) } })

    suspend fun unlikeTrack(videoId: String): JsonObject =
        post("like/removelike", body { putJsonObject("target") { put("videoId", videoId) } })

    /** Save or remove a playlist from the account's library. */
    suspend fun likePlaylist(playlistId: String): JsonObject =
        post("like/like", body { putJsonObject("target") { put("playlistId", playlistId.removePrefix("VL")) } })

    suspend fun unlikePlaylist(playlistId: String): JsonObject =
        post("like/removelike", body { putJsonObject("target") { put("playlistId", playlistId.removePrefix("VL")) } })

    suspend fun subscribeChannel(channelId: String): JsonObject =
        post("subscription/subscribe", body {
            putJsonArray("channelIds") { add(channelId) }
        })

    suspend fun unsubscribeChannel(channelId: String): JsonObject =
        post("subscription/unsubscribe", body {
            putJsonArray("channelIds") { add(channelId) }
        })

    suspend fun createPlaylist(title: String): String {
        val response = post("playlist/create", body {
            put("title", title.trim())
            put("privacyStatus", "PRIVATE")
        })
        return response["playlistId"]?.jsonPrimitive?.contentOrNull
            ?: throw IOException("${Ytm.PROVIDER}: playlist creation returned no playlist id")
    }

    suspend fun renamePlaylist(playlistId: String, title: String): JsonObject =
        editPlaylist(playlistId, buildJsonObject {
            put("action", "ACTION_SET_PLAYLIST_NAME")
            put("playlistName", title.trim())
        })

    suspend fun setPlaylistDescription(playlistId: String, description: String): JsonObject =
        editPlaylist(playlistId, buildJsonObject {
            put("action", "ACTION_SET_PLAYLIST_DESCRIPTION")
            put("playlistDescription", description.trim())
        })

    suspend fun addTrackToPlaylist(playlistId: String, videoId: String): JsonObject =
        editPlaylist(playlistId, buildJsonObject {
            put("action", "ACTION_ADD_VIDEO")
            put("addedVideoId", videoId)
        })

    suspend fun removeTrackFromPlaylist(playlistId: String, setVideoId: String, videoId: String): JsonObject =
        editPlaylist(playlistId, buildJsonObject {
            put("action", "ACTION_REMOVE_VIDEO")
            put("setVideoId", setVideoId)
            put("removedVideoId", videoId)
        })

    suspend fun moveTrackInPlaylist(playlistId: String, setVideoId: String, successorSetVideoId: String?): JsonObject =
        editPlaylist(playlistId, buildJsonObject {
            put("action", "ACTION_MOVE_VIDEO_BEFORE")
            put("setVideoId", setVideoId)
            put("movedSetVideoIdSuccessor", successorSetVideoId)
        })

    suspend fun deletePlaylist(playlistId: String): JsonObject =
        post("playlist/delete", body { put("playlistId", playlistId.removePrefix("VL")) })

    private suspend fun editPlaylist(playlistId: String, action: JsonObject): JsonObject {
        val response = post("browse/edit_playlist", body {
            put("playlistId", playlistId.removePrefix("VL"))
            putJsonArray("actions") { add(action) }
        })
        val status = response["status"]?.jsonPrimitive?.contentOrNull
        if (status != null && status != "STATUS_SUCCEEDED") {
            throw IOException("${Ytm.PROVIDER}: playlist edit was rejected")
        }
        return response
    }

    private inline fun body(
        profile: PlayerClient = webRemix(),
        fill: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit,
    ): JsonObject {
        val base = context(profile)
        return buildJsonObject { base.forEach { (k, v) -> put(k, v) }; fill() }
    }

    private suspend fun post(
        endpoint: String,
        body: JsonObject,
        query: Map<String, String> = emptyMap(),
        profile: PlayerClient = webRemix(),
    ): JsonObject {
        val cookie = if (profile.requiresAuth) cookies() else null
        val sapisid = if (profile.requiresAuth) Ytm.sapisid(cookie) ?: throw SignedOut(Ytm.PROVIDER) else null
        val request = Request.Builder()
            .url("${profile.endpoint}/youtubei/v1/$endpoint".toHttpUrl().newBuilder().addQueryParameter("prettyPrint", "false")
                .apply { if (profile.apiKey) apiKey()?.takeIf { it.isNotBlank() }?.let { addQueryParameter("key", it) } }
                .apply { query.forEach { (k, v) -> addQueryParameter(k, v) } }.build())
            .post(body.toString().toRequestBody(JSON))
            .header("User-Agent", profile.userAgent)
            .header("X-Goog-AuthUser", "0")
            .header("X-YouTube-Client-Name", profile.headerName)
            .header("X-YouTube-Client-Version", profile.version)
            .apply {
                if (cookie != null && sapisid != null) {
                    header("Cookie", cookie)
                    header("Authorization", Ytm.authorization(sapisid, nowSeconds(), profile.origin ?: Ytm.ORIGIN))
                }
            }
            .apply {
                // Browser clients need their site origin; native Android clients must not send it.
                profile.origin?.let { origin ->
                    header("Origin", origin)
                    header("X-Origin", origin)
                    header("Referer", "$origin/")
                }
            }
            .build()
        return withContext(Dispatchers.IO) {
            http.newCall(request).execute().use { r ->
                if (r.code == 401 || r.code == 403) throw SignedOut(Ytm.PROVIDER)
                if (!r.isSuccessful) {
                    // Preserve a short server diagnostic for player failures (e.g. which client
                    // context field YouTube rejected); never log request headers or cookies.
                    val diagnostic = r.body?.string()?.take(600).orEmpty()
                    throw IOException("${Ytm.PROVIDER}: $endpoint answered ${r.code}" +
                        if (diagnostic.isBlank()) "" else ": $diagnostic")
                }
                val text = r.body.string()
                runCatching { json.parseToJsonElement(text).jsonObject }.getOrElse { throw IOException("${Ytm.PROVIDER}: $endpoint answer is not JSON") }
            }
        }
    }

    companion object {
        /** The web app's version when the page has not said its own yet (it answers older ones too). */
        const val DEFAULT_CLIENT_VERSION = "1.20251103.01.00"
        /** WEB_REMIX's number in the client-name header. */
        private const val CLIENT_NAME_NUMBER = "67"
        const val DESKTOP_USER_AGENT = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36"
        private val JSON = "application/json".toMediaType()
        private val json = Json { ignoreUnknownKeys = true }
    }
}
