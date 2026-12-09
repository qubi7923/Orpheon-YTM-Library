package com.music.spotui.data.catalog

import android.content.Context
import app.myspoti.catalog.ApiProvider
import app.myspoti.catalog.HttpFetch
import app.myspoti.catalog.ItemUri
import app.myspoti.catalog.Match
import app.myspoti.catalog.MetadataApi
import app.myspoti.catalog.MetadataProvider
import app.myspoti.catalog.ProviderChain
import app.myspoti.catalog.SCRIPTS_BASE_URL
import app.myspoti.catalog.ScriptProvider
import app.myspoti.catalog.ScriptSet
import app.myspoti.catalog.ScriptStore
import app.myspoti.catalog.ScriptUpdater
import app.myspoti.catalog.ScriptVerifier
import app.myspoti.catalog.ScriptsSchedule
import app.myspoti.catalog.UpdateResult
import app.myspoti.catalog.accountlessProviders
import app.myspoti.catalog.chainOf
import app.myspoti.catalog.scriptsPublicKey
import app.myspoti.catalog.scriptsUrlAllowed
import app.myspoti.host.android.Logbook
import app.myspoti.host.android.MyspotiRuntime
import com.music.spotui.di.Graph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.Locale

/**
 * The app's metadata catalog ([app.myspoti.catalog]): the providers in the user's order ([MetadataPref]), Spotify
 * among them while an account is signed in (through its own session, [ApiProvider]), behind the contract the UI
 * already reads ([MetadataApi] over Spotify's own implementation). It also keeps the downloaded metadata scripts up to
 * date ([ScriptUpdater]: once a day, sooner after a failure, never with the data saver on or on a metered network
 * where Android restricts background data) and finds the Spotify id of an item from another provider.
 */
object CatalogRuntime {
    /** A generic name with a contact, as MusicBrainz asks; nothing about the user. */
    const val USER_AGENT = "NewMyspoti/0.1 (https://github.com/kota-zo/myspoti)"

    /** The url of a song of another provider in the UI's lists ([com.music.spotui.data.entity.SongsModel.url]). */
    const val PLAY_PREFIX = "catalog:"

    /** How long after the start the first look for new scripts waits (the start has more urgent work). */
    private const val FIRST_CHECK_MS = 45_000L
    /** How often a long-running app asks itself whether the scripts are due. */
    private const val CHECK_EVERY_MS = 6 * 3_600_000L

    private const val PREF = "catalog_scripts"
    private const val LAST_AT = "last_at"
    private const val FAILURES = "failures"
    private const val LAST_RESULT = "last_result"
    private const val BASE_URL = "base_url"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val updating = Mutex()
    private fun prefs() = Graph.app.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    private val verifier by lazy { ScriptVerifier(scriptsPublicKey()) }
    private val store by lazy { ScriptStore(File(Graph.app.filesDir, "catalog/scripts"), verifier) }

    /** The verified downloaded set in use; null: the bundled scripts. Read from storage once, off the main thread. */
    @Volatile private var scripts: ScriptSet? = null

    private class Made(val version: Int, val providers: Map<String, MetadataProvider>)
    private class Built(val key: String, val chain: ProviderChain)
    @Volatile private var made: Made? = null
    @Volatile private var built: Built? = null

    /** Once, after [MyspotiRuntime.start]: the UI reads its music through the catalog from then on. */
    fun install() {
        val metadata = MetadataApi(MyspotiRuntime.base, ::chain)
        MyspotiRuntime.useApi(YtmLibraryApi(metadata) {
            com.music.spotui.di.YtmRuntime.takeIf { it.chosen && it.signedIn }?.account
        })
        scope.launch {
            scripts = runCatching { store.load() }.getOrNull()
            delay(FIRST_CHECK_MS)
            while (true) {
                runCatching { updateIfDue() }
                delay(CHECK_EVERY_MS)
            }
        }
    }

    /** No streaming service account is ever signed in for metadata. */
    fun signedIn(): Boolean = false

    private fun country(): String = Locale.getDefault().country.takeIf { it.length == 2 } ?: "US"

    private fun providers(set: ScriptSet?): Map<String, MetadataProvider> {
        val v = set?.version ?: 0
        made?.takeIf { it.version == v }?.let { return it.providers }
        return accountlessProviders(MyspotiRuntime.apiHttp, USER_AGENT, country(), set).also { made = Made(v, it) }
    }

    /** The chain in the user's order now; made again when the order, the sign-in or the scripts change. */
    fun chain(): ProviderChain {
        val set = scripts
        // YouTube Music's session, first while signed in (in place of its accountless script).
        val withYtm = com.music.spotui.di.YtmRuntime.chosen && com.music.spotui.di.YtmRuntime.signedIn && "ytmusic" !in MetadataPref.off
        val key = "${MetadataPref.version}|$withYtm|${set?.version ?: 0}"
        built?.takeIf { it.key == key }?.let { return it.chain }
        synchronized(this) {
            built?.takeIf { it.key == key }?.let { return it.chain }
            val order = MetadataPref.enabledOrder().let { if (withYtm) listOf("ytmusic") + (it - "ytmusic") else it }
            val account: MetadataProvider? = if (withYtm) com.music.spotui.di.YtmRuntime.metadata else null
            val all = providers(set)
            val chain = ProviderChain(chainOf(all, order, account))
            built = Built(key, chain)
            return chain
        }
    }

    /**
     * The id a catalog track goes by in the player, the downloads and the extensions' hooks:
     * `<provider>.<id>` ("deezer.3135556"), for the track [uri] ("deezer:track:3135556").
     */
    fun keyOf(uri: String): String? = runCatching { ItemUri.parse(uri) }.getOrNull()
        ?.takeIf { it.kind == "track" && it.provider in MetadataOrder.ALL }?.let { "${it.provider}.${it.id}" }

