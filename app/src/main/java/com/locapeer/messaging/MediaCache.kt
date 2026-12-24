package com.locapeer.messaging

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Clears decrypted copies of received attachments staged for external viewers, including
 * plaintext voice-note files left by older builds. The encrypted database remains the source
 * for any media that can still be opened.
 */
object MediaCache {

    private val _deletions = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    /** Fires after messages have been deleted, wherever that was done, for open chats to drop
     *  the media they hold of them. */
    val deletions: SharedFlow<Unit> = _deletions.asSharedFlow()

    /** Runs on the IO dispatcher: it walks and deletes directory trees. */
    suspend fun clearDecryptedMedia(context: Context) = withContext(Dispatchers.IO) {
        _deletions.tryEmit(Unit)
        MediaUtils.clearThumbnailCache()
        try {
            File(context.cacheDir, "attachments").listFiles()?.forEach { it.deleteRecursively() }
            context.cacheDir.listFiles { _, name -> name.startsWith("play_") && name.endsWith(".m4a") }
                ?.forEach { it.delete() }
        } catch (e: Exception) {
            Log.w("MediaCache", "Failed to clear decrypted media cache", e)
        }
    }

    /**
     * Cleanup after messages are deleted. Unlike [clearDecryptedMedia], it leaves alone a file
     * that was just handed to an external viewer for some other message: only staged copies
     * older than the opened-attachment window are removed. With [thumbnailData] (one deleted
     * image) only that thumbnail is dropped. Thread deletion can clear all thumbnails when it
     * cannot cheaply identify individual images.
     */
    suspend fun forgetDeletedMedia(
        context: Context,
        thumbnailData: String? = null,
        clearAllThumbnails: Boolean = true
    ) {
        _deletions.tryEmit(Unit)
        if (thumbnailData != null) MediaUtils.removeThumbnail(thumbnailData)
        else if (clearAllThumbnails) MediaUtils.clearThumbnailCache()
        sweepOpenedAttachments(context)
        withContext(Dispatchers.IO) {
            try {
                // Plaintext voice-note files left by older builds.
                context.cacheDir.listFiles { _, name -> name.startsWith("play_") && name.endsWith(".m4a") }
                    ?.forEach { it.delete() }
            } catch (e: Exception) {
                Log.w("MediaCache", "Failed to clear old voice-note files", e)
            }
        }
    }

    /**
     * Deletes decrypted attachments staged for an external viewer ("open-*" folders) more than
     * [maxAgeMs] old. A viewer reads the file after the hand-off, so the newest ones are kept;
     * older ones would otherwise sit decrypted on disk until the next retention run.
     */
    suspend fun sweepOpenedAttachments(context: Context, maxAgeMs: Long = OPENED_ATTACHMENT_MAX_AGE_MS) =
        withContext(Dispatchers.IO) {
            val cutoff = System.currentTimeMillis() - maxAgeMs
            try {
                File(context.cacheDir, "attachments")
                    .listFiles { f -> f.isDirectory && f.name.startsWith("open-") && f.lastModified() < cutoff }
                    ?.forEach { it.deleteRecursively() }
            } catch (e: Exception) {
                Log.w("MediaCache", "Failed to sweep opened attachments", e)
            }
        }

    /**
     * Deletes old chat photos and voice-note recordings ("voice_*.m4a") left in the cache when the process died
     * mid-recording or before the send read the file. Recordings are capped at
     * [MediaUtils.MAX_AUDIO_MS], so anything older than [STALE_RECORDING_AGE_MS] can't belong to
     * one still in progress.
     */
    suspend fun sweepStaleRecordings(context: Context) = withContext(Dispatchers.IO) {
        val cutoff = System.currentTimeMillis() - STALE_RECORDING_AGE_MS
        try {
            context.cacheDir
                .listFiles { f -> f.isFile && f.name.startsWith("voice_") && f.name.endsWith(".m4a") && f.lastModified() < cutoff }
                ?.forEach { it.delete() }
            CameraCaptures.sweepStale(context)
        } catch (e: Exception) {
            Log.w("MediaCache", "Failed to sweep stale voice recordings", e)
        }
    }

    private const val STALE_RECORDING_AGE_MS = 5 * 60_000L
    private const val OPENED_ATTACHMENT_MAX_AGE_MS = 10 * 60_000L
}
