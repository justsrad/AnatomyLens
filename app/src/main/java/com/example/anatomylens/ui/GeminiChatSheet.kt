package com.example.anatomylens.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CenterFocusStrong
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.SuggestionChipDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.example.anatomylens.ai.AiBackendSource
import com.example.anatomylens.ai.AnatomyStructureEntry
import com.example.anatomylens.ai.ChatMessage
import com.example.anatomylens.ai.GeminiKeyStore

/**
 * Collapsible bottom-sheet overlay for chatting with Gemini AI while keeping the top ~54% of the
 * screen unobstructed so the zoomed 3D anatomy remains visible above it.
 */
@Composable
fun GeminiChatSheet(
    messages: List<ChatMessage>,
    isThinking: Boolean,
    statusText: String,
    minimized: Boolean,
    hasApiKey: Boolean,
    onToggleMinimized: () -> Unit,
    onClose: () -> Unit,
    onSendQuestion: (String) -> Unit,
    onFocusStructure: (AnatomyStructureEntry) -> Unit,
    onOpenKeySettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var draft by rememberSaveable { mutableStateOf("") }
    val listState = rememberLazyListState()

    // Automatically scroll to the newest message whenever a message or thinking state arrives.
    LaunchedEffect(messages.size, isThinking) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }

    Surface(
        color = Color(0xEB101418),
        contentColor = Color.White,
        shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp),
        modifier = modifier
            .fillMaxWidth()
            .then(if (minimized) Modifier else Modifier.fillMaxHeight(0.46f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 12.dp, vertical = 6.dp),
        ) {
            // --- Header bar: title, backend status pill, key settings, minimize, and close
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onToggleMinimized() }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Default.AutoAwesome,
                    contentDescription = "Gemini AI",
                    tint = Color(0xFF7FDBFF),
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Gemini Anatomy Tutor",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = Color.White,
                    modifier = Modifier.weight(1f),
                )
                // Compact badge showing active Gemini backend mode (tappable to configure key).
                val latestSource = messages.lastOrNull { !it.isUser }?.source
                val badgeText = when {
                    hasApiKey -> "Cloud Gemini"
                    latestSource == AiBackendSource.ON_DEVICE_NANO -> "On-Device Nano"
                    else -> "Add Free Key"
                }
                Surface(
                    color = if (hasApiKey || latestSource == AiBackendSource.ON_DEVICE_NANO) {
                        Color(0x337FDBFF)
                    } else {
                        Color(0x33FFB74D)
                    },
                    shape = RoundedCornerShape(50),
                    modifier = Modifier.clickable { onOpenKeySettings() },
                ) {
                    Text(
                        text = badgeText,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (hasApiKey || latestSource == AiBackendSource.ON_DEVICE_NANO) {
                            Color(0xFF9BE7FF)
                        } else {
                            Color(0xFFFFD54F)
                        },
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
                IconButton(onClick = onOpenKeySettings, modifier = Modifier.size(34.dp)) {
                    Icon(
                        imageVector = Icons.Default.Key,
                        contentDescription = "Configure Gemini API Key",
                        tint = Color.White.copy(alpha = 0.78f),
                        modifier = Modifier.size(18.dp),
                    )
                }
                IconButton(onClick = onToggleMinimized, modifier = Modifier.size(34.dp)) {
                    Icon(
                        imageVector = if (minimized) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = if (minimized) "Expand chat" else "Minimize chat",
                        tint = Color.White.copy(alpha = 0.85f),
                    )
                }
                IconButton(onClick = onClose, modifier = Modifier.size(34.dp)) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close chat",
                        tint = Color.White.copy(alpha = 0.85f),
                    )
                }
            }

            if (minimized) {
                return@Column
            }

            HorizontalDivider(color = Color.White.copy(alpha = 0.12f))

            // --- Conversation list (or starter prompts when empty)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                if (messages.isEmpty()) {
                    StarterPromptsView(
                        onPickPrompt = onSendQuestion,
                        modifier = Modifier.align(Alignment.Center),
                    )
                } else {
                    LazyColumn(
                        state = listState,
                        contentPadding = PaddingValues(vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        items(messages, key = { it.id }) { msg ->
                            ChatBubbleItem(
                                message = msg,
                                onFocusStructure = onFocusStructure,
                                onFollowUp = onSendQuestion,
                                onOpenKeySettings = onOpenKeySettings,
                            )
                        }
                        if (isThinking) {
                            item(key = "thinking-indicator") {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                                ) {
                                    CircularProgressIndicator(
                                        strokeWidth = 2.dp,
                                        color = Color(0xFF7FDBFF),
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = statusText.ifEmpty { "Thinking…" },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = Color.White.copy(alpha = 0.72f),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // --- Question input bar
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 2.dp),
            ) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    placeholder = {
                        Text(
                            text = "Ask about any bone, muscle, or tendon…",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White.copy(alpha = 0.5f),
                        )
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(
                        onSend = {
                            val trimmed = draft.trim()
                            if (trimmed.isNotEmpty() && !isThinking) {
                                draft = ""
                                onSendQuestion(trimmed)
                            }
                        },
                    ),
                    shape = RoundedCornerShape(24.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = Color(0xFF7FDBFF),
                        unfocusedBorderColor = Color.White.copy(alpha = 0.28f),
                        focusedContainerColor = Color(0xFF1A2028),
                        unfocusedContainerColor = Color(0xFF1A2028),
                        cursorColor = Color(0xFF7FDBFF),
                    ),
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(6.dp))
                IconButton(
                    onClick = {
                        val trimmed = draft.trim()
                        if (trimmed.isNotEmpty() && !isThinking) {
                            draft = ""
                            onSendQuestion(trimmed)
                        }
                    },
                    enabled = draft.isNotBlank() && !isThinking,
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Send,
                        contentDescription = "Send question",
                        tint = if (draft.isNotBlank() && !isThinking) {
                            Color(0xFF7FDBFF)
                        } else {
                            Color.White.copy(alpha = 0.35f)
                        },
                    )
                }
            }
        }
    }
}

