package com.locapeer.util

import android.annotation.SuppressLint
import android.content.Context

/**
 * Empties the SharedPreferences file [name] and throws if that did not reach the disk. For the
 * identity erase, which must not finish while old data is left. The KTX `edit` hides the result.
 */
@SuppressLint("UseKtx")
internal fun clearPreferencesOrThrow(context: Context, name: String) {
    val editor = context.getSharedPreferences(name, Context.MODE_PRIVATE).edit()
    check(editor.clear().commit()) { "Could not clear $name" }
}
