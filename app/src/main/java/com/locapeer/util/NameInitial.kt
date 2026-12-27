package com.locapeer.util

import java.text.BreakIterator

/**
 * What stands for [name] on a small circle: its first letter as a capital, or its first emoji,
 * which is more than one Char. "?" for a blank name.
 */
internal fun nameInitial(name: String): String {
    val start = name.trimStart()
    if (start.isEmpty()) return "?"
    val end = BreakIterator.getCharacterInstance().apply { setText(start) }.next()
    val first = start.substring(0, end)
    return first.singleOrNull()?.uppercaseChar()?.toString() ?: first
}
