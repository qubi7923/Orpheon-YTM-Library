/* SPDX-License-Identifier: GPL-3.0-only
 *
 * The browse ids (FEmusic_liked_playlists, FEmusic_liked_albums, FEmusic_library_corpus_artists,
 * VLLM, FEmusic_history) are those InnerTune and Metrolist use
 * (https://github.com/z-huang/InnerTune, GPL-3.0, innertube/.../YouTube.kt).
 */
package app.myspoti.ytmusic

import app.myspoti.api.Album
import app.myspoti.api.Artist
import app.myspoti.api.ArtistPage
import app.myspoti.api.Catalog
import app.myspoti.api.LibraryFilter
import app.myspoti.api.LibraryItem
import app.myspoti.api.LibrarySort
import app.myspoti.api.MediaKind
import app.myspoti.api.Episode
import app.myspoti.api.MediaCard
import app.myspoti.api.Page
import app.myspoti.api.Playlist
import app.myspoti.api.Search
import app.myspoti.api.SearchResults
import app.myspoti.api.TopTrack
import app.myspoti.api.Track
import app.myspoti.api.Uri
import app.myspoti.api.account.AccountLibrary
import app.myspoti.ytmusic.YtmParse.Item
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

/** The account's library on YouTube Music, read on the user's session ([api]). */
class YtmLibrary(private val api: InnerTube, private val maxPages: Int = 20) : AccountLibrary {
    override val provider: String get() = Ytm.PROVIDER

    private data class Collections(
        val playlists: List<Playlist>,
        val albums: List<Album>,
        val artists: List<Artist>,
        val loadedAt: Long,
    )

    private val collectionsMutex = Mutex()
    @Volatile private var cachedCollections: Collections? = null

    /** All library categories share one short-lived snapshot so paging does not refetch every shelf. */
    private suspend fun collections(): Collections = collectionsMutex.withLock {
        val cached = cachedCollections
        if (cached != null && System.currentTimeMillis() - cached.loadedAt < COLLECTION_CACHE_MS) return@withLock cached
        coroutineScope {
            // One unavailable shelf must not hide the other collections from the library.
            val playlists = async { runCatching { fetchPlaylists() }.getOrDefault(emptyList()) }
            val albums = async { runCatching { fetchAlbums() }.getOrDefault(emptyList()) }
            val artists = async { runCatching { fetchArtists() }.getOrDefault(emptyList()) }
            Collections(playlists.await(), albums.await(), artists.await(), System.currentTimeMillis())
                .also { cachedCollections = it }
        }
    }

    fun invalidateCollections() {
        cachedCollections = null
    }

    private suspend fun fetchPlaylists(): List<Playlist> =
        items(LIKED_PLAYLISTS).filterIsInstance<Item.PlaylistItem>().map { it.playlist }

    private suspend fun fetchAlbums(): List<Album> =
        items(LIKED_ALBUMS).filterIsInstance<Item.AlbumItem>().map { it.album }

    private suspend fun fetchArtists(): List<Artist> =
        items(LIBRARY_ARTISTS).filterIsInstance<Item.ArtistItem>().map { it.artist }

    /** Reads list rows and cards across continuation pages, keeping each provider item once. */
    private suspend fun items(browseId: String): List<Item> {
        val out = LinkedHashMap<String, Item>()
        var answer: JsonObject = api.browse(browseId)
        var pages = 1
        while (true) {
            (YtmParse.rows(answer) + YtmParse.cards(answer)).forEach { item ->
                out.putIfAbsent(key(item), item)
            }
            val token = YtmParse.continuation(answer)
            if (token == null || pages >= maxPages) return out.values.toList()
            answer = api.browseMore(token)
            pages++
        }
    }

    private fun key(item: Item): String = when (item) {
        is Item.Song -> item.track.uri
        is Item.AlbumItem -> item.album.uri
        is Item.ArtistItem -> item.artist.uri
        is Item.PlaylistItem -> item.playlist.uri
    }

