package com.locapeer.data

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper

/**
 * Builds the real open-helper factory on the first use of the database rather than when Room is
 * set up. Room is set up on the main thread at app start, while the first use is on one of its own
 * threads, so slow work in [factory] (unwrapping the database key, or encrypting a database from an
 * earlier version) doesn't hold up the start. If [factory] throws, the next use tries again.
 */
internal class DeferredOpenHelperFactory(
    private val factory: () -> SupportSQLiteOpenHelper.Factory
) : SupportSQLiteOpenHelper.Factory {
    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper =
        DeferredOpenHelper(configuration.name) { factory().create(configuration) }
}

private class DeferredOpenHelper(
    override val databaseName: String?,
    private val create: () -> SupportSQLiteOpenHelper
) : SupportSQLiteOpenHelper {
    // All guarded by this object's lock, so two first uses can't prepare the database twice.
    private var helper: SupportSQLiteOpenHelper? = null
    private var writeAheadLogging: Boolean? = null
    private var closed = false

    @Synchronized
    private fun helper(): SupportSQLiteOpenHelper {
        // Opening it again after "erase all data" closed it would create the deleted files anew.
        check(!closed) { "The database is closed" }
        return helper ?: create().also { created ->
            writeAheadLogging?.let { created.setWriteAheadLoggingEnabled(it) }
            helper = created
        }
    }

    override val writableDatabase: SupportSQLiteDatabase get() = helper().writableDatabase
    override val readableDatabase: SupportSQLiteDatabase get() = helper().readableDatabase

    @Synchronized
    override fun setWriteAheadLoggingEnabled(enabled: Boolean) {
        writeAheadLogging = enabled
        helper?.setWriteAheadLoggingEnabled(enabled)
    }

    @Synchronized
    override fun close() {
        closed = true
        helper?.close()
    }
}
