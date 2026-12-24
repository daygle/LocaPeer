package com.locapeer.messaging

import android.util.LruCache
import com.locapeer.data.dao.MessageDao
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Media bytes of recently shown bubbles, keyed by message id and bounded by size ([maxChars] of
 * Base64), so scrolling back over a photo doesn't re-read it from the database each time.
 */
internal class ChatMediaCache(private val messageDao: MessageDao, maxChars: Int) {
    private val mutex = Mutex()
    private val cache = object : LruCache<String, String>(maxChars) {
        override fun sizeOf(key: String, value: String): Int = value.length
    }

    /** What is cached, for a bubble's first frame. */
    fun peek(messageId: String): String? = cache.get(messageId)

    /** From the cache, else read once from the database. */
    suspend fun load(messageId: String): String? =
        cache.get(messageId) ?: mutex.withLock {
            cache.get(messageId) ?: messageDao.getMediaBase64(messageId)?.also { cache.put(messageId, it) }
        }

    /**
     * Drops the media of messages that are no longer stored; other bubbles stay warm. It waits for
     * a read in progress, so one that began before the deletion can't put the bytes back.
     */
    suspend fun dropDeleted() = mutex.withLock {
        for (ids in cache.snapshot().keys.chunked(500)) {
            val retained = messageDao.existingMessageIds(ids).toHashSet()
            ids.filterNot { it in retained }.forEach { cache.remove(it) }
        }
    }

    fun clear() = cache.evictAll()
}
