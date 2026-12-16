/* SPDX-License-Identifier: GPL-3.0-only */
package com.music.spotui.di

import app.myspoti.api.Library
import app.myspoti.api.BrowsePage
import app.myspoti.api.Category
import app.myspoti.api.Home
import app.myspoti.api.HomeFeed
import app.myspoti.api.HomeFilter
import app.myspoti.api.MediaCard
import app.myspoti.api.Shelf
import app.myspoti.api.LibraryFilter
import app.myspoti.api.LibraryItem
import app.myspoti.api.LibrarySort
import app.myspoti.api.MediaKind
import app.myspoti.api.MyspotiApi
import app.myspoti.api.NotAvailable
import app.myspoti.api.Page
import app.myspoti.api.Playlist
import app.myspoti.api.PlaylistAccess
import app.myspoti.api.PlaylistMember
import app.myspoti.api.PlaylistSort
import app.myspoti.api.RowAdder
import app.myspoti.api.SavedTrack
import app.myspoti.api.Track
import app.myspoti.api.Uri
import app.myspoti.host.android.MyspotiRuntime
import app.myspoti.ytmusic.YtmAccount
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Adapts the signed-in YouTube Music session to the same account/library contract used by the
 * Immersive library and playlist screens. Playback remains on the app's player/extensions.
 *
 * The read side is implemented here. Mutations deliberately fail closed until the corresponding
 * YouTube Music edit endpoint is implemented; the UI must never report a write that did not happen.
 */
internal class YtmMyspotiApi(private val account: YtmAccount) : MyspotiApi by MyspotiRuntime.base {
    override val ready: StateFlow<Boolean> = account.signedIn
    override val search = account.metadata
    override val catalog = account.metadata
    override val home: Home = object : Home by MyspotiRuntime.base.home {
        override suspend fun feed(filter: HomeFilter, itemsPerShelf: Int): HomeFeed {
            val limit = itemsPerShelf.coerceIn(1, 30)
            val shelves = ArrayList<Shelf>()

            // A useful YT Music home fallback: show the account's own saved music instead of
            // delegating to NeutralApi's deliberately empty feed.
            val collections = runCatching {
                account.library.libraryItems(
                    when (filter) {
                        HomeFilter.PODCASTS -> LibraryFilter.PODCASTS
                        HomeFilter.AUDIOBOOKS -> LibraryFilter.AUDIOBOOKS
                        else -> LibraryFilter.ALL
                    },
                    offset = 0,
                    limit = limit,
                )
            }.getOrNull()
            collections?.let { page ->
                page.items.takeIf { it.isNotEmpty() }?.let { items ->
                    shelves += Shelf(
                        uri = null,
                        title = "Your library",
                        items = items.map { item -> MediaCard(item.uri, item.kind, item.name, item.subtitle, item.images) },
                        total = page.total,
                    )
                }
            }

            if (filter == HomeFilter.ALL || filter == HomeFilter.MUSIC) {
                val liked = runCatching { account.library.likedTracks(0, limit) }.getOrNull()
                liked?.let { page ->
                    page.items.takeIf { it.isNotEmpty() }?.let { saved ->
                    shelves += Shelf(
                        uri = "${app.myspoti.ytmusic.Ytm.PROVIDER}:playlist:LM",
                        title = "Liked music",
                        items = saved.map { row ->
                            val track = row.track
                            MediaCard(
                                track.uri,
                                MediaKind.TRACK,
                                track.name,
                                track.artists.joinToString(", ") { it.name },
                                track.album?.images.orEmpty(),
                            )
                        },
                        total = page.total,
                    )
                    }
                }
            }
            return HomeFeed(
                greeting = "Your music",
                filters = listOf(HomeFilter.ALL, HomeFilter.MUSIC),
                shelves = shelves,
            )
        }

        override suspend fun categories(): List<Category> = emptyList()
        override suspend fun category(uri: Uri): BrowsePage = unavailable("browse categories")
    }