/**
 * Starter suggestions displayed before the user asks their first question.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StarterPromptsView(
    onPickPrompt: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val starters = remember {
        listOf(
            "Where is the Achilles tendon?",
            "Explain the rotator cuff muscles",
            "Show me the femur & its function",
            "Which wrist bone fractures in a fall?",
        )
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.Start,
    ) {
        Text(
            text = "Ask any anatomy question — I will zoom the 3D model right to the part and explain it.",
            style = MaterialTheme.typography.bodySmall,
            color = Color.White.copy(alpha = 0.8f),
        )
        Spacer(Modifier.height(10.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            starters.forEach { prompt ->
                SuggestionChip(
                    onClick = { onPickPrompt(prompt) },
                    label = {
                        Text(
                            text = prompt,
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White,
                        )
                    },
                    colors = SuggestionChipDefaults.suggestionChipColors(
                        containerColor = Color(0xFF1F2933),
                    ),
                    border = SuggestionChipDefaults.suggestionChipBorder(
                        enabled = true,
                        borderColor = Color(0xFF7FDBFF).copy(alpha = 0.4f),
                    ),
                )
            }
        }
    }
}

/**
 * Renders a single user or AI chat bubble, along with clickable 3D structure jump chips and
 * follow-up expansion chips.
 */
@Composable
private fun ChatBubbleItem(
    message: ChatMessage,
    onFocusStructure: (AnatomyStructureEntry) -> Unit,
    onFollowUp: (String) -> Unit,
    onOpenKeySettings: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (message.isUser) Alignment.End else Alignment.Start,
    ) {
        val bubbleColor = if (message.isUser) Color(0xFF1E4E68) else Color(0xFF1A2028)
        Box(
            modifier = Modifier
                .widthIn(max = 330.dp)
                .clip(
                    RoundedCornerShape(
                        topStart = 16.dp,
                        topEnd = 16.dp,
                        bottomStart = if (message.isUser) 16.dp else 4.dp,
                        bottomEnd = if (message.isUser) 4.dp else 16.dp,
                    ),
                )
                .background(bubbleColor)
                .padding(horizontal = 12.dp, vertical = 9.dp),
        ) {
            if (message.isUser) {
                Text(
                    text = message.text,
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White,
                )
            } else {
                Text(
                    text = remember(message.text) { parseSimpleMarkdown(message.text) },
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.94f),
                )
            }
        }

        // Interactive chips below assistant replies: structure zoom chips + follow-up expand chips.
        if (!message.isUser) {
            if (message.relatedStructures.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .padding(top = 4.dp)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    message.relatedStructures.forEach { entry ->
                        AssistChip(
                            onClick = { onFocusStructure(entry) },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Default.CenterFocusStrong,
                                    contentDescription = "Zoom to ${entry.name}",
                                    tint = Color(0xFF7FDBFF),
                                    modifier = Modifier.size(15.dp),
                                )
                            },
                            label = {
                                Text(
                                    text = entry.name,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color.White,
                                )
                            },
                            colors = AssistChipDefaults.assistChipColors(
                                containerColor = Color(0xFF172634),
                            ),
                            border = AssistChipDefaults.assistChipBorder(
                                enabled = true,
                                borderColor = Color(0xFF7FDBFF).copy(alpha = 0.45f),
                            ),
                        )
                    }
                }
            }

            if (message.followUps.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .padding(top = 2.dp)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    message.followUps.forEach { followUp ->
                        SuggestionChip(
                            onClick = { onFollowUp(followUp) },
                            label = {
                                Text(
                                    text = followUp,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFFB3E5FC),
                                )
                            },
                            colors = SuggestionChipDefaults.suggestionChipColors(
                                containerColor = Color(0xFF151B22),
                            ),
                            border = SuggestionChipDefaults.suggestionChipBorder(
                                enabled = true,
                                borderColor = Color.White.copy(alpha = 0.22f),
                            ),
                        )
                    }
                }
            }

            if (message.needsApiKeyHint) {
                TextButton(
                    onClick = onOpenKeySettings,
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.Key,
                        contentDescription = null,
                        tint = Color(0xFFFFD54F),
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "Set up free Gemini API key",
                        style = MaterialTheme.typography.labelMedium,
                        color = Color(0xFFFFD54F),
                    )
                }
            }
        }
    }
}

