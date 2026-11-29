package dev.tuneflow

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class Track(val id: String, val title: String, val artist: String, val duration: Long = 0, val artwork: String = "", val blocked: String = "",
                 val album: String = "", val albumId: String = "", val albumArtist: String = "", val discNumber: Int? = null, val trackNumber: Int? = null,
                 val sourceTitle: String = "", val uploader: String = "", val channelId: String = "",
                 val playlistId: Long = 0, val playlistTrackId: Long = 0, val canManagePlaylist: Boolean = false,
                 val addedBy: String = "", val addedAt: String = "", val spotifyId: String = "",
                 val sourceArtist: String = "", val incorrectMatch: Boolean = false) {
    val canFixMatch get() = canManagePlaylist && playlistId > 0 && playlistTrackId > 0
    val matchPath get() = "playlists/$playlistId/tracks/$playlistTrackId"
    val hasRecording get() = id.isNotBlank() && id != "null"

    fun json() = JSONObject().put("video_id", id).put("title", title).put("artist", artist)
        .put("duration_sec", duration).put("thumbnail_url", artwork).put("album", album).put("album_id", albumId)
        .put("album_artist", albumArtist).put("disc_number", discNumber).put("track_number", trackNumber)
        .put("playlist_id", playlistId).put("playlist_track_id", playlistTrackId).put("can_manage_playlist", canManagePlaylist)
        .put("source_spotify_id", spotifyId).put("added_by_display_name", addedBy).put("added_at", addedAt).put("source_title", sourceTitle).put("uploader", uploader).put("channel_id", channelId).put("blocked_reason", blocked)
        .put("source_artist", sourceArtist).put("incorrect_match", incorrectMatch)
    companion object {
        fun from(v: JSONObject) = Track(v.optString("video_id"), v.optString("title", "Unknown track"),
            v.optString("artist", "").takeUnless { it == "null" } ?: "", v.optLong("duration_sec", 0),
            v.optString("thumbnail_url", "").takeUnless { it == "null" } ?: "",
            v.optString("blocked_reason", "").takeUnless { it == "null" } ?: "",
            v.optString("album", "").takeUnless { it == "null" } ?: "",
            v.optString("album_id", "").takeUnless { it == "null" } ?: "",
            v.optString("album_artist", "").takeUnless { it == "null" } ?: "",
            v.optInt("disc_number").takeIf { !v.isNull("disc_number") && v.has("disc_number") },
            v.optInt("track_number").takeIf { !v.isNull("track_number") && v.has("track_number") },
            v.optString("source_title", "").takeUnless { it == "null" } ?: "",
            v.optString("uploader", "").takeUnless { it == "null" } ?: "",
            v.optString("channel_id", "").takeUnless { it == "null" } ?: "",
            v.optLong("playlist_id"), v.optLong("playlist_track_id", v.optLong("id")), v.optBoolean("can_manage_playlist"),
            v.optString("added_by_display_name", "").takeUnless { it == "null" } ?: "", v.optString("added_at", "").takeUnless { it == "null" } ?: "",
            v.optString("source_spotify_id", "").takeUnless { it == "null" } ?: "",
            v.optString("source_artist", "").takeUnless { it == "null" } ?: "",
            v.optBoolean("incorrect_match"))
    }
}
class ApiException(val status: Int, message: String) : IOException(message)
class Api(private val session: Session, private val fixedToken: String? = null, private val fixedServer: String? = null) {
    private val http = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS).callTimeout(35, TimeUnit.SECONDS).build()
    suspend fun call(path: String, method: String = "GET", body: JSONObject? = null, authenticated: Boolean = true): String {
        val base = fixedServer ?: session.server
        require(base.startsWith("http://") || base.startsWith("https://")) { "Enter the Tuneflow server address" }
        require(BuildConfig.DEBUG || base.startsWith("https://")) { "Release builds require an HTTPS Tuneflow server" }
        val request = Request.Builder().url("$base/api/$path")
        if (authenticated) request.header("Authorization", "Bearer ${fixedToken ?: session.token}")
        request.method(method, if (method in listOf("POST", "PUT", "PATCH")) (body ?: JSONObject()).toString().toRequestBody("application/json".toMediaType()) else null)
        val call = http.newCall(request.build())
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { if (continuation.isActive) continuation.resumeWithException(e) }
                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        val result = response.body.string()
                        if (!continuation.isActive) return
                        if (response.isSuccessful) continuation.resume(result)
                        else continuation.resumeWithException(ApiException(response.code,
                            runCatching { JSONObject(result).optString("detail", "Request failed") }.getOrDefault("Request failed (${response.code})")))
                    }
                }
            })
        }
    }
    suspend fun obj(path: String, method: String = "GET", body: JSONObject? = null, authenticated: Boolean = true) = JSONObject(call(path, method, body, authenticated))
    suspend fun array(path: String) = JSONArray(call(path))
    companion object { fun encode(value: String): String = java.net.URLEncoder.encode(value, "UTF-8") }
}