    /** The songs of a browse page and of its next pages, until [needed] are there (or the list ends). */
    private suspend fun songs(browseId: String, needed: Int): Pair<List<Track>, Boolean> {
        val out = ArrayList<Track>()
        var answer: JsonObject = api.browse(browseId)
        var pages = 1
        while (true) {
            out += YtmParse.rows(answer).filterIsInstance<Item.Song>().map { it.track }
            val token = YtmParse.continuation(answer)
            if (token == null || out.size >= needed || pages >= maxPages) return out to (token != null)
            answer = api.browseMore(token)
            pages++
        }
    }

    private suspend fun page(browseId: String, offset: Int, limit: Int): Page<Track> {
        val (all, more) = songs(browseId, offset + limit)
        val items = all.drop(offset).take(limit)
        val hasNext = all.size > offset + limit || more
        return Page(items, offset, if (more) all.size + 1 else all.size, if (hasNext && items.isNotEmpty()) offset + items.size else null)
    }

    override suspend fun likedTracks(offset: Int, limit: Int): Page<Track> = page(LIKED_MUSIC, offset, limit)

    /** Save or remove an album. YTM exposes saved albums through their watch-playlist id. */
    suspend fun setAlbumSaved(uri: Uri, saved: Boolean) {
        val albumId = idOf(uri, "album")
        val answer = api.browse(albumId)
        val playlistId = YtmParse.deep(answer, "watchPlaylistEndpoint")
            .firstNotNullOfOrNull { it["playlistId"]?.jsonPrimitive?.contentOrNull }
            ?: YtmParse.deep(answer, "microformatDataRenderer")
                .firstNotNullOfOrNull { it["urlCanonical"]?.jsonPrimitive?.contentOrNull }
                ?.let { Regex("[?&]list=([^&]+)").find(it)?.groupValues?.get(1) }
            ?: throw IOException("YouTube Music did not return the album's library playlist id")
        if (saved) api.likePlaylist(playlistId) else api.unlikePlaylist(playlistId)
        invalidateCollections()
    }

    /** Follow or unfollow an artist in the signed-in account. */
    suspend fun setArtistSaved(uri: Uri, saved: Boolean) {
        val artistId = idOf(uri, "artist")
        if (saved) api.subscribeChannel(artistId) else api.unsubscribeChannel(artistId)
        invalidateCollections()
    }

    /**
     * The account's saved collections in the shape used by Myspoti's Library screen.
     * YouTube Music has no folders or Spotify-style custom ordering; the service order is retained
     * unless the caller explicitly asks for alphabetical / creator sorting.
     */
    suspend fun libraryItems(
        filter: LibraryFilter = LibraryFilter.ALL,
        sort: LibrarySort = LibrarySort.RECENTS,
        offset: Int = 0,
        limit: Int = 50,
    ): Page<LibraryItem> {
        val snapshot = collections()
        val all = buildList {
            if (filter == LibraryFilter.ALL || filter == LibraryFilter.PLAYLISTS) {
                snapshot.playlists.forEach { p ->
                    add(LibraryItem(p.uri, MediaKind.PLAYLIST, p.name, p.owner, p.images, false, null, p.trackCount, p.ownerUri))
                }
            }
            if (filter == LibraryFilter.ALL || filter == LibraryFilter.ALBUMS) {
                snapshot.albums.forEach { a ->
                    add(LibraryItem(a.uri, MediaKind.ALBUM, a.name, a.artists.joinToString(", ") { it.name }, a.images, false, null, a.trackCount))
                }
            }
            if (filter == LibraryFilter.ALL || filter == LibraryFilter.ARTISTS) {
                snapshot.artists.forEach { a ->
                    add(LibraryItem(a.uri, MediaKind.ARTIST, a.name, null, a.images, false, null))
                }
            }
        }.let { entries ->
            when (sort) {
                LibrarySort.ALPHABETICAL -> entries.sortedBy { it.name.lowercase() }
                LibrarySort.CREATOR -> entries.sortedBy { it.subtitle.orEmpty().lowercase() }
                else -> entries
            }
        }
        val safeOffset = offset.coerceAtLeast(0)
        val safeLimit = limit.coerceAtLeast(0)
        val page = all.drop(safeOffset).take(safeLimit)
        val next = (safeOffset + page.size).takeIf { it < all.size }
        return Page(page, safeOffset, all.size, next)
    }

