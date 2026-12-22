package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import androidx.core.content.ContextCompat
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.service.MediaPlaybackService
import java.io.IOException

private inline fun mediaErrorPayload(error: String, message: String?) = buildJsonObject {
    put("success", false)
    put("error", error)
    if (!message.isNullOrBlank()) put("message", message)
}

private inline fun startMediaServiceSafely(context: Context, intent: android.content.Intent): String? =
    try {
        ContextCompat.startForegroundService(context, intent)
        null
    } catch (e: IOException) {
        e.message ?: "io error"
    } catch (e: IllegalStateException) {
        e.message ?: "foreground service start not allowed"
    } catch (e: IllegalArgumentException) {
        e.message ?: "invalid argument"
    } catch (e: SecurityException) {
        e.message ?: "security error"
    } catch (e: RuntimeException) {
        e.message ?: "service start failed"
    }

fun playMediaTool(
    context: Context,
    invocationContext: ToolInvocationContext = ToolInvocationContext.EMPTY,
    streamer: InteractiveToolStreamer = InteractiveToolStreamer.NoOp,
): Tool = Tool(
    name = "play_media",
    description = "Start a new playback session from position 0 with system media controls. Replaces any active session — only for a brand-new track; to fix the current one use resume_media / seek_media / set_volume. Sources: file://, content://, https://. Optional title/artist/album/artwork_uri for the notification.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("source", buildJsonObject {
                    put("type", "string")
                    put("description", "File path or URL to play")
                })
                put("title", buildJsonObject {
                    put("type", "string")
                    put("description", "Track title for the media notification (optional)")
                })
                put("artist", buildJsonObject {
                    put("type", "string")
                    put("description", "Artist name for the media notification (optional)")
                })
                put("album", buildJsonObject {
                    put("type", "string")
                    put("description", "Album name for the media notification (optional)")
                })
                put("artwork_uri", buildJsonObject {
                    put("type", "string")
                    put("description", "URI for album artwork image (optional, file:// or https://)")
                })
            },
            required = listOf("source")
        )
    },
    execute = {
        wakeScreenIfNeeded(context)
        val params = it.jsonObject
        val source = params["source"]?.jsonPrimitive?.contentOrNull
            ?: error("source is required")
        val title = params["title"]?.jsonPrimitive?.contentOrNull
        val artist = params["artist"]?.jsonPrimitive?.contentOrNull
        val album = params["album"]?.jsonPrimitive?.contentOrNull
        val artworkUri = params["artwork_uri"]?.jsonPrimitive?.contentOrNull

        val intent = MediaPlaybackService.buildPlayIntent(
            context, source, title, artist, album, artworkUri
        )
        val startError = startMediaServiceSafely(context, intent)
        val payload = if (startError == null) {
            buildJsonObject {
                put("success", true)
                put("source", source)
                put("session_active", true)
            }
        } else {
            mediaErrorPayload("start_failed", startError)
        }
        streamer.streamIfHeadless(invocationContext, "PlayMedia: ${source.take(60)}")
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

fun stopMediaTool(context: Context): Tool = Tool(
    name = "stop_media",
    description = "Stop the active media session and dismiss the notification. Use only when the user is done with the track; for a temporary pause use pause_media so resume_media can continue in place.",
    parameters = {
        InputSchema.Obj(properties = buildJsonObject { })
    },
    execute = {
        val svc = MediaPlaybackService.instance
        val payload = if (svc == null) {
            buildJsonObject {
                put("success", false)
                put("error", "no_session")
                put("was_playing", false)
            }
        } else {
            val wasPlaying = svc.isPlaying
            try {
                // Direct in-process control avoids background startService() restrictions.
                svc.stopPlayback()
                buildJsonObject {
                    put("success", true)
                    put("was_playing", wasPlaying)
                }
            } catch (e: Exception) {
                mediaErrorPayload("stop_failed", e.message ?: e.javaClass.simpleName)
            }
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

fun pauseMediaTool(context: Context): Tool = Tool(
    name = "pause_media",
    description = "Pause audio currently playing via play_media. Use resume_media to continue.",
    parameters = {
        InputSchema.Obj(properties = buildJsonObject { })
    },
    execute = {
        val svc = MediaPlaybackService.instance
        val state: String
        val success: Boolean
        if (svc == null) {
            state = "no_session"
            success = false
        } else if (!svc.isPlaying) {
            state = "already_paused"
            success = true
        } else {
            try {
                svc.pausePlayback()
                state = "paused"
                success = true
            } catch (e: Exception) {
                val payload = mediaErrorPayload("pause_failed", e.message ?: e.javaClass.simpleName)
                return@Tool listOf(UIMessagePart.Text(payload.toString()))
            }
        }
        val payload = buildJsonObject {
            put("success", success)
            put("state", state)
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

fun resumeMediaTool(context: Context): Tool = Tool(
    name = "resume_media",
    description = "Resume playback. Primary path: continues the active media session at its current position (after pause_media or seek_media) — does NOT restart from 0. Fallback path: if the session was torn down by stop_media, restarts the last-stopped track at the saved position so the user gets close to \"resume\" semantics even when stop was called. Always prefer this over play_media when continuing.",
    parameters = {
        InputSchema.Obj(properties = buildJsonObject { })
    },
    execute = {
        val svc = MediaPlaybackService.instance
        if (svc != null) {
            // Live session — use the in-process service directly (no background startService).
            val state = if (svc.isPlaying) {
                "already_playing"
            } else {
                try {
                    svc.resumePlayback()
                } catch (e: Exception) {
                    val payload = mediaErrorPayload("resume_failed", e.message ?: e.javaClass.simpleName)
                    return@Tool listOf(UIMessagePart.Text(payload.toString()))
                }
                "playing"
            }
            return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                put("success", true)
                put("state", state)
            }.toString()))
        }
        // No live session — fall back to the post-stop snapshot if we have one.
        val snap = MediaPlaybackService.lastStoppedSnapshot
        if (snap != null) {
            val intent = MediaPlaybackService.buildPlayIntent(
                context = context,
                source = snap.source,
                title = snap.title,
                artist = snap.artist,
                album = snap.album,
                artworkUri = snap.artworkUri,
                startPositionMs = snap.positionMs,
            )
            val startError = startMediaServiceSafely(context, intent)
            if (startError != null) {
                return@Tool listOf(UIMessagePart.Text(mediaErrorPayload("start_failed", startError).toString()))
            }
            return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                put("success", true)
                put("state", "resumed_from_snapshot")
                put("source", snap.source)
                put("position_ms", snap.positionMs)
            }.toString()))
        }
        listOf(UIMessagePart.Text(buildJsonObject {
            put("success", false)
            put("state", "no_session")
        }.toString()))
    }
)

fun seekMediaTool(context: Context): Tool = Tool(
    name = "seek_media",
    description = "Jump to a specific position (milliseconds from start) in the active media session. Works whether playing or paused — preserves the play/pause state. Pair with resume_media if currently paused. NEVER use play_media to seek; that wipes the session and restarts from 0.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("position_ms", buildJsonObject {
                    put("type", "integer")
                    put("description", "Target position in milliseconds")
                })
            },
            required = listOf("position_ms")
        )
    },
    execute = {
        val posMs = it.jsonObject["position_ms"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
            ?: error("position_ms is required")
        val svc = MediaPlaybackService.instance
        if (svc == null) {
            val payload = buildJsonObject {
                put("success", false)
                put("error", "no_session")
            }
            listOf(UIMessagePart.Text(payload.toString()))
        } else {
            try {
                svc.seekTo(posMs)
                val payload = buildJsonObject {
                    put("success", true)
                    put("position_ms", posMs)
                }
                listOf(UIMessagePart.Text(payload.toString()))
            } catch (e: Exception) {
                listOf(UIMessagePart.Text(
                    mediaErrorPayload("seek_failed", e.message ?: e.javaClass.simpleName).toString()
                ))
            }
        }
    }
)

fun getMediaStatusTool(): Tool = Tool(
    name = "get_media_status",
    description = "Get the current media playback status: whether something is playing, the source, position, duration, and metadata.",
    parameters = {
        InputSchema.Obj(properties = buildJsonObject { })
    },
    execute = {
        val svc = MediaPlaybackService.instance
        val payload = if (svc == null) {
            buildJsonObject { put("playing", false) }
        } else {
            buildJsonObject {
                put("playing", svc.isPlaying)
                svc.currentSource?.let { put("source", it) }
                put("position_ms", svc.readCurrentPositionMs())
                put("duration_ms", svc.durationMs)
                svc.currentTitle?.let { put("title", it) }
                svc.currentArtist?.let { put("artist", it) }
                svc.currentAlbum?.let { put("album", it) }
            }
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)
