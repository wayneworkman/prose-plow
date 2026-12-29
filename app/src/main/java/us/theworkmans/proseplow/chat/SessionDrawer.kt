package us.theworkmans.proseplow.chat

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.NavigationDrawerItemDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import us.theworkmans.proseplow.R
import us.theworkmans.proseplow.core.chat.SessionSummary

/**
 * The list of chats, as the content of the navigation drawer: the heading (with a badge counting
 * pinned chats when any are pinned), New chat and the full-text search bar at the top, every
 * stored chat below it with pinned chats grouped above unpinned chats (each group ordered most
 * recently changed first), and Markdown files and Settings at the bottom. The chat on screen is
 * marked; a chat that is being answered right now shows a spinner; each chat has its own Pin or
 * Unpin toggle and its own Delete, which asks before it deletes.
 *
 * @param generatingId the chat a reply is being written in, or null.
 * @param nowMillis the time the chats' dates are measured against: the same trusted time they
 *   were stamped by, so that a phone clock set back does not show a change in the future.
 */
@Composable
fun SessionDrawer(
    chats: List<SessionSummary>,
    openId: String,
    generatingId: String?,
    onNewChat: () -> Unit,
    onOpen: (String) -> Unit,
    onDelete: (String) -> Unit,
    onSchedulesTimers: () -> Unit = {},
    onMarkdownFiles: () -> Unit,
    onSettings: () -> Unit,
    nowMillis: () -> Long,
    activeTimerCount: Int = 0,
    pinnedCount: Int = chats.count { it.pinned },
    searchQuery: String = "",
    searchActive: Boolean = false,
    searchScanning: Boolean = false,
    searchResults: List<ChatSearchHit> = emptyList(),
    onSearchQueryChange: (String) -> Unit = {},
    onClearSearch: () -> Unit = {},
    onTogglePin: (String) -> Unit = {},
) {
    ModalDrawerSheet {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 28.dp, end = 20.dp, top = 16.dp, bottom = 12.dp),
        ) {
            Text(
                stringResource(R.string.chats),
                style = MaterialTheme.typography.titleMedium,
            )
            if (pinnedCount > 0) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                ) {
                    Text(
                        text = pluralStringResource(R.plurals.chats_pinned_count, pinnedCount, pinnedCount),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }
        }
        NavigationDrawerItem(
            label = { Text(stringResource(R.string.new_chat)) },
            icon = { Icon(painterResource(R.drawable.ic_new_chat), contentDescription = null) },
            selected = false,
            onClick = onNewChat,
            modifier = Modifier.padding(NavigationDrawerItemDefaults.ItemPadding),
        )
        if (chats.isNotEmpty() || searchQuery.isNotEmpty()) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = onSearchQueryChange,
                singleLine = true,
                placeholder = { Text(stringResource(R.string.search_chats)) },
                leadingIcon = { Icon(painterResource(R.drawable.ic_search), contentDescription = null) },
                trailingIcon = if (searchQuery.isNotEmpty()) {
                    {
                        IconButton(onClick = onClearSearch) {
                            Icon(painterResource(R.drawable.ic_close), contentDescription = stringResource(R.string.clear_search))
                        }
                    }
                } else {
                    null
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                shape = RoundedCornerShape(24.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
            )
            if (searchActive && (searchScanning || searchResults.isNotEmpty())) {
                val statusText = if (searchScanning) {
                    stringResource(R.string.search_chats_scanning)
                } else {
                    pluralStringResource(R.plurals.search_chats_results, searchResults.size, searchResults.size)
                }
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .padding(horizontal = 28.dp, vertical = 2.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
        when {
            chats.isEmpty() && !searchActive -> {
                Text(
                    stringResource(R.string.chats_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 28.dp, vertical = 8.dp),
                )
            }
            searchActive && !searchScanning && searchResults.isEmpty() -> {
                Text(
                    stringResource(R.string.search_chats_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 28.dp, vertical = 8.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            else -> {
                val entries = remember(chats, searchActive, searchResults) {
                    if (searchActive) searchResults else chats.map { ChatSearchHit(it, snippet = null) }
                }
                LazyColumn(modifier = Modifier.weight(1f)) {
                    itemsIndexed(entries, key = { _, entry -> entry.summary.id }) { index, entry ->
                        val chat = entry.summary
                        if (index > 0 && entries[index - 1].summary.pinned && !chat.pinned) {
                            HorizontalDivider(modifier = Modifier.padding(horizontal = 28.dp, vertical = 4.dp))
                        }
                        ChatRow(
                            chat = chat,
                            snippet = entry.snippet,
                            selected = chat.id == openId,
                            generating = chat.id == generatingId,
                            nowMillis = nowMillis,
                            onOpen = { onOpen(chat.id) },
                            onTogglePin = { onTogglePin(chat.id) },
                            onDelete = { onDelete(chat.id) },
                        )
                    }
                }
            }
        }
        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
        NavigationDrawerItem(
            label = { Text(stringResource(R.string.schedules_timers_title)) },
            icon = { Icon(painterResource(R.drawable.ic_timer), contentDescription = null) },
            badge = if (activeTimerCount > 0) {
                {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Text(
                            text = activeTimerCount.toString(),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                        )
                    }
                }
            } else {
                null
            },
            selected = false,
            onClick = onSchedulesTimers,
            modifier = Modifier.padding(NavigationDrawerItemDefaults.ItemPadding),
        )
        NavigationDrawerItem(
            label = { Text(stringResource(R.string.md_files_title)) },
            icon = { Icon(painterResource(R.drawable.ic_edit), contentDescription = null) },
            selected = false,
            onClick = onMarkdownFiles,
            modifier = Modifier.padding(NavigationDrawerItemDefaults.ItemPadding),
        )
        NavigationDrawerItem(
            label = { Text(stringResource(R.string.settings)) },
            icon = { Icon(painterResource(R.drawable.ic_settings), contentDescription = null) },
            selected = false,
            onClick = onSettings,
            modifier = Modifier
                .padding(NavigationDrawerItemDefaults.ItemPadding)
                .padding(bottom = 8.dp),
        )
    }
}

@Composable
private fun ChatRow(
    chat: SessionSummary,
    snippet: String?,
    selected: Boolean,
    generating: Boolean,
    nowMillis: () -> Long,
    onOpen: () -> Unit,
    onTogglePin: () -> Unit,
    onDelete: () -> Unit,
) {
    val title = chat.title.ifEmpty { stringResource(R.string.chat_untitled) }
    val model = modelName(chat.modelId)
    // Worked out when the row is first shown; good enough for a list that is open for seconds.
    val justNow = stringResource(R.string.chat_just_now)
    val changed = remember(chat.updatedAtMillis, justNow) {
        val now = nowMillis()
        if (now - chat.updatedAtMillis < DateUtils.MINUTE_IN_MILLIS) {
            justNow
        } else {
            DateUtils.getRelativeTimeSpanString(chat.updatedAtMillis, now, DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE).toString()
        }
    }
    val answering = stringResource(R.string.chat_answering)
    NavigationDrawerItem(
        label = {
            Column {
                Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (!snippet.isNullOrEmpty()) {
                    Text(
                        text = snippet,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = if (chat.modelId.isEmpty()) changed else stringResource(R.string.chat_row_support, model, changed),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        selected = selected,
        onClick = onOpen,
        badge = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (generating) {
                    CircularProgressIndicator(
                        modifier = Modifier
                            .size(16.dp)
                            .semantics { contentDescription = answering },
                        strokeWidth = 2.dp,
                    )
                    Spacer(Modifier.width(2.dp))
                }
                IconButton(onClick = onTogglePin) {
                    Icon(
                        painter = painterResource(if (chat.pinned) R.drawable.ic_pin_filled else R.drawable.ic_pin),
                        contentDescription = stringResource(if (chat.pinned) R.string.unpin_chat_named else R.string.pin_chat_named, title),
                        tint = if (chat.pinned) MaterialTheme.colorScheme.primary else LocalContentColor.current,
                    )
                }
                IconButton(onClick = onDelete) {
                    Icon(painterResource(R.drawable.ic_delete), contentDescription = stringResource(R.string.delete_chat_named, title))
                }
            }
        },
        modifier = Modifier.padding(start = 12.dp, end = 0.dp),
    )
}
