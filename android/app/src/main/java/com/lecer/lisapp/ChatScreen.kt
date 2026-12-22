package com.lecer.lisapp

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.BreakIterator
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import uniffi.lis_ffi.ChatEntry
import uniffi.lis_ffi.ConnectionState
import uniffi.lis_ffi.LisException

private val TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm")
private val DAY_FORMAT = DateTimeFormatter.ofPattern("EEEE, d MMM")
private val LINK_REGEX = Regex("\\b(?:https?://|www\\.)[^\\s<>\"']+", RegexOption.IGNORE_CASE)

private val QUICK_EMOJIS = listOf(
    "😀", "😂", "🥹", "😊", "😍", "🥰", "😘", "😎",
    "🤔", "😅", "😭", "😤", "🥳", "🤯", "😴", "🙄",
    "👍", "👎", "👏", "🙌", "🙏", "🤝", "✌️", "🫡",
    "❤️", "🧡", "💛", "💚", "💙", "💜", "🖤", "💔",
    "🔥", "✨", "⭐", "🎉", "💯", "🚀", "⚡", "💡",
    "👀", "💬", "🔗", "📎", "📝", "📌", "✅", "❌",
    "☕", "🍕", "🎵", "🎮", "💻", "📱", "🏠", "🌙",
)

private data class TextLink(val start: Int, val end: Int, val url: String)

private fun findLinks(text: String): List<TextLink> {
    val found = mutableListOf<TextLink>()
    for (match in LINK_REGEX.findAll(text)) {
        var url = match.value
        while (url.isNotEmpty()) {
            val last = url.last()
            val open = when (last) {
                ')' -> '('
                ']' -> '['
                '}' -> '{'
                else -> null
            }
            val drop = if (open != null) {
                url.count { it == open } < url.count { it == last }
            } else {
                last in ".,;:!?\'\""
            }
            if (!drop) break
            url = url.dropLast(1)
        }
        if (url.length <= 4) continue
        val resolved = if (url.startsWith("www.", ignoreCase = true)) "https://$url" else url
        found += TextLink(match.range.first, match.range.first + url.length, resolved)
    }
    return found
}

private fun isEmojiOnly(text: String): Boolean {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return false
    val iterator = BreakIterator.getCharacterInstance()
    iterator.setText(trimmed)
    var count = 0
    var start = iterator.first()
    var end = iterator.next()
    while (end != BreakIterator.DONE) {
        val grapheme = trimmed.substring(start, end)
        if (!grapheme.all { it.isWhitespace() }) {
            val hasEmojiChar = grapheme.codePoints().anyMatch { cp ->
                cp >= 0x1F000 || cp in 0x2600..0x27BF || cp in 0x2300..0x23FF || cp in 0x2B00..0x2BFF
            }
            if (!hasEmojiChar) return false
            count++
            if (count > 3) return false
        }
        start = end
        end = iterator.next()
    }
    return count in 1..3
}

private fun openUrl(context: Context, url: String) {
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }
}

private fun copyText(context: Context, text: String) {
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    manager.setPrimaryClip(ClipData.newPlainText("Lis Chat", text))
}