    /** Details for a playlist owned by the account or saved from another user. */
    suspend fun playlist(uri: Uri): Playlist {
        val id = idOf(uri, "playlist")
        val answer = api.browse("VL$id")
        val header = YtmParse.header(answer)
        val subtitle = header?.subtitle.orEmpty()
        val rows = YtmParse.rows(answer).filterIsInstance<Item.Song>()
        val count = subtitle.firstNotNullOfOrNull { text ->
            Regex("""([\d,. ]+)\s+(?:songs?|tracks?)""", RegexOption.IGNORE_CASE)
                .find(text)?.groupValues?.get(1)?.filter(Char::isDigit)?.toIntOrNull()
        } ?: rows.size
        return Playlist(
            uri = "${Ytm.PROVIDER}:playlist:$id",
            name = header?.title.orEmpty(),
            description = header?.description,
            owner = subtitle.firstOrNull { it.isNotBlank() && !it.contains(Regex("""\d""")) },
            images = header?.images.orEmpty(),
            trackCount = count,
            editable = header?.editable == true,
        )
    }

    override suspend fun playlists(): List<Playlist> = collections().playlists

    override suspend fun albums(): List<Album> = collections().albums

    override suspend fun artists(): List<Artist> = collections().artists

    override suspend fun playlistTracks(uri: Uri, offset: Int, limit: Int): Page<Track> =
        page("VL" + idOf(uri, "playlist"), offset, limit)

    override suspend fun history(limit: Int): List<Track> =
        YtmParse.rows(api.browse(HISTORY)).filterIsInstance<Item.Song>().map { it.track }.distinctBy { it.uri }.take(limit)

    companion object {
        const val LIKED_MUSIC = "FEmusic_liked_videos"
        const val LIKED_PLAYLISTS = "FEmusic_liked_playlists"
        const val LIKED_ALBUMS = "FEmusic_liked_albums"
        const val LIBRARY_ARTISTS = "FEmusic_library_corpus_artists"
        const val HISTORY = "FEmusic_history"
        private const val COLLECTION_CACHE_MS = 30_000L

        /** The id of a `ytmusic:{kind}:{id}` uri (or the bare id). */
        fun idOf(uri: Uri, kind: String): String {
            val prefix = "${Ytm.PROVIDER}:$kind:"
            require(!uri.contains(':') || uri.startsWith(prefix)) { "not a YouTube Music $kind: $uri" }
            return uri.removePrefix(prefix)
        }
    }
}

/**
 * YouTube Music's metadata on the user's session, through the app's contract (the catalog's
 * [app.myspoti.catalog.ApiProvider] wraps it): searches, songs, albums and artists. YouTube Music
 * gives no ISRC; kinds it does not have (shows, audiobooks, users, genres) answer empty. One page per
 * search: a later page is empty.
 */
class YtmMetadata(private val api: InnerTube) : Search, Catalog {
    private fun <T> one(items: List<T>, offset: Int, limit: Int) =
        if (offset > 0) Page(emptyList<T>(), offset, items.size, null) else Page(items.take(limit), 0, items.size, null)

    private suspend fun found(query: String) = YtmParse.search(api.search(query))