/**
 * Dialog allowing the user to paste a free Google AI Studio API key (stored in SharedPreferences)
 * or clear it to rely on On-Device Gemini Nano / Offline Guide mode.
 */
@Composable
fun GeminiApiKeyDialog(
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
) {
    val context = LocalContext.current
    var keyInput by remember { mutableStateOf(GeminiKeyStore.getApiKey(context)) }
    var showKey by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Gemini API Key (Free Tier)") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Generate a free Gemini API key in Google AI Studio (no credit card required). Without a key, AnatomyLens automatically uses On-Device Gemini Nano where supported.",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedButton(
                    onClick = {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey"))
                        context.startActivity(intent)
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = Icons.Default.OpenInNew,
                        contentDescription = "Open Google AI Studio",
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("Get Free Key at AI Studio")
                }
                OutlinedTextField(
                    value = keyInput,
                    onValueChange = { keyInput = it },
                    label = { Text("Paste Gemini API key") },
                    singleLine = true,
                    visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        TextButton(onClick = { showKey = !showKey }) {
                            Text(if (showKey) "Hide" else "Show")
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    GeminiKeyStore.saveApiKey(context, keyInput)
                    onSaved()
                    onDismiss()
                },
            ) {
                Text("Save Key")
            }
        },
        dismissButton = {
            Row {
                TextButton(
                    onClick = {
                        GeminiKeyStore.saveApiKey(context, "")
                        onSaved()
                        onDismiss()
                    },
                ) {
                    Text("Use On-Device")
                }
                TextButton(onClick = onDismiss) {
                    Text("Cancel")
                }
            }
        },
    )
}

/**
 * Lightweight inline markdown formatter supporting `**bold**` spans and `- ` / `* ` bullet lines
 * so Gemini answers read cleanly inside Compose `Text` without external markdown dependencies.
 */
internal fun parseSimpleMarkdown(source: String): AnnotatedString = buildAnnotatedString {
    val lines = source.trimEnd().lines()
    lines.forEachIndexed { lineIdx, rawLine ->
        val trimmed = rawLine.trimStart()
        val lineContent = when {
            trimmed.startsWith("- ") -> "• ${trimmed.drop(2)}"
            trimmed.startsWith("* ") -> "• ${trimmed.drop(2)}"
            else -> rawLine
        }

        // Scan inline **bold** segments within the line.
        var cursor = 0
        while (cursor < lineContent.length) {
            val start = lineContent.indexOf("**", cursor)
            if (start < 0) {
                append(lineContent.substring(cursor))
                break
            }
            val end = lineContent.indexOf("**", start + 2)
            if (end < 0) {
                append(lineContent.substring(cursor))
                break
            }
            if (start > cursor) {
                append(lineContent.substring(cursor, start))
            }
            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                append(lineContent.substring(start + 2, end))
            }
            cursor = end + 2
        }

        if (lineIdx < lines.lastIndex) {
            append('\n')
        }
    }
}
