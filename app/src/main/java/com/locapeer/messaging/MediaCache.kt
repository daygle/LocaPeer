package com.locapeer.messaging

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Clears decrypted copies of received attachments staged for external viewers, including
 * plaintext voice-note files left by older builds. The encrypted database remains the source
 * for any media that can still be opened.
 */
object MediaCache {

    /** Runs on the IO dispatcher: it walks and deletes directory trees. */
    suspend fun clearDecryptedMedia(context: Context) = withContext(Dispatchers.IO) {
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

    private const val OPENED_ATTACHMENT_MAX_AGE_MS = 10 * 60_000L
}