    override suspend fun all(query: String, limit: Int): SearchResults {
        val items = found(query)
        return SearchResults(
            one(items.filterIsInstance<Item.Song>().map { it.track }, 0, limit),
            one(items.filterIsInstance<Item.ArtistItem>().map { it.artist }, 0, limit),
            one(items.filterIsInstance<Item.AlbumItem>().map { it.album }, 0, limit),
            one(items.filterIsInstance<Item.PlaylistItem>().map { it.playlist }, 0, limit),
        )
    }

    override suspend fun tracks(query: String, offset: Int, limit: Int) = one(if (offset > 0) emptyList() else found(query).filterIsInstance<Item.Song>().map { it.track }, offset, limit)
    override suspend fun artists(query: String, offset: Int, limit: Int) = one(if (offset > 0) emptyList() else found(query).filterIsInstance<Item.ArtistItem>().map { it.artist }, offset, limit)
    override suspend fun albums(query: String, offset: Int, limit: Int) = one(if (offset > 0) emptyList() else found(query).filterIsInstance<Item.AlbumItem>().map { it.album }, offset, limit)
    override suspend fun playlists(query: String, offset: Int, limit: Int) = one(if (offset > 0) emptyList() else found(query).filterIsInstance<Item.PlaylistItem>().map { it.playlist }, offset, limit)
    override suspend fun shows(query: String, offset: Int, limit: Int) = Page(emptyList<MediaCard>(), offset, 0, null)
    override suspend fun episodes(query: String, offset: Int, limit: Int) = Page(emptyList<Episode>(), offset, 0, null)
    override suspend fun audiobooks(query: String, offset: Int, limit: Int) = Page(emptyList<MediaCard>(), offset, 0, null)
    override suspend fun users(query: String, offset: Int, limit: Int) = Page(emptyList<MediaCard>(), offset, 0, null)
    override suspend fun genres(query: String, offset: Int, limit: Int) = Page(emptyList<MediaCard>(), offset, 0, null)
    override suspend fun suggestions(query: String, limit: Int): List<String> = emptyList()
    override suspend fun recent(): List<MediaCard> = emptyList()
    override suspend fun clearRecent() {}

    override suspend fun track(uri: Uri): Track {
        val id = YtmLibrary.idOf(uri, "track")
        return YtmParse.watchNextTrack(id, api.next(id)) ?: throw NoSuchElementException("${Ytm.PROVIDER} has no track $id")
    }

    private suspend fun albumPage(uri: Uri) = YtmLibrary.idOf(uri, "album").let { YtmParse.album(it, api.browse(it)) }
    private suspend fun artistOf(uri: Uri) = YtmLibrary.idOf(uri, "artist").let { YtmParse.artist(it, api.browse(it)) }

    override suspend fun album(uri: Uri): Album = albumPage(uri).first
    override suspend fun albumTracks(uri: Uri, offset: Int, limit: Int): Page<Track> {
        val songs = albumPage(uri).second
        return Page(songs.drop(offset).take(limit), offset, songs.size, (offset + limit).takeIf { it < songs.size })
    }
    override suspend fun artist(uri: Uri): Artist = artistOf(uri).artist
    override suspend fun artistTopTracks(uri: Uri): List<Track> = artistOf(uri).songs
    override suspend fun artistPage(uri: Uri): ArtistPage {
        val p = artistOf(uri)
        return ArtistPage(p.artist, p.about, p.artist.images, p.songs.map { TopTrack(it, null) }, p.albums, emptyList(), p.related)
    }
    override suspend fun isrc(trackUri: Uri): String? = null
    override suspend fun discography(uri: Uri, offset: Int, limit: Int): Page<Album> {
        val albums = artistOf(uri).albums
        return Page(albums.drop(offset).take(limit), offset, albums.size, (offset + limit).takeIf { it < albums.size })
    }
    override suspend fun relatedArtists(uri: Uri): List<Artist> = artistOf(uri).related
    override suspend fun appearsOn(uri: Uri): List<Album> = emptyList()
    override suspend fun similarAlbums(trackUri: Uri, limit: Int): List<Album> = emptyList()
}
