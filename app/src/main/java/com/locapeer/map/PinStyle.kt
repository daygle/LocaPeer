package com.locapeer.map

import android.graphics.Paint
import com.locapeer.data.dao.HeartbeatDao
import com.locapeer.data.entity.HeartbeatEntity
import com.locapeer.util.nameInitial
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * How a contact chose to look: the [color] of their pin as a hex string, empty for one picked from
 * their name, and the [emoji] on it, empty for the initial of their name.
 */
data class PinStyle(val color: String = "", val emoji: String = "")

/** The style the contact's location came with. */
val HeartbeatEntity.pinStyle: PinStyle get() = PinStyle(pinColor, pinEmoji)

/** The style [peerId]'s last location came with. Locations arrive often; this rarely changes. */
fun HeartbeatDao.observePinStyle(peerId: String): Flow<PinStyle> =
    observeLatestHeartbeat(peerId).map { it?.pinStyle ?: PinStyle() }.distinctUntilChanged()

/** What stands on a contact's circle or pin: their [emoji], if this phone can draw it, or their initial. */
internal fun pinSymbol(name: String, emoji: String): String =
    if (emoji.isNotEmpty() && Paint().hasGlyph(emoji)) emoji else nameInitial(name)