@Composable
fun ChatScreen(state: AppState, back: () -> Unit) {
    val context = LocalContext.current
    val zone = remember { ZoneId.systemDefault() }
    val today = LocalDate.now(zone)
    val listState = rememberLazyListState()

    var draft by remember { mutableStateOf(TextFieldValue("")) }
    var showEmojis by remember { mutableStateOf(false) }
    var confirmingClear by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<ChatEntry?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    val messages = state.chat
    val pcName = state.pcName ?: state.paired?.name ?: "PC"
    val subtitle = when (state.connection) {
        ConnectionState.CONNECTED -> if (state.relayed) "$pcName · Through the relay" else pcName
        else -> "Offline · sends on reconnect"
    }

    LaunchedEffect(Unit) {
        if (messages.isNotEmpty()) listState.scrollToItem(messages.lastIndex)
    }

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            if (lastVisible >= messages.lastIndex - 2 || messages.last().fromPhone) {
                listState.animateScrollToItem(messages.lastIndex)
            }
        }
    }

    val send: () -> Unit = {
        val text = draft.text
        if (text.isNotBlank()) {
            try {
                Lis.client.chatSend(text)
                draft = TextFieldValue("")
                error = null
            } catch (e: LisException) {
                error = e.message
            }
        }
    }

    val insertEmoji: (String) -> Unit = { emoji ->
        val current = draft
        val start = current.selection.min.coerceIn(0, current.text.length)
        val end = current.selection.max.coerceIn(0, current.text.length)
        val next = current.text.substring(0, start) + emoji + current.text.substring(end)
        val cursor = start + emoji.length
        draft = TextFieldValue(next, TextRange(cursor))
    }

    ScreenColumn(scroll = false, spacing = 8.dp) {
        ScreenHeader("Chat", subtitle, back = back) {
            IconTap(
                R.drawable.ic_trash,
                "Clear chat",
                { confirmingClear = true },
                enabled = messages.isNotEmpty(),
                tint = Theme.faint,
            )
        }

        if (messages.isEmpty()) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(
                    "No messages yet\nSend a message, link, or emoji",
                    fontSize = 14.sp,
                    color = Theme.textDim,
                    textAlign = TextAlign.Center,
                )
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(messages, key = { _, item -> item.id }) { index, entry ->
                    val day = Instant.ofEpochMilli(entry.sentAtMs).atZone(zone).toLocalDate()
                    val prevDay = messages.getOrNull(index - 1)?.let {
                        Instant.ofEpochMilli(it.sentAtMs).atZone(zone).toLocalDate()
                    }
                    if (day != prevDay) {
                        val dayLabel = when (day) {
                            today -> "Today"
                            today.minusDays(1) -> "Yesterday"
                            else -> day.format(DAY_FORMAT)
                        }
                        Text(
                            dayLabel,
                            fontSize = 12.sp,
                            color = Theme.textDim,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        )
                    }
                    ChatBubble(
                        entry = entry,
                        zone = zone,
                        onOpenMenu = { selected = entry },
                    )
                }
            }
        }

        error?.let { StatusLine(it, error = true) }

        if (showEmojis) {
            EmojiTray(onPick = insertEmoji)
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            IconTap(
                R.drawable.ic_emoji,
                "Emojis",
                { showEmojis = !showEmojis },
                tint = if (showEmojis) Theme.strong else Theme.faint,
            )
            ComposerField(
                value = draft,
                onChange = { draft = it },
                placeholder = "Message, link, or emoji…",
                modifier = Modifier.weight(1f),
            )
            IconTap(
                R.drawable.ic_send,
                "Send",
                send,
                enabled = draft.text.isNotBlank(),
                tint = if (draft.text.isNotBlank()) Theme.strong else Theme.textDim,
            )
        }
    }

    selected?.let { entry ->
        MessageActionsDialog(
            entry = entry,
            onCopy = {
                copyText(context, entry.body)
                selected = null
            },
            onOpenLink = { url ->
                selected = null
                openUrl(context, url)
            },
            onCopyLink = { url ->
                copyText(context, url)
                selected = null
            },
            onDelete = {
                Lis.client.chatDelete(entry.id)
                selected = null
            },
            dismiss = { selected = null },
        )
    }

    if (confirmingClear) {
        ConfirmDialog(
            title = "Clear chat?",
            text = "Messages are removed on both this phone and the PC.",
            action = "Clear",
            confirm = { Lis.client.chatClear() },
            dismiss = { confirmingClear = false },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChatBubble(entry: ChatEntry, zone: ZoneId, onOpenMenu: () -> Unit) {
    val context = LocalContext.current
    val linkColor = adapt(Color(0xFF89B4FA), Theme.light)
    val links = remember(entry.body) { findLinks(entry.body) }
    val emojiOnly = remember(entry.body) { links.isEmpty() && isEmojiOnly(entry.body) }
    val time = remember(entry.sentAtMs, zone) { Instant.ofEpochMilli(entry.sentAtMs).atZone(zone).format(TIME_FORMAT) }
    val annotated = remember(entry.body, links, linkColor) {
        buildMessageText(entry.body, links, linkColor) { url -> openUrl(context, url) }
    }
    val shape = RoundedCornerShape(12.dp)
    val source = remember { MutableInteractionSource() }

    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = if (entry.fromPhone) Alignment.CenterEnd else Alignment.CenterStart) {
        Column(
            modifier = Modifier
                .widthIn(max = 310.dp)
                .clip(shape)
                .background(if (entry.fromPhone) Theme.raised else Theme.hover)
                .border(1.dp, Theme.border, shape)
                .combinedClickable(
                    interactionSource = source,
                    indication = null,
                    onClick = onOpenMenu,
                    onLongClick = onOpenMenu,
                )
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = annotated,
                fontSize = if (emojiOnly) 28.sp else 15.sp,
                lineHeight = if (emojiOnly) 34.sp else 20.sp,
                color = Theme.text,
            )
            Text(
                text = time,
                fontSize = 11.sp,
                color = Theme.textDim,
                modifier = Modifier.align(Alignment.End),
            )
        }
    }
}

