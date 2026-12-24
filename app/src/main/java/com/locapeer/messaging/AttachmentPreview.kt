package com.locapeer.messaging

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.locapeer.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The ways to add an attachment to a chat. Each ends in the preview, never in a sent message. */
internal class AttachmentActions(
    val pickPhoto: () -> Unit,
    val takePhoto: () -> Unit,
    val pickFile: () -> Unit
)

/**
 * Attachment handling shared by 1:1 and circle chats: the pickers, the camera, and the preview
 * that asks before anything is sent. [onText] receives text for the message box: shared text, or a
 * caption that could not be sent.
 */
@Composable
internal fun rememberAttachmentActions(
    vm: MessagingViewModel,
    conversationId: String,
    target: RecordTarget,
    onText: (String) -> Unit
): AttachmentActions {
    val context = LocalContext.current
    val noCamera = stringResource(R.string.chat_no_camera)
    val currentOnText by rememberUpdatedState(onText)
    fun hold(uris: List<Uri>, isImage: Boolean) {
        if (uris.isNotEmpty()) vm.drafts.put(conversationId, attachmentDraftOf(uris.map { Attachment(it, isImage) }))
    }

    val photoPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(MAX_SHARED_ATTACHMENTS)
    ) { uris -> hold(uris, isImage = true) }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        hold(uris, isImage = false)
    }

    // Saveable: the system may close this app while the camera is in front.
    var captureUri by rememberSaveable { mutableStateOf<Uri?>(null) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { taken ->
        val uri = captureUri
        captureUri = null
        if (uri != null) {
            if (taken) hold(listOf(uri), isImage = true) else CameraCaptures.delete(context, uri)
        }
    }
    fun openCamera() {
        val uri = CameraCaptures.create(context)
        captureUri = uri
        try {
            camera.launch(uri)
        } catch (_: ActivityNotFoundException) {
            captureUri = null
            Toast.makeText(context, noCamera, Toast.LENGTH_SHORT).show()
        }
    }
    // The manifest declares CAMERA for the QR scanner, and Android then refuses to open even the
    // system camera app until it is granted.
    val cameraPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> if (granted) openCamera() }

    val drafts by vm.drafts.drafts.collectAsStateWithLifecycle()
    val draft = drafts[conversationId]
    val returned by vm.drafts.returned.collectAsStateWithLifecycle()
    returned[conversationId]?.let { text ->
        LaunchedEffect(text) { vm.drafts.takeReturned(conversationId)?.let(currentOnText) }
    }
    if (draft != null && draft.attachments.isEmpty()) {
        LaunchedEffect(draft) {
            vm.drafts.remove(conversationId)
            currentOnText(draft.text)
        }
    }
    if (draft != null && draft.attachments.isNotEmpty()) {
        AttachmentPreviewDialog(
            draft = draft,
            onRemove = { vm.drafts.leaveOut(context, conversationId, it) },
            onCompressed = vm.drafts::keepCompressed,
            onSend = { caption ->
                val compressed = vm.drafts.compressedOf(draft.attachments)
                vm.drafts.remove(conversationId)
                vm.sendAttachments(target, draft.attachments, caption, compressed)
            },
            onDismiss = {
                vm.drafts.remove(conversationId)
                draft.attachments.forEach { CameraCaptures.delete(context, it.uri) }
            }
        )
    }

    return AttachmentActions(
        pickPhoto = {
            photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        },
        takePhoto = {
            val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
            if (granted) openCamera() else cameraPermission.launch(Manifest.permission.CAMERA)
        },
        pickFile = { filePicker.launch(arrayOf("*/*")) }
    )
}

private sealed interface Preview {
    data object Loading : Preview
    data class Photo(val bitmap: Bitmap) : Preview
    data class Document(val name: String, val size: Int) : Preview
    data class Problem(@param:StringRes val message: Int) : Preview
}

/** Reads the attachment as it would be sent, so the preview also catches one that can't be. A
 *  photo is handed to [onCompressed] for the sending. */
