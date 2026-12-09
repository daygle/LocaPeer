package com.locapeer.messaging

import android.content.Context
import android.util.Log
import java.io.File

/**
 * Clears decrypted copies of received attachments staged for external viewers, including
 * plaintext voice-note files left by older builds. The encrypted database remains the source
 * for any media that can still be opened.
 */
object MediaCache {

    fun clearDecryptedMedia(context: Context) {
        MediaUtils.clearThumbnailCache()
        try {
            File(context.cacheDir, "attachments").listFiles()?.forEach { it.deleteRecursively() }
            context.cacheDir.listFiles { _, name -> name.startsWith("play_") && name.endsWith(".m4a") }
                ?.forEach { it.delete() }
        } catch (e: Exception) {
            Log.w("MediaCache", "Failed to clear decrypted media cache", e)
        }
    }
}
