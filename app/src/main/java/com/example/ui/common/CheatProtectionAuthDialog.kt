package com.example.ui.common

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch

data class PendingLooseningAction(
    val title: String,
    val description: String,
    val onAuthorized: () -> Unit
)

/**
 * No-op TextToolbar that completely suppresses Copy, Paste, Cut, and Select All popups
 * inside the Cheat Protection dialogs.
 */
object EmptyTextToolbar : TextToolbar {
    override val status: TextToolbarStatus = TextToolbarStatus.Hidden

    override fun hide() = Unit

    override fun showMenu(
        rect: Rect,
        onCopyRequested: (() -> Unit)?,
        onPasteRequested: (() -> Unit)?,
        onCutRequested: (() -> Unit)?,
        onSelectAllRequested: (() -> Unit)?
    ) = Unit
}

/**
 * Pure, unit-testable detector for bulk/clipboard paste operations.
 * - Allows deletions/backspaces smoothly.
 * - Rejects any single-event insertion > 2 characters (blocks clipboard bars like Gboard/SwiftKey,
 *   drag-and-drop, and autocomplete dumps).
 * - Rejects 2-character insertions matching system clipboard text (>= 2 chars).
 */
internal fun isBulkOrClipboardPaste(
    previousText: String,
    newText: String,
    clipText: String?
): Boolean {
    if (newText.length <= previousText.length) {
        return false
    }

    val addedCount = newText.length - previousText.length
    if (addedCount > 2) {
        return true
    }

    if (clipText.isNullOrEmpty() || clipText.length < 2) {
        return false
    }

    var prefixLen = 0
    while (prefixLen < previousText.length && prefixLen < newText.length && previousText[prefixLen] == newText[prefixLen]) {
        prefixLen++
    }
    var suffixLen = 0
    while (suffixLen < (previousText.length - prefixLen) &&
        suffixLen < (newText.length - prefixLen) &&
        previousText[previousText.length - 1 - suffixLen] == newText[newText.length - 1 - suffixLen]
    ) {
        suffixLen++
    }
    val insertedSubstring = newText.substring(prefixLen, newText.length - suffixLen)

    if (insertedSubstring.length >= 2) {
        if (clipText == insertedSubstring ||
            clipText == newText ||
            clipText.contains(insertedSubstring) ||
            insertedSubstring.contains(clipText)
        ) {
            return true
        }
    }

    return false
}

/**
 * Filters out pasted, drag-and-dropped, or clipboard-inserted text chunks.
 * Ensures the passphrase can only be typed character-by-character directly from the keyboard.
 */
fun filterOutPaste(
    previousText: String,
    newText: String,
    context: Context,
    onPasteAttemptBlocked: () -> Unit
): String {
    if (newText.length <= previousText.length) {
        return newText
    }

    val clipboard = try {
        context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    } catch (_: Exception) {
        null
    }
    val clipText = try {
        clipboard?.primaryClip?.let { clip ->
            if (clip.itemCount > 0) clip.getItemAt(0)?.text?.toString() else null
        }
    } catch (_: Exception) {
        null
    }

    if (isBulkOrClipboardPaste(previousText, newText, clipText)) {
        onPasteAttemptBlocked()
        return previousText
    }

    return newText
}

