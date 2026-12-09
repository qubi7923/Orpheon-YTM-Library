/* SPDX-License-Identifier: GPL-3.0-only */
package com.music.spotui.data.catalog

import app.myspoti.api.Library
import app.myspoti.api.LibraryFilter
import app.myspoti.api.LibraryItem
import app.myspoti.api.LibrarySort
import app.myspoti.api.MediaKind
import app.myspoti.api.MyspotiApi
import app.myspoti.api.NotAvailable
import app.myspoti.api.Page
import app.myspoti.api.Playlist
import app.myspoti.api.PlaylistSort
import app.myspoti.api.SavedTrack
import app.myspoti.api.Track
import app.myspoti.api.Uri
import app.myspoti.api.sortedFor
import app.myspoti.ytmusic.Ytm
import app.myspoti.ytmusic.YtmAccount
import kotlinx.coroutines.flow.MutableSharedFlow

/**
 * Exposes the signed-in YouTube Music account through the app's existing library and playlist
 * contracts. The base API remains in use whenever YTM is not selected or signed in.
 *
 * YTM playlists and liked tracks are read from the user's own session. Track likes and playlist
 * track edits are writable; library folders and playlist metadata editing remain unsupported.
 */
class YtmLibraryApi(
    private val base: MyspotiApi,
    private val account: () -> YtmAccount?,
) : MyspotiApi by base {
    private fun ytmTrack(uri: Uri): Uri? {
        if (uri.startsWith("${Ytm.PROVIDER}:track:")) return uri
        if (uri.startsWith("spotify:track:")) {
            val key = uri.removePrefix("spotify:track:")
            return CatalogRuntime.uriOfKey(key)?.takeIf { it.startsWith("${Ytm.PROVIDER}:track:") }
        }
        return null
    }

    private fun ytmPlaylist(uri: Uri) = uri.startsWith("${Ytm.PROVIDER}:playlist:")

    override val library: Library = object : Library by base.library {
        override suspend fun contains(uris: List<Uri>): List<Boolean> {
            val active = account() ?: return base.library.contains(uris)
            val result = MutableList(uris.size) { false }
            val ytmIndices = uris.indices.filter { ytmTrack(uris[it]) != null }
            if (ytmIndices.isNotEmpty()) {
                val flags = active.library.containsLiked(ytmIndices.map { ytmTrack(uris[it])!! })
                ytmIndices.forEachIndexed { index, position -> result[position] = flags[index] }
            }
            val otherIndices = uris.indices.filter { ytmTrack(uris[it]) == null }
            if (otherIndices.isNotEmpty()) {
                val flags = base.library.contains(otherIndices.map { uris[it] })
                otherIndices.forEachIndexed { index, position -> result[position] = flags[index] }
            }
            return result
        }

        override suspend fun add(uris: List<Uri>) {
            val active = account() ?: return base.library.add(uris)
            val ytm = uris.mapNotNull(::ytmTrack)
            val other = uris.filter { ytmTrack(it) == null }
            ytm.forEach { active.library.setLiked(it, true) }
            if (ytm.isNotEmpty()) changes.tryEmit(Unit)
            if (other.isNotEmpty()) base.library.add(other)
        }

        override suspend fun remove(uris: List<Uri>) {
            val active = account() ?: return base.library.remove(uris)
            val ytm = uris.mapNotNull(::ytmTrack)
            val other = uris.filter { ytmTrack(it) == null }
            ytm.forEach { active.library.setLiked(it, false) }
            if (ytm.isNotEmpty()) changes.tryEmit(Unit)
            if (other.isNotEmpty()) base.library.remove(other)
        }

        override suspend fun items(
            filter: LibraryFilter, sort: LibrarySort, folderUri: Uri?, offset: Int, limit: Int,
        ): Page<LibraryItem> {
            val active = account() ?: return base.library.items(filter, sort, folderUri, offset, limit)
            if (folderUri != null || filter !in listOf(LibraryFilter.ALL, LibraryFilter.PLAYLISTS))
                return Page(emptyList(), offset, 0, null)
            var items = active.library.playlists().map { playlist ->
                LibraryItem(
                    uri = playlist.uri,
                    kind = MediaKind.PLAYLIST,
                    name = playlist.name,
                    subtitle = playlist.owner,
                    images = playlist.images,
                    pinned = false,
                    addedAt = null,
                    count = playlist.trackCount,
                )
            }
            items = when (sort) {
                LibrarySort.ALPHABETICAL -> items.sortedBy { it.name.lowercase() }
                LibrarySort.CREATOR -> items.sortedBy { it.subtitle.orEmpty().lowercase() }
                else -> items
            }
            return Page(items.drop(offset).take(limit), offset, items.size, (offset + limit).takeIf { it < items.size })
        }

        override suspend fun likedTracks(offset: Int, limit: Int): Page<SavedTrack> {
            val active = account() ?: return base.library.likedTracks(offset, limit)
            val page = active.library.likedTracks(offset, limit)
            return Page(page.items.map { SavedTrack(it, null) }, page.offset, page.total, page.nextOffset)
        }

        override suspend fun pin(uri: Uri) = unsupported<Unit>("pin")
        override suspend fun unpin(uri: Uri) = unsupported<Unit>("unpin")
        override suspend fun createFolder(name: String, parentFolderUri: Uri?) = unsupported<Uri>("create folder")
        override suspend fun renameFolder(folderUri: Uri, name: String) = unsupported<Unit>("rename folder")
        override suspend fun deleteFolder(folderUri: Uri) = unsupported<Unit>("delete folder")
        override suspend fun moveToFolder(uri: Uri, folderUri: Uri?) = unsupported<Unit>("move to folder")
        override val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    }

    override val playlists = object : app.myspoti.api.Playlists by base.playlists {
        override suspend fun playlist(uri: Uri): Playlist {
            val active = account()
            if (active == null || !ytmPlaylist(uri)) return base.playlists.playlist(uri)
            return active.library.playlists().firstOrNull { it.uri == uri }
                ?: throw NoSuchElementException("YouTube Music playlist not found: $uri")
        }

        override suspend fun tracks(uri: Uri, offset: Int, limit: Int): Page<Track> {
            val active = account()
            return if (active != null && ytmPlaylist(uri)) active.library.playlistTracks(uri, offset, limit)
            else base.playlists.tracks(uri, offset, limit)
        }

        override suspend fun sortedTracks(uri: Uri, sort: PlaylistSort, descending: Boolean): List<Track> {
            val active = account()
            if (active == null || !ytmPlaylist(uri)) return base.playlists.sortedTracks(uri, sort, descending)
            val all = ArrayList<Track>()
            var offset = 0
            while (true) {
                val page = active.library.playlistTracks(uri, offset, 100)
                all += page.items
                offset = page.nextOffset ?: break
            }
            return all.sortedFor(sort, descending)
        }

        override suspend fun mine(): List<Playlist> = account()?.library?.playlists() ?: base.playlists.mine()
        override suspend fun editable(): List<Playlist> = account()?.library?.playlists() ?: base.playlists.editable()

        override suspend fun create(name: String, folderUri: Uri?) = unsupported<Uri>("create playlist")
        override suspend fun rename(uri: Uri, name: String) = unsupported<Unit>("rename playlist")
        override suspend fun setDescription(uri: Uri, description: String) = unsupported<Unit>("edit playlist")
        override suspend fun access(uri: Uri) = unsupported<app.myspoti.api.PlaylistAccess>("playlist access")
        override suspend fun setAccess(uri: Uri, access: app.myspoti.api.PlaylistAccess) = unsupported<Unit>("playlist access")
        override suspend fun published(uri: Uri) = false
        override suspend fun setPublished(uri: Uri, published: Boolean) = unsupported<Unit>("publish playlist")
        override suspend fun setCover(uri: Uri, jpeg: ByteArray?) = unsupported<Unit>("playlist cover")
        override suspend fun delete(uri: Uri) = unsupported<Unit>("delete playlist")
        override suspend fun follow(uri: Uri) = unsupported<Unit>("save playlist")
        override suspend fun unfollow(uri: Uri) = unsupported<Unit>("remove playlist")
        override suspend fun join(uri: Uri, invitationToken: String) = unsupported<app.myspoti.api.PlaylistAccess>("join playlist")
        override suspend fun collaboratorInvite(uri: Uri) = unsupported<String>("playlist collaboration")
        override suspend fun addTracks(uri: Uri, trackUris: List<Uri>) {
            val active = account()
            if (active != null && ytmPlaylist(uri)) active.library.addTracks(uri, trackUris)
            else base.playlists.addTracks(uri, trackUris)
        }
        override suspend fun removeTracks(uri: Uri, uids: List<String>) {
            val active = account()
            if (active != null && ytmPlaylist(uri)) active.library.removeTracks(uri, uids)
            else base.playlists.removeTracks(uri, uids)
        }
        override suspend fun moveTracks(uri: Uri, uids: List<String>, beforeUid: String?) = unsupported<Unit>("edit playlist")
    }

    private fun <T> unsupported(action: String): T = throw NotAvailable("YouTube Music $action")
}