private fun buildMessageText(
    body: String,
    links: List<TextLink>,
    linkColor: Color,
    onOpen: (String) -> Unit,
): AnnotatedString = buildAnnotatedString {
    if (links.isEmpty()) {
        append(body)
        return@buildAnnotatedString
    }
    var last = 0
    for (link in links) {
        if (link.start > last) append(body.substring(last, link.start))
        withLink(
            LinkAnnotation.Url(
                url = link.url,
                styles = TextLinkStyles(style = SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)),
                linkInteractionListener = { onOpen(link.url) },
            ),
        ) {
            append(body.substring(link.start, link.end))
        }
        last = link.end
    }
    if (last < body.length) append(body.substring(last))
}

@Composable
private fun EmojiTray(onPick: (String) -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = 44.dp),
        modifier = Modifier
            .fillMaxWidth()
            .height(200.dp)
            .clip(shape)
            .background(Theme.hover)
            .border(1.dp, Theme.border, shape)
            .padding(6.dp),
    ) {
        items(QUICK_EMOJIS) { emoji ->
            val source = remember { MutableInteractionSource() }
            val pressed by source.collectIsPressedAsState()
            Box(
                modifier = Modifier
                    .height(42.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (pressed) Theme.pressed else Color.Transparent)
                    .clickable(interactionSource = source, indication = null) { onPick(emoji) },
                contentAlignment = Alignment.Center,
            ) {
                Text(emoji, fontSize = 22.sp)
            }
        }
    }
}

@Composable
private fun ComposerField(
    value: TextFieldValue,
    onChange: (TextFieldValue) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
) {
    BasicTextField(
        value = value,
        onValueChange = onChange,
        modifier = modifier,
        maxLines = 4,
        textStyle = TextStyle(color = Theme.text, fontSize = 15.sp),
        cursorBrush = SolidColor(Theme.text),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        decorationBox = { inner ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(Theme.hover)
                    .heightIn(min = 44.dp)
                    .padding(horizontal = 14.dp, vertical = 11.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (value.text.isEmpty()) {
                    Text(placeholder, fontSize = 15.sp, color = Theme.textDim)
                }
                inner()
            }
        },
    )
}

@Composable
private fun MessageActionsDialog(
    entry: ChatEntry,
    onCopy: () -> Unit,
    onOpenLink: (String) -> Unit,
    onCopyLink: (String) -> Unit,
    onDelete: () -> Unit,
    dismiss: () -> Unit,
) {
    val links = remember(entry.body) { findLinks(entry.body).map { it.url }.distinct() }
    PanelDialog(
        title = "Message",
        dismiss = dismiss,
        buttons = {
            LisButton("Delete", onDelete, danger = true)
            LisButton("Close", dismiss)
        },
    ) {
        ActionRow("Copy message", onCopy)
        links.forEach { url ->
            ActionRow("Open ${url.removePrefix("https://").removePrefix("http://").take(36)}") { onOpenLink(url) }
            if (links.size > 1 || url != entry.body.trim()) {
                ActionRow("Copy link") { onCopyLink(url) }
            }
        }
    }
}

@Composable
private fun ActionRow(label: String, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(if (pressed) Theme.pressed else Theme.hover)
            .clickable(interactionSource = source, indication = null, onClick = onClick)
            .heightIn(min = 44.dp)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(label, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Theme.text)
    }
}