    override val library: Library = object : Library {
        override suspend fun contains(uris: List<Uri>): List<Boolean> {
            val liked = runCatching {
                val out = HashSet<String>()
                var offset: Int? = 0
                while (offset != null) {
                    val page = account.library.likedTracks(offset, 100)
                    page.items.forEach { out += it.uri }
                    offset = page.nextOffset?.takeIf { it > offset }
                }
                out
            }.getOrDefault(hashSetOf())
            val collections = runCatching {
                account.library.libraryItems(LibraryFilter.ALL, offset = 0, limit = 5000).items.mapTo(HashSet()) { it.uri }
            }.getOrDefault(hashSetOf())
            return uris.map { it in liked || it in collections }
        }

        override suspend fun add(uris: List<Uri>) {
            uris.forEach { uri ->
                when {
                    uri.startsWith("${app.myspoti.ytmusic.Ytm.PROVIDER}:track:") ->
                        account.api.likeTrack(uri.substringAfterLast(':'))
                    uri.startsWith("${app.myspoti.ytmusic.Ytm.PROVIDER}:playlist:") ->
                        account.api.likePlaylist(uri.substringAfterLast(':'))
                    uri.startsWith("${app.myspoti.ytmusic.Ytm.PROVIDER}:album:") ->
                        account.library.setAlbumSaved(uri, true)
                    uri.startsWith("${app.myspoti.ytmusic.Ytm.PROVIDER}:artist:") ->
                        account.library.setArtistSaved(uri, true)
                    else -> unavailable("saving $uri")
                }
            }
            invalidateLibrary()
        }

        override suspend fun remove(uris: List<Uri>) {
            uris.forEach { uri ->
                when {
                    uri.startsWith("${app.myspoti.ytmusic.Ytm.PROVIDER}:track:") ->
                        account.api.unlikeTrack(uri.substringAfterLast(':'))
                    uri.startsWith("${app.myspoti.ytmusic.Ytm.PROVIDER}:playlist:") ->
                        account.api.unlikePlaylist(uri.substringAfterLast(':'))
                    uri.startsWith("${app.myspoti.ytmusic.Ytm.PROVIDER}:album:") ->
                        account.library.setAlbumSaved(uri, false)
                    uri.startsWith("${app.myspoti.ytmusic.Ytm.PROVIDER}:artist:") ->
                        account.library.setArtistSaved(uri, false)
                    else -> unavailable("removing $uri")
                }
            }
            invalidateLibrary()
        }

        override suspend fun items(
            filter: LibraryFilter,
            sort: LibrarySort,
            folderUri: Uri?,
            offset: Int,
            limit: Int,
        ): Page<LibraryItem> {
            if (folderUri != null) unavailable("library folders")
            return account.library.libraryItems(filter, sort, offset, limit)
        }

        override suspend fun likedTracks(offset: Int, limit: Int): Page<SavedTrack> {
            val page = account.library.likedTracks(offset, limit)
            return Page(page.items.map { SavedTrack(it, it.addedAt) }, page.offset, page.total, page.nextOffset)
        }

        override suspend fun pin(uri: Uri): Unit = unavailable("pinning library items")
        override suspend fun unpin(uri: Uri): Unit = unavailable("unpinning library items")
        override suspend fun createFolder(name: String, parentFolderUri: Uri?): Uri = unavailable("creating folders")
        override suspend fun renameFolder(folderUri: Uri, name: String): Unit = unavailable("renaming folders")
        override suspend fun deleteFolder(folderUri: Uri): Unit = unavailable("deleting folders")
        override suspend fun moveToFolder(uri: Uri, folderUri: Uri?): Unit = unavailable("moving library items")
        override val changes: Flow<Unit> = emptyFlow()
    }

