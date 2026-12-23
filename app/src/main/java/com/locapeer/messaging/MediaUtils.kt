package com.locapeer.messaging

import android.content.Context
import android.graphics.Bitmap
import androidx.core.graphics.scale
import androidx.exifinterface.media.ExifInterface
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import android.util.Log
import android.util.LruCache
import android.webkit.MimeTypeMap
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Image compression + Base64 helpers for inline media messages. Images are aggressively downscaled
 * and JPEG-compressed under [MAX_IMAGE_BYTES] so the Base64 payload fits comfortably inside one
 * gift-wrapped DM (each recipient gets their own encrypted copy). Audio arrives already compressed from
 * MediaRecorder, so it only needs Base64.
 */
object MediaUtils {
    private const val TAG = "MediaUtils"

    /** Longest-side cap in px after downscaling. */
    const val MAX_IMAGE_DIM = 1280
    /** Hard cap on compressed JPEG bytes before Base64 (~150 KB). */
    const val MAX_IMAGE_BYTES = 150 * 1024
    /** Cap on voice-note length. Each fan-out to a circle member ships its own gift-wrapped
     *  copy. 10 s at 24 kbps is ~35 KB of audio (~47 KB after Base64), which gift wrapping
     *  roughly triples on the wire: still well under common relay event limits. Recording
     *  auto-stops here. */
    const val MAX_AUDIO_MS = 10 * 1000L

    /** Hard cap on a raw file attachment before Base64 (~100 KB). Unlike images, files can't be
     *  transcoded down, so anything larger is rejected outright rather than shrunk. 100 KB raw
     *  encodes to ~133 KB Base64, staying below the image payload budget while still fitting a
     *  per-recipient circle fan-out on the tighter relays. */
    const val MAX_FILE_BYTES = 100 * 1024

    /** Result of reading a picked file: the bytes, or a distinct reason so the UI can show the
     *  right message ("too large" vs "couldn't read"). */
    sealed interface FileReadResult {
        data class Ok(val bytes: ByteArray, val name: String, val mimeType: String) : FileReadResult
        object TooLarge : FileReadResult
        object Error : FileReadResult
    }

    /**
     * Reads [uri] into memory only if it is at most [MAX_FILE_BYTES], resolving a display name and
     * MIME type along the way. At most one chunk is read past the cap - enough to know the file
     * won't fit, without loading it fully. Call off the main thread.
     */
    fun readFileCapped(context: Context, uri: Uri): FileReadResult {
        val name = displayName(context, uri)
        val mime = mimeType(context, uri, name)
        val stream = try {
            context.contentResolver.openInputStream(uri)
        } catch (e: Exception) {
            return FileReadResult.Error
        } ?: return FileReadResult.Error
        return readAttachment(stream, name, mime)
    }

    internal fun readAttachment(stream: java.io.InputStream, name: String, mime: String): FileReadResult =
        try {
            // Keep close() inside the guard too. A provider may fail at any point.
            stream.use { input ->
                val buffer = ByteArrayOutputStream()
                val chunk = ByteArray(16 * 1024)
                while (true) {
                    val read = input.read(chunk)
                    if (read == -1) break
                    // Zero is not EOF. Never deliver a truncated attachment as a success.
                    if (read <= 0) return@use FileReadResult.Error
                    if (buffer.size() + read > MAX_FILE_BYTES) return@use FileReadResult.TooLarge
                    buffer.write(chunk, 0, read)
                }
                if (buffer.size() == 0) FileReadResult.Error
                else FileReadResult.Ok(buffer.toByteArray(), name, mime)
            }
        } catch (_: Exception) {
            FileReadResult.Error
        }

