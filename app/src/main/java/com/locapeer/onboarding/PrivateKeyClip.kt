package com.locapeer.onboarding

import android.content.ClipData
import android.content.ClipDescription
import android.os.PersistableBundle

/**
 * Clipboard entry for the private key, marked sensitive.
 *
 * Android 13+ shows a preview of copied text. Without [ClipDescription.EXTRA_IS_SENSITIVE]
 * that preview, and any app reading the clipboard, shows the key itself. Marking the clip
 * makes the system hide its contents instead. Separate from the screen so it can be tested
 * without Compose.
 */
internal fun privateKeyClipData(key: String): ClipData =
    ClipData.newPlainText("LocaPeer private key", key).apply {
        description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