@Composable
fun CheatProtectionAuthDialog(
    action: PendingLooseningAction,
    onVerify: suspend (String) -> Boolean,
    onDismiss: () -> Unit,
    savedPassphrase: String? = null
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    var inputPassphrase by remember { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var pasteBlockedNotice by remember { mutableStateOf<String?>(null) }
    var isVerifying by remember { mutableStateOf(false) }

    val hasReferencePassphrase = !savedPassphrase.isNullOrEmpty()
    val isExactMatch = if (hasReferencePassphrase) {
        inputPassphrase == savedPassphrase
    } else {
        inputPassphrase.isNotBlank()
    }
    val showExactMismatchNotice = hasReferencePassphrase &&
        inputPassphrase.length >= (savedPassphrase?.length ?: 0) &&
        !isExactMatch

    val dialogScrollState = rememberScrollState()

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        CompositionLocalProvider(LocalTextToolbar provides EmptyTextToolbar) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .imePadding()
                    .padding(horizontal = 16.dp, vertical = 16.dp),
                contentAlignment = Alignment.Center
            ) {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("cheat_protection_dialog"),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    elevation = CardDefaults.cardElevation(defaultElevation = 6.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(dialogScrollState)
                            .padding(20.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            BoxIcon()
                            Spacer(modifier = Modifier.width(12.dp))
                            Column {
                                Text(
                                    text = "Cheat Protection Lock",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "Passphrase required to loosen restrictions",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(14.dp))

                        // Action Warning Banner
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.2f))
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Text(
                                    text = action.title,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.Bold
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = action.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(14.dp))

                        // Compact Non-Copyable Scrollable Reference Box (when raw passphrase is available)
                        if (hasReferencePassphrase && savedPassphrase != null) {
                            Text(
                                text = "Your saved passphrase — scroll & type verbatim (copy disabled):",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            Spacer(modifier = Modifier.height(6.dp))

                            NonCopyablePassphraseReferenceBox(
                                passphrase = savedPassphrase,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("cheat_protection_reference_box")
                            )

                            Spacer(modifier = Modifier.height(12.dp))
                        } else {
                            Text(
                                text = "Type your 600–1,000 character passphrase (copy-paste is disabled):",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                        }

                        // Manual Typing Input Box (Copy/Paste/Autocomplete Disabled)
                        OutlinedTextField(
                            value = inputPassphrase,
                            onValueChange = { incoming ->
                                val filtered = filterOutPaste(
                                    previousText = inputPassphrase,
                                    newText = incoming,
                                    context = context,
                                    onPasteAttemptBlocked = {
                                        pasteBlockedNotice = "Copy-paste is disabled. Type each character manually."
                                    }
                                )
                                if (filtered != inputPassphrase) {
                                    pasteBlockedNotice = null
                                }
                                inputPassphrase = filtered
                                errorMessage = null
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 104.dp, max = 160.dp)
                                .testTag("cheat_protection_input")
                                .onPreviewKeyEvent { keyEvent ->
                                    if (keyEvent.type == KeyEventType.KeyDown) {
                                        val isCtrlOrMeta = keyEvent.isCtrlPressed || keyEvent.isMetaPressed
                                        val isPasteShortcut = keyEvent.key == Key.Paste ||
                                            (isCtrlOrMeta && (keyEvent.key == Key.V || keyEvent.utf16CodePoint == 'v'.code || keyEvent.utf16CodePoint == 'V'.code))
                                        if (isPasteShortcut) {
                                            pasteBlockedNotice = "Copy-paste is disabled. Type each character manually."
                                            true
                                        } else {
                                            false
                                        }
                                    } else {
                                        false
                                    }
                                },
                            placeholder = {
                                Text(
                                    text = "Type full passphrase manually...",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
                                )
                            },
                            keyboardOptions = KeyboardOptions(
                                autoCorrectEnabled = false,
                                capitalization = KeyboardCapitalization.None,
                                keyboardType = KeyboardType.Text
                            ),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = if (showExactMismatchNotice || errorMessage != null) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.primary
                                },
                                unfocusedBorderColor = if (showExactMismatchNotice || errorMessage != null) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.outline
                                },
                                focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.25f),
                                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.2f),
                                focusedTextColor = MaterialTheme.colorScheme.onSurface,
                                unfocusedTextColor = MaterialTheme.colorScheme.onSurface
                            ),
                            shape = RoundedCornerShape(12.dp),
                            isError = showExactMismatchNotice || errorMessage != null
                        )

                        Spacer(modifier = Modifier.height(6.dp))

                        // Character Counter + Subtle Exact-Match Status
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (hasReferencePassphrase && savedPassphrase != null) {
                                    "${inputPassphrase.length} / ${savedPassphrase.length} characters"
                                } else {
                                    "${inputPassphrase.length} characters entered"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (hasReferencePassphrase && isExactMatch) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                fontWeight = if (hasReferencePassphrase && isExactMatch) FontWeight.Bold else FontWeight.Normal,
                                modifier = Modifier.testTag("cheat_protection_char_counter")
                            )

                            if (showExactMismatchNotice) {
                                Text(
                                    text = "Exact match required",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.testTag("cheat_protection_mismatch_notice")
                                )
                            }
                        }

                        if (pasteBlockedNotice != null) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = pasteBlockedNotice ?: "",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                fontWeight = FontWeight.Medium
                            )
                        }

                        if (errorMessage != null) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = errorMessage ?: "",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                fontWeight = FontWeight.Medium
                            )
                        }

                        Spacer(modifier = Modifier.height(16.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedButton(
                                onClick = onDismiss,
                                modifier = Modifier
                                    .weight(1f)
                                    .defaultMinSize(minHeight = 48.dp)
                                    .testTag("cheat_protection_cancel_button"),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text("Cancel")
                            }

                            Spacer(modifier = Modifier.width(12.dp))

                            Button(
                                onClick = {
                                    if (inputPassphrase.isBlank()) {
                                        errorMessage = "Passphrase cannot be empty."
                                        return@Button
                                    }
                                    if (hasReferencePassphrase && !isExactMatch) {
                                        errorMessage = "Exact match required."
                                        return@Button
                                    }
                                    isVerifying = true
                                    errorMessage = null
                                    coroutineScope.launch {
                                        val matches = onVerify(inputPassphrase)
                                        isVerifying = false
                                        if (matches) {
                                            action.onAuthorized()
                                            onDismiss()
                                        } else {
                                            errorMessage = "Exact match required. Action not authorized."
                                        }
                                    }
                                },
                                enabled = !isVerifying && isExactMatch,
                                modifier = Modifier
                                    .weight(1f)
                                    .defaultMinSize(minHeight = 48.dp)
                                    .testTag("cheat_protection_confirm_button"),
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error,
                                    contentColor = MaterialTheme.colorScheme.onError,
                                    disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                                    disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                                )
                            ) {
                                Text(if (isVerifying) "Verifying..." else "Authorize")
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Compact, recessed, theme-aware scrollable reference box displaying the saved passphrase
 * inside a plain Text composable (never wrapped in SelectionContainer) with a thin right-edge
 * scrollbar indicator and bottom fade cue when more text is available below.
 */
@Composable
private fun NonCopyablePassphraseReferenceBox(
    passphrase: String,
    modifier: Modifier = Modifier
) {
    val refScrollState = rememberScrollState()
    val containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
    val fadeEndColor = MaterialTheme.colorScheme.surfaceVariant
    val thumbColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
    val trackColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)

    Surface(
        modifier = modifier.heightIn(min = 68.dp, max = 92.dp),
        shape = RoundedCornerShape(12.dp),
        color = containerColor,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .drawWithContent {
                    drawContent()
                    val maxScroll = refScrollState.maxValue
                    if (maxScroll > 0) {
                        val trackPaddingV = 8.dp.toPx()
                        val trackWidth = 3.dp.toPx()
                        val trackX = size.width - trackWidth - 5.dp.toPx()
                        val trackHeight = (size.height - (trackPaddingV * 2f)).coerceAtLeast(12f)

                        drawRoundRect(
                            color = trackColor,
                            topLeft = Offset(trackX, trackPaddingV),
                            size = Size(trackWidth, trackHeight),
                            cornerRadius = CornerRadius(trackWidth / 2f, trackWidth / 2f)
                        )

                        val visibleFraction = (size.height / (size.height + maxScroll.toFloat())).coerceIn(0.18f, 0.85f)
                        val thumbHeight = (trackHeight * visibleFraction).coerceAtLeast(16.dp.toPx())
                        val scrollFraction = (refScrollState.value.toFloat() / maxScroll.toFloat()).coerceIn(0f, 1f)
                        val thumbY = trackPaddingV + ((trackHeight - thumbHeight) * scrollFraction)

                        drawRoundRect(
                            color = thumbColor,
                            topLeft = Offset(trackX, thumbY),
                            size = Size(trackWidth, thumbHeight),
                            cornerRadius = CornerRadius(trackWidth / 2f, trackWidth / 2f)
                        )
                    }
                }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(refScrollState)
                    .padding(start = 12.dp, top = 10.dp, end = 16.dp, bottom = 12.dp)
            ) {
                Text(
                    text = passphrase,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.testTag("cheat_protection_reference_text")
                )
            }

            if (refScrollState.canScrollForward) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(18.dp)
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(
                                    Color.Transparent,
                                    fadeEndColor.copy(alpha = 0.85f)
                                )
                            )
                        )
                )
            }
        }
    }
}