    override val playlists = object : app.myspoti.api.Playlists {
        override suspend fun playlist(uri: Uri): Playlist = account.library.playlist(uri)
        override suspend fun tracks(uri: Uri, offset: Int, limit: Int): Page<Track> =
            account.library.playlistTracks(uri, offset, limit)

        override suspend fun sortedTracks(uri: Uri, sort: PlaylistSort, descending: Boolean): List<Track> {
            val out = ArrayList<Track>()
            var offset: Int? = 0
            while (offset != null) {
                val page = tracks(uri, offset, 100)
                out += page.items
                offset = page.nextOffset?.takeIf { it > offset }
            }
            return if (descending) out.reversed() else out
        }

        override suspend fun mine(): List<Playlist> = account.library.playlists()
        override suspend fun editable(): List<Playlist> {
            val gate = Semaphore(4)
            return coroutineScope {
                mine().map { saved ->
                    async(Dispatchers.IO) {
                        gate.withPermit {
                            runCatching { account.library.playlist(saved.uri) }.getOrNull()
                        }
                    }
                }.awaitAll().filterNotNull().filter { it.editable }
            }
        }

        override suspend fun create(name: String, folderUri: Uri?): Uri {
            if (folderUri != null) unavailable("creating playlists inside folders")
            val id = account.api.createPlaylist(name)
            invalidateLibrary()
            return "${app.myspoti.ytmusic.Ytm.PROVIDER}:playlist:$id"
        }
        override suspend fun rename(uri: Uri, name: String) {
            requireEditable(uri)
            account.api.renamePlaylist(uri.substringAfterLast(':'), name)
            invalidateLibrary()
        }
        override suspend fun setDescription(uri: Uri, description: String) {
            requireEditable(uri)
            account.api.setPlaylistDescription(uri.substringAfterLast(':'), description)
            invalidateLibrary()
        }
        override suspend fun access(uri: Uri): PlaylistAccess = unavailable("reading playlist access")
        override suspend fun setAccess(uri: Uri, access: PlaylistAccess): Unit = unavailable("changing playlist access")
        override suspend fun published(uri: Uri): Boolean = false
        override suspend fun setPublished(uri: Uri, published: Boolean): Unit = unavailable("publishing playlists")
        override suspend fun setCover(uri: Uri, jpeg: ByteArray?): Unit = unavailable("changing playlist covers")
        override suspend fun delete(uri: Uri) {
            val playlist = account.library.playlist(uri)
            if (playlist.editable) account.api.deletePlaylist(uri.substringAfterLast(':'))
            else account.api.unlikePlaylist(uri.substringAfterLast(':'))
            invalidateLibrary()
        }
        override suspend fun follow(uri: Uri) {
            account.api.likePlaylist(uri.substringAfterLast(':'))
            invalidateLibrary()
        }
        override suspend fun unfollow(uri: Uri) {
            account.api.unlikePlaylist(uri.substringAfterLast(':'))
            invalidateLibrary()
        }
        override suspend fun join(uri: Uri, invitationToken: String): PlaylistAccess = unavailable("joining collaborative playlists")
        override suspend fun collaboratorInvite(uri: Uri): String = unavailable("collaborative playlist invitations")
        override suspend fun members(uri: Uri): List<PlaylistMember> = emptyList()
        override suspend fun leave(uri: Uri): Unit = unavailable("leaving collaborative playlists")
        override suspend fun setMemberCollaborator(uri: Uri, username: String, collaborator: Boolean): Unit = unavailable("editing collaborators")
        override suspend fun removeMember(uri: Uri, username: String): Unit = unavailable("removing collaborators")
        override suspend fun stopCollaboration(uri: Uri): Unit = unavailable("stopping collaboration")
        override suspend fun addedBy(uri: Uri): List<RowAdder> = emptyList()
        override suspend fun addTracks(uri: Uri, trackUris: List<Uri>) {
            requireEditable(uri)
            trackUris.forEach { trackUri ->
                if (!trackUri.startsWith("${app.myspoti.ytmusic.Ytm.PROVIDER}:track:")) unavailable("adding non-YTM tracks to a YTM playlist")
                account.api.addTrackToPlaylist(uri.substringAfterLast(':'), trackUri.substringAfterLast(':'))
            }
            invalidateLibrary()
        }
        override suspend fun removeTracks(uri: Uri, uids: List<String>) {
            requireEditable(uri)
            val rows = allPlaylistRows(uri)
            uids.forEach { uid ->
                val track = rows.firstOrNull { it.uid == uid } ?: unavailable("locating playlist row $uid")
                account.api.removeTrackFromPlaylist(uri.substringAfterLast(':'), uid, track.uri.substringAfterLast(':'))
            }
            invalidateLibrary()
        }
        override suspend fun moveTracks(uri: Uri, uids: List<String>, beforeUid: String?) {
            requireEditable(uri)
            val rows = allPlaylistRows(uri)
            uids.forEach { uid ->
                if (uid == beforeUid) return@forEach
                if (rows.none { it.uid == uid }) unavailable("locating playlist row $uid")
                account.api.moveTrackInPlaylist(uri.substringAfterLast(':'), uid, beforeUid)
            }
            invalidateLibrary()
        }
        override suspend fun recommended(uri: Uri, limit: Int, skip: List<Uri>): List<Track> = emptyList()
    }

    private fun invalidateLibrary() {
        account.library.invalidateCollections()
        com.music.spotui.data.api.Api.HomeCache.clear()
    }

    private suspend fun requireEditable(uri: Uri) {
        if (!account.library.playlist(uri).editable) {
            unavailable("editing a playlist you do not own")
        }
    }

    private suspend fun allPlaylistRows(uri: Uri): List<Track> {
        val out = ArrayList<Track>()
        var offset: Int? = 0
        while (offset != null) {
            val page = account.library.playlistTracks(uri, offset, 100)
            out += page.items
            offset = page.nextOffset?.takeIf { it > offset }
        }
        return out
    }

    private fun unavailable(feature: String): Nothing =
        throw NotAvailable("YouTube Music $feature are not implemented yet")
}
