package com.locapeer.messaging

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.locapeer.R
import com.locapeer.data.entity.MessageEntity
import com.locapeer.data.entity.MessageType
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Longest attachment file name, in UTF-8 bytes. File systems stop at 255. */
private const val MAX_FILE_NAME_BYTES = 200

/**
 * Reduces a possibly hostile remote file name to a safe base name. Letters, marks and digits of
 * every script are kept, so a name that isn't in Latin letters survives with its extension;
 * path separators, control and text-direction characters become '_'.
 */
internal fun safeAttachmentName(name: String?): String {
    val base = name?.substringAfterLast('/')?.substringAfterLast('\\')?.trim().orEmpty()
    val cleaned = base.replace(Regex("[^\\p{L}\\p{M}\\p{N}._ -]"), "_").trim('.', '_', ' ')
    if (cleaned.isEmpty()) return "attachment"
    val dot = cleaned.lastIndexOf('.')
    val extension = if (dot > 0 && cleaned.length - dot <= 16) cleaned.substring(dot) else ""
    var stem = cleaned.removeSuffix(extension)
    // Cut whole code points, so a surrogate pair is never split.
    while (stem.isNotEmpty() && (stem + extension).toByteArray().size > MAX_FILE_NAME_BYTES) {
        stem = stem.substring(0, stem.offsetByCodePoints(stem.length, -1))
    }
    return stem + extension
}

/** The name and type offered when saving [msg]'s attachment, or null when it has none. */
internal fun saveTargetOf(msg: MessageEntity): SaveTarget? {
    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(msg.timestamp))
    return when (msg.contentType) {
        MessageType.IMAGE -> SaveTarget("LocaPeer_$stamp.jpg", "image/jpeg")
        MessageType.AUDIO -> SaveTarget("LocaPeer_$stamp.m4a", "audio/mp4")
        MessageType.FILE -> SaveTarget(safeAttachmentName(msg.mediaFilename), viewerSafeMimeType(msg.mediaMimeType))
        else -> null
    }
}

internal data class SaveTarget(val name: String, val mimeType: String)

/** The system "save as" screen. Unlike the stock contract, the type is chosen per file. */
private class SaveDocument : ActivityResultContract<SaveTarget, Uri?>() {
    override fun createIntent(context: Context, input: SaveTarget): Intent =
        Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(input.mimeType)
            .putExtra(Intent.EXTRA_TITLE, input.name)

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? =
        intent?.data.takeIf { resultCode == Activity.RESULT_OK }
}

/** Returns an action that asks where to save a message's attachment, then writes it there. */
@Composable
internal fun rememberAttachmentSaver(vm: MessagingViewModel): (MessageEntity) -> Unit {
    val context = LocalContext.current
    val failed = stringResource(R.string.chat_save_failed)
    // Saveable: the app can be recreated while the system screen is in front.
    var pendingId by rememberSaveable { mutableStateOf<String?>(null) }
    val launcher = rememberLauncherForActivityResult(SaveDocument()) { uri ->
        val id = pendingId
        pendingId = null
        if (uri != null && id != null) vm.saveAttachment(id, uri)
    }
    return { msg ->
        saveTargetOf(msg)?.let { target ->
            pendingId = msg.id
            try {
                launcher.launch(target)
            } catch (_: ActivityNotFoundException) {
                pendingId = null
                Toast.makeText(context, failed, Toast.LENGTH_SHORT).show()
            }
        }
    }
}

/** Puts [text] on the clipboard. Android 13 and later show their own confirmation. */
internal fun copyMessageText(context: Context, text: String, confirmation: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText(null, text))
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        Toast.makeText(context, confirmation, Toast.LENGTH_SHORT).show()
    }
}

/**
 * The words sent along with the location link at [link] in [content], or null when there are none
 * besides [ownLabel], the text this app itself puts in front of a shared location. The link is
 * left out where that keeps the sentence whole; in the middle of one it stays.
 */
internal fun locationCaption(content: String, link: IntRange, ownLabel: String): String? {
    val before = content.substring(0, link.first).trim()
    val after = content.substring(link.last + 1).trim()
    val caption = when {
        after.isEmpty() -> before
        before.isEmpty() -> after
        else -> content
    }
    return caption.takeIf { it.isNotEmpty() && it != ownLabel.trim() }
}

/** [locationCaption] with this app's own label in the current language. */
@Composable
internal fun rememberLocationCaption(content: String, pin: LocationPin?): String? {
    val ownLabel = stringResource(R.string.chat_my_location_message, "")
    return remember(content, pin, ownLabel) { pin?.let { locationCaption(content, it.link, ownLabel) } }
}

/** The body of a text message: a card for a shared location plus any words sent with it. */
@Composable
internal fun TextMessageContent(
    content: String,
    contentColor: Color,
    onNavigateToMap: (Double, Double) -> Unit
) {
    val pin = remember(content) { detectLocationPin(content) }
    val caption = rememberLocationCaption(content, pin)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val text = if (pin == null) content else caption
        if (text != null) {
            LinkifiedText(
                text = text,
                style = MaterialTheme.typography.bodyMedium.copy(color = contentColor),
                onNavigateToMap = onNavigateToMap
            )
        }
        if (pin != null) {
            LocationPinCard(
                lat = pin.lat,
                lng = pin.lng,
                contentColor = contentColor,
                onClick = { onNavigateToMap(pin.lat, pin.lng) }
            )
        }
    }
}