@Composable
private fun BoxIcon() {
    Surface(
        modifier = Modifier.size(40.dp),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.errorContainer
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = Icons.Default.Lock,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@Composable
fun CheatProtectionSetupDialog(
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var passphrase by remember { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var pasteBlockedNotice by remember { mutableStateOf<String?>(null) }

    val length = passphrase.length
    val isLengthValid = length in 600..1000
    val setupScrollState = rememberScrollState()

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        CompositionLocalProvider(LocalTextToolbar provides EmptyTextToolbar) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .imePadding()
                    .padding(horizontal = 16.dp, vertical = 16.dp),
                contentAlignment = Alignment.Center
            ) {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("cheat_protection_setup_dialog"),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    elevation = CardDefaults.cardElevation(defaultElevation = 6.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(setupScrollState)
                            .padding(24.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Surface(
                                modifier = Modifier.size(40.dp),
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.primaryContainer
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Default.Lock,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column {
                                Text(
                                    text = "Set Cheat Protection",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "600 to 1,000 character passphrase",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(14.dp))

                        Text(
                            text = "Any loosening of rules will display this passphrase in a small non-copyable reference box and require you to manually retype it verbatim. Copy-paste is strictly disabled.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        Spacer(modifier = Modifier.height(12.dp))

                        OutlinedTextField(
                            value = passphrase,
                            onValueChange = { incoming ->
                                val filtered = filterOutPaste(
                                    previousText = passphrase,
                                    newText = incoming,
                                    context = context,
                                    onPasteAttemptBlocked = {
                                        pasteBlockedNotice = "Copy-paste is disabled. Passphrase must be typed manually."
                                    }
                                )
                                if (filtered != passphrase) {
                                    pasteBlockedNotice = null
                                }
                                passphrase = filtered
                                errorMessage = null
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 140.dp, max = 200.dp)
                                .testTag("cheat_setup_passphrase_input")
                                .onPreviewKeyEvent { keyEvent ->
                                    if (keyEvent.type == KeyEventType.KeyDown) {
                                        val isCtrlOrMeta = keyEvent.isCtrlPressed || keyEvent.isMetaPressed
                                        val isPasteShortcut = keyEvent.key == Key.Paste ||
                                            (isCtrlOrMeta && (keyEvent.key == Key.V || keyEvent.utf16CodePoint == 'v'.code || keyEvent.utf16CodePoint == 'V'.code))
                                        if (isPasteShortcut) {
                                            pasteBlockedNotice = "Copy-paste is disabled. Passphrase must be typed manually."
                                            true
                                        } else {
                                            false
                                        }
                                    } else {
                                        false
                                    }
                                },
                            keyboardOptions = KeyboardOptions(
                                autoCorrectEnabled = false,
                                capitalization = KeyboardCapitalization.None,
                                keyboardType = KeyboardType.Text
                            ),
                            placeholder = { Text("Type passphrase manually (min 600 chars)...") },
                            shape = RoundedCornerShape(12.dp),
                            isError = length > 0 && !isLengthValid
                        )

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "$length / 1000 characters",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = when {
                                    length == 0 -> MaterialTheme.colorScheme.onSurfaceVariant
                                    isLengthValid -> MaterialTheme.colorScheme.primary
                                    else -> MaterialTheme.colorScheme.error
                                }
                            )
                            Text(
                                text = if (length < 600) "${600 - length} more needed" else if (length > 1000) "${length - 1000} too many" else "Length valid",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isLengthValid) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                            )
                        }

                        if (pasteBlockedNotice != null) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = pasteBlockedNotice ?: "",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                fontWeight = FontWeight.Medium
                            )
                        }

                        if (errorMessage != null) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = errorMessage ?: "",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }

                        Spacer(modifier = Modifier.height(20.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedButton(
                                onClick = onDismiss,
                                modifier = Modifier
                                    .weight(1f)
                                    .defaultMinSize(minHeight = 48.dp)
                                    .testTag("cheat_setup_cancel_button"),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text("Cancel")
                            }

                            Spacer(modifier = Modifier.width(12.dp))

                            Button(
                                onClick = {
                                    if (!isLengthValid) {
                                        errorMessage = "Passphrase must be between 600 and 1,000 characters."
                                        return@Button
                                    }
                                    onConfirm(passphrase)
                                },
                                enabled = isLengthValid,
                                modifier = Modifier
                                    .weight(1f)
                                    .defaultMinSize(minHeight = 48.dp)
                                    .testTag("cheat_setup_save_button"),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text("Enable Lock")
                            }
                        }
                    }
                }
            }
        }
    }
}
