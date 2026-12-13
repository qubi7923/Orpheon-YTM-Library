/* SPDX-License-Identifier: GPL-3.0-only */
package app.myspoti.api.account

import app.myspoti.api.Album
import app.myspoti.api.Artist
import app.myspoti.api.Page
import app.myspoti.api.Playlist
import app.myspoti.api.Track
import app.myspoti.api.Uri

/**
 * The account providers the user can choose for the account's library (one at a time): their keys,
 * as in the catalog's uris.
 */
object AccountProviders {
    const val YTMUSIC = "ytmusic"
    const val DEEZER = "deezer"
    const val NONE = "none"

    /** The choices offered now, in the order shown. Deezer is left out: see the research notes (no documented web player control). */
    val OFFERED = listOf(NONE, YTMUSIC)

    /** [stored] if it is a choice offered now, else [fallback] (a Spotify account chosen before: none now). */
    fun normalized(stored: String?, fallback: String = NONE): String = stored?.takeIf { it in OFFERED } ?: fallback
}

/**
 * A neutral read of the signed-in account's own library for providers whose full write contract is
 * not implemented yet. It exposes the collections the provider makes available: liked songs,
 * playlists and their tracks, saved albums, followed artists and listening history. Uris are
 * provider-native (for YouTube Music: `ytmusic:track:{videoId}`, etc.).
 *
 * This interface is read-only. Mutations (liking, saving, following and playlist edits) must be
 * implemented separately by a provider before the UI offers those actions.
 */
interface AccountLibrary {
    /** The provider's key ([AccountProviders]). */
    val provider: String

    /** The account's liked songs, newest first as the provider lists them. */
    suspend fun likedTracks(offset: Int = 0, limit: Int = 50): Page<Track>

    /** The account's playlists (its own and those it saved), as the provider lists them. */
    suspend fun playlists(): List<Playlist>

    /** The songs of one of [playlists] (or any playlist the account can see). */
    suspend fun playlistTracks(uri: Uri, offset: Int = 0, limit: Int = 100): Page<Track>

    /** Albums saved to the account's library. */
    suspend fun albums(): List<Album> = emptyList()

    /** Artists followed by the account. */
    suspend fun artists(): List<Artist> = emptyList()

    /** The songs the account played lately, newest first; empty where the provider keeps no history it shows. */
    suspend fun history(limit: Int = 50): List<Track>
}

/** The account's session ended or never began (signed out): the read needs a sign-in. */
class SignedOut(provider: String) : java.io.IOException("$provider: not signed in")