    /** The track uri of a [keyOf] key; null for any other id (a Spotify id an earlier version saved). */
    fun uriOfKey(key: String): String? {
        val provider = key.substringBefore('.', "")
        return if (provider in MetadataOrder.ALL) "$provider:track:${key.substringAfter('.')}" else null
    }

    /** Whether [uri] is an item of another provider than Spotify ("deezer:track:…"). */
    fun isCatalogUri(uri: String): Boolean =
        !uri.startsWith("${MetadataOrder.SPOTIFY}:") && runCatching { ItemUri.parse(uri) }.getOrNull()?.provider in MetadataOrder.ALL

    // ── Script updates ──

    /** Debug builds: where the scripts are fetched from instead of the published repository (null: the published one). */
    fun baseUrlOverride(): String? =
        if (app.myspoti.engine.BuildConfig.DEBUG) prefs().getString(BASE_URL, null)?.takeIf { it.isNotBlank() } else null

    /** Debug builds: [url] (HTTPS, or this device's own http://localhost through `adb reverse`), or null for the published one. */
    fun setBaseUrlOverride(url: String?): Boolean {
        if (!app.myspoti.engine.BuildConfig.DEBUG) return false
        if (url != null && !scriptsUrlAllowed(url, allowLocalhost = true)) return false
        prefs().edit().apply { if (url == null) remove(BASE_URL) else putString(BASE_URL, url) }.apply()
        // A new address is asked at the next check, whatever the last one answered.
        prefs().edit().remove(LAST_AT).remove(FAILURES).apply()
        return true
    }

    private fun baseUrl() = baseUrlOverride() ?: SCRIPTS_BASE_URL

    /** Whether the network may be used for this now: the data saver off, and no background data restriction on a metered network. */
    private fun networkAllows(): Boolean {
        if (com.music.spotui.data.DataSaver.active) return false
        val cm = Graph.app.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager ?: return true
        val restricted = cm.restrictBackgroundStatus == android.net.ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
        return !(restricted && cm.isActiveNetworkMetered)
    }

    /** The daily look for new scripts, when it is due and the network allows it. */
    suspend fun updateIfDue() {
        val p = prefs()
        if (!ScriptsSchedule.due(System.currentTimeMillis(), p.getLong(LAST_AT, 0), p.getInt(FAILURES, 0))) return
        if (!networkAllows()) return
        update()
    }

    /** Looks for a newer signed set now and keeps it when it verifies; the chain uses it from the next search. */
    suspend fun update(): UpdateResult = updating.withLock {
        val url = baseUrl()
        val fetch = HttpFetch(MyspotiRuntime.apiHttp, USER_AGENT, 0)
        val r = ScriptUpdater(fetch, store, verifier, url, allowLocalhost = app.myspoti.engine.BuildConfig.DEBUG).update()
        val p = prefs()
        p.edit()
            .putLong(LAST_AT, System.currentTimeMillis())
            .putInt(FAILURES, ScriptsSchedule.failuresAfter(r, p.getInt(FAILURES, 0)))
            .putString(LAST_RESULT, r.toString())
            .apply()
        if (r is UpdateResult.Updated) scripts = runCatching { store.load() }.getOrNull()
        Logbook.log("catalog: scripts ${r::class.simpleName}${if (r is UpdateResult.Updated) " to version ${r.version}" else ""}")
        r
    }

    /** What `catalog.status` prints: the scripts in use and where from, the last look, the order asked. */
    fun status(): kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.buildJsonObject {
        val set = scripts
        val p = prefs()
        val c = chain()
        put("version", kotlinx.serialization.json.JsonPrimitive(set?.version ?: app.myspoti.catalog.BUNDLED_SCRIPTS_VERSION))
        put("source", kotlinx.serialization.json.JsonPrimitive(if (set != null) "cached" else "bundled"))
        put("bundledVersion", kotlinx.serialization.json.JsonPrimitive(app.myspoti.catalog.BUNDLED_SCRIPTS_VERSION))
        put("baseUrl", kotlinx.serialization.json.JsonPrimitive(baseUrl()))
        put("overridden", kotlinx.serialization.json.JsonPrimitive(baseUrlOverride() != null))
        put("lastCheck", kotlinx.serialization.json.JsonPrimitive(p.getLong(LAST_AT, 0).takeIf { it > 0 }?.let { java.time.Instant.ofEpochMilli(it).toString() } ?: "never"))
        put("lastResult", kotlinx.serialization.json.JsonPrimitive(p.getString(LAST_RESULT, null) ?: "none"))
        put("failures", kotlinx.serialization.json.JsonPrimitive(p.getInt(FAILURES, 0)))
        put("signedIn", kotlinx.serialization.json.JsonPrimitive(signedIn()))
        put("order", kotlinx.serialization.json.JsonArray(MetadataPref.order.map { kotlinx.serialization.json.JsonPrimitive(it) }))
        put("off", kotlinx.serialization.json.JsonArray(MetadataPref.off.sorted().map { kotlinx.serialization.json.JsonPrimitive(it) }))
        put("asked", kotlinx.serialization.json.JsonArray(c.ids.map { kotlinx.serialization.json.JsonPrimitive(it) }))
        put("scripts", kotlinx.serialization.json.buildJsonObject {
            providers(set).values.filterIsInstance<ScriptProvider>().forEach { s ->
                put(s.id, kotlinx.serialization.json.JsonPrimitive(when {
                    s.downloaded -> "downloaded"
                    s.setAside != null -> "bundled (downloaded set aside: ${s.setAside})"
                    else -> "bundled"
                }))
            }
        })
    }
}
