/* SPDX-License-Identifier: GPL-3.0-only */
package app.myspoti.ytmusic

/** A short-lived, directly addressable audio representation returned by InnerTube. */
data class YtmAudioStream(
    val url: String,
    val mimeType: String,
    val bitrate: Int,
    val contentLength: Long?,
    val expiresAtEpochSeconds: Long?,
)