    /** Best-effort display name for a content Uri, falling back to a generic label. */
    private fun displayName(context: Context, uri: Uri): String {
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val n = c.getString(idx)
                        if (!n.isNullOrBlank()) return n
                    }
                }
            }
        } catch (e: Exception) {
            // fall through to the Uri-path / generic fallback
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "file"
    }

    /** Resolves a MIME type from the resolver, or the filename extension, defaulting to octet-stream. */
    private fun mimeType(context: Context, uri: Uri, name: String): String {
        // getType() throws for a revoked or hostile provider; fall back to the extension.
        val resolved = try {
            context.contentResolver.getType(uri)
        } catch (_: Exception) {
            null
        }
        resolved?.takeIf { it.isNotBlank() }?.let { return it }
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        if (ext.isNotEmpty()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
        }
        return "application/octet-stream"
    }

    /** Approximate decoded byte length of a NO_WRAP Base64 string without allocating the bytes -
     *  good enough for a size label on a file bubble. */
    fun approxDecodedSize(base64: String): Int {
        val padding = when {
            base64.endsWith("==") -> 2
            base64.endsWith("=") -> 1
            else -> 0
        }
        return (base64.length / 4 * 3 - padding).coerceAtLeast(0)
    }

    /** Compact human-readable size (e.g. "12 KB", "980 B") for a file bubble. */
    fun formatSize(bytes: Int): String = when {
        bytes >= 1024 -> "${(bytes + 512) / 1024} KB"
        else -> "$bytes B"
    }

    /**
     * Loads [uri], downscales the longest side to [MAX_IMAGE_DIM], and JPEG-compresses, lowering
     * quality and then size until the result is under [MAX_IMAGE_BYTES]. Returns Base64 (NO_WRAP),
     * or null if the image can't be read. Call off the main thread.
     */
    fun compressImageToBase64(context: Context, uri: Uri): String? = try {
        compressImageToBase64OrThrow(context, uri)
    } catch (e: Exception) {
        // A picker grant can lapse (SecurityException) or a provider can throw
        // (FileNotFoundException, remote-provider failure). Callers run in a coroutine, so an
        // escaped exception would kill the process instead of showing "couldn't read file".
        Log.w(TAG, "Could not read image for sending", e)
        null
    } catch (e: OutOfMemoryError) {
        // A huge or hostile image can exhaust the heap during decode/scale/compress; report it
        // as an unreadable image instead of crashing the app.
        Log.w(TAG, "Not enough memory to compress image for sending", e)
        null
    }

    private fun compressImageToBase64OrThrow(context: Context, uri: Uri): String? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        // A bounds-only decode returns null even for a valid image.
        val source = context.contentResolver.openInputStream(uri) ?: return null
        source.use { BitmapFactory.decodeStream(it, null, bounds) }
        val srcW = bounds.outWidth
        val srcH = bounds.outHeight
        if (srcW <= 0 || srcH <= 0) return null

        // Cheap power-of-two downsample during decode to avoid loading a huge bitmap into memory.
        var sample = 1
        while (srcW / sample > MAX_IMAGE_DIM * 2 || srcH / sample > MAX_IMAGE_DIM * 2) sample *= 2
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        var bmp = context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, decodeOpts)
        } ?: return null

        try {
            val exifMatrix = getExifMatrix(context, uri)
            if (!exifMatrix.isIdentity) {
                val oriented = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, exifMatrix, true)
                if (oriented !== bmp) bmp.recycle()
                bmp = oriented
            }

            val longest = maxOf(bmp.width, bmp.height)
            if (longest > MAX_IMAGE_DIM) {
                val scale = MAX_IMAGE_DIM.toFloat() / longest
                val scaled = bmp.scale(
                    (bmp.width * scale).toInt().coerceAtLeast(1),
                    (bmp.height * scale).toInt().coerceAtLeast(1),
                    true
                )
                if (scaled !== bmp) bmp.recycle()
                bmp = scaled
            }

            var quality = 70
            while (true) {
                val out = ByteArrayOutputStream()
                // A failed encode leaves the buffer empty; sending that would deliver a blank
                // attachment the receiver rejects, so stop and report it instead.
                if (!bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)) return null
                val encoded = out.toByteArray()
                if (encoded.isEmpty()) return null
                if (encoded.size <= MAX_IMAGE_BYTES) return Base64.encodeToString(encoded, Base64.NO_WRAP)
                if (quality > 30) {
                    quality -= 10
                } else {
                    // Very detailed or noisy: a smaller picture fits where lower quality doesn't.
                    val smaller = bmp.scale((bmp.width * 3 / 4).coerceAtLeast(1), (bmp.height * 3 / 4).coerceAtLeast(1), true)
                    if (smaller !== bmp) bmp.recycle()
                    bmp = smaller
                }
            }
        } finally {
            bmp.recycle()
        }
    }

    /**
     * The transform that puts the image upright for its EXIF orientation. All eight values are
     * handled: the four rotations, plus the four mirrored ones (front-camera and some OEM
     * captures) that a plain rotation used to send sideways and back to front.
     */
    private fun getExifMatrix(context: Context, uri: Uri): android.graphics.Matrix {
        val orientation = try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
                )
            } ?: ExifInterface.ORIENTATION_NORMAL
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        return orientationMatrix(orientation)
    }

    internal fun orientationMatrix(orientation: Int): android.graphics.Matrix =
        android.graphics.Matrix().apply {
            when (orientation) {
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> postScale(-1f, 1f)
                ExifInterface.ORIENTATION_ROTATE_180 -> postRotate(180f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> postScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> {
                    postRotate(90f)
                    postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_ROTATE_90 -> postRotate(90f)
                ExifInterface.ORIENTATION_TRANSVERSE -> {
                    postRotate(-90f)
                    postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_ROTATE_270 -> postRotate(-90f)
                else -> Unit
            }
        }

    /** Longest side a received image is decoded at for the full-screen viewer. */
    const val MAX_VIEW_DIM = 2048
    /** Longest side for the in-chat thumbnail (shown at most 240x320 dp). */
    const val THUMBNAIL_DIM = 720

    // Decoded thumbnails, so scrolling a conversation back and forth doesn't re-decode every
    // photo bubble. Keyed by the Base64 payload (String caches its hash after first use).
    private val thumbnailCache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        // The key is the whole Base64 payload (up to ~400 KB of chars), so it is part of the
        // retained size; counting bitmaps alone let the cache hold about twice its budget.
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount + key.length * 2
    }

    /** Evict plaintext image data after deletion; visible bitmaps must not be recycled here. */
    fun clearThumbnailCache() = thumbnailCache.evictAll()

    /** Drops the decoded thumbnail of one image, keyed like [decodeThumbnail]. */
    fun removeThumbnail(data: String) {
        thumbnailCache.remove(data)
    }

    fun cachedThumbnail(data: String): Bitmap? = thumbnailCache.get(data)

    // Fixed lock buckets keep callers for one payload on the same monitor, even after a
    // failed decode or cache eviction. Different payloads can decode in parallel.
    private val thumbnailDecodeLocks = Array(32) { Any() }

    /** Decodes a chat thumbnail off the main thread and caches it. */
    fun decodeThumbnail(data: String): Bitmap? {
        cachedThumbnail(data)?.let { return it }
        val bucket = (data.hashCode() and Int.MAX_VALUE) % thumbnailDecodeLocks.size
        return synchronized(thumbnailDecodeLocks[bucket]) {
            cachedThumbnail(data)
                ?: decodeBase64ToBitmap(data, THUMBNAIL_DIM)?.also { thumbnailCache.put(data, it) }
        }
    }

    /**
     * Decodes a received Base64 image, downsampled so its longest side is at most [maxDim].
     * The bytes come from a remote contact: a small, highly compressible JPEG can declare
     * enormous dimensions, and decoding it at full size would exhaust the heap. Reading the
     * bounds first and sub-sampling during decode keeps memory proportional to [maxDim].
     */
    fun decodeBase64ToBitmap(data: String, maxDim: Int = MAX_VIEW_DIM): Bitmap? = try {
        val bytes = Base64.decode(data, Base64.NO_WRAP)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (maxDim <= 0 || bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            null
        } else {
            // Sub-sample until each side is at most [maxDim]. The old stop rule compared with
            // twice [maxDim], so a large photo decoded at up to 4095 px per side: four times
            // the pixels, and four times the memory, the caller asked for.
            var sample = 1
            val longest = maxOf(bounds.outWidth, bounds.outHeight)
            while (longest > maxDim.toLong() * sample) {
                check(sample <= Int.MAX_VALUE / 2)
                sample *= 2
            }
            BitmapFactory.decodeByteArray(
                bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample }
            )
        }
    } catch (e: Exception) {
        null
    } catch (e: OutOfMemoryError) {
        null
    }

    fun encodeBase64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)

    fun decodeBase64(data: String): ByteArray? = try {
        Base64.decode(data, Base64.NO_WRAP)
    } catch (e: Exception) {
        null
    }
}
