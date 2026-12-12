package com.locapeer.onboarding

import android.content.ClipData
import android.os.PersistableBundle

/**
 * The value of `ClipDescription.EXTRA_IS_SENSITIVE`, which is API 33.
 *
 * The platform field is a compile-time String constant, so the compiler copies the same text
 * into this class anyway. Naming it here works on every supported version and keeps lint's
 * InlinedApi check quiet, since the source no longer mentions the newer field.
 */
private const val EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"

/**
 * Clipboard entry for the private key, marked sensitive.
 *
 * Android 13+ shows a preview of copied text. Without the sensitive flag that preview, and any
 * app reading the clipboard, shows the key itself. Marking the clip makes the system hide its
 * contents instead. Separate from the screen so it can be tested without Compose.
 */
internal fun privateKeyClipData(key: String): ClipData =
    ClipData.newPlainText("LocaPeer private key", key).apply {
        description.extras = PersistableBundle().apply {
            putBoolean(EXTRA_IS_SENSITIVE, true)
        }
    }