private suspend fun loadPreview(
    context: Context,
    uri: Uri,
    isImage: Boolean,
    onCompressed: (Uri, String) -> Unit
): Preview =
    if (isImage) withContext(Dispatchers.Default) {
        MediaUtils.compressImageToBase64(context, uri)
            ?.let { base64 -> MediaUtils.decodeBase64ToBitmap(base64)?.also { onCompressed(uri, base64) } }
            ?.let { Preview.Photo(it) }
            ?: Preview.Problem(R.string.chat_file_unreadable)
    } else withContext(Dispatchers.IO) {
        when (val result = MediaUtils.readFileCapped(context, uri)) {
            is MediaUtils.FileReadResult.Ok -> Preview.Document(result.name, result.bytes.size)
            MediaUtils.FileReadResult.TooLarge -> Preview.Problem(R.string.chat_file_too_large)
            MediaUtils.FileReadResult.Error -> Preview.Problem(R.string.chat_file_unreadable)
        }
    }

/** Shows what is about to go out, with an optional caption. One of several can be left out. */
@Composable
private fun AttachmentPreviewDialog(
    draft: AttachmentDraft,
    onRemove: (Attachment) -> Unit,
    onCompressed: (Uri, String) -> Unit,
    onSend: (String) -> Unit,
    onDismiss: () -> Unit
) {
    // Not keyed by the attachments, so leaving one out keeps what was typed.
    var caption by rememberSaveable(draft.text) { mutableStateOf(draft.text) }
    val single = draft.attachments.singleOrNull()
    // Whether a single attachment can be sent. Of several, one that can't says so when it is sent.
    var singleReady by remember(single) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (single != null) {
                    AttachmentPreview(single, maxHeight = 320.dp, onCompressed) { singleReady = it }
                } else {
                    // Lazy: only the photos on screen are read and held in memory.
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(draft.attachments, key = { it.uri.toString() }) { attachment ->
                            Column(
                                modifier = Modifier.width(140.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                AttachmentPreview(attachment, maxHeight = 160.dp, onCompressed)
                                TextButton(onClick = { onRemove(attachment) }) {
                                    Text(stringResource(R.string.common_remove))
                                }
                            }
                        }
                    }
                }
                if (draft.isCut) {
                    Text(
                        stringResource(R.string.chat_share_limit),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                OutlinedTextField(
                    value = caption,
                    onValueChange = { caption = it },
                    placeholder = { Text(stringResource(R.string.chat_caption_hint)) },
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSend(caption.trim()) },
                enabled = single == null || singleReady
            ) { Text(stringResource(R.string.chat_cd_send)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        }
    )
}

/** One attachment as it would be sent. [onLoaded] says whether it can be. */
@Composable
private fun AttachmentPreview(
    attachment: Attachment,
    maxHeight: Dp,
    onCompressed: (Uri, String) -> Unit,
    onLoaded: (Boolean) -> Unit = {}
) {
    val context = LocalContext.current
    val currentOnLoaded by rememberUpdatedState(onLoaded)
    val currentOnCompressed by rememberUpdatedState(onCompressed)
    val preview by produceState<Preview>(Preview.Loading, attachment) {
        val loaded = loadPreview(context, attachment.uri, attachment.isImage) { uri, base64 ->
            currentOnCompressed(uri, base64)
        }
        value = loaded
        currentOnLoaded(loaded is Preview.Photo || loaded is Preview.Document)
    }
    when (val shown = preview) {
        Preview.Loading -> CircularProgressIndicator()
        is Preview.Photo -> Image(
            bitmap = shown.bitmap.asImageBitmap(),
            contentDescription = stringResource(R.string.chat_preview_photo),
            contentScale = ContentScale.Fit,
            modifier = Modifier.heightIn(max = maxHeight)
        )
        is Preview.Document -> Text(
            "${shown.name} (${MediaUtils.formatSize(shown.size)})",
            style = MaterialTheme.typography.bodyLarge
        )
        is Preview.Problem -> Text(
            stringResource(shown.message),
            color = MaterialTheme.colorScheme.error
        )
    }
}
