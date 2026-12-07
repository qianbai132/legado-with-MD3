package io.legado.app.ui.ai.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.legado.app.R
import io.legado.app.domain.model.AiWorldBook
import io.legado.app.domain.model.AiWorldBookEntry
import io.legado.app.help.ai.AiWorldBookManager
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.widget.components.button.series.MediumTonalButton
import io.legado.app.ui.widget.components.card.NormalCard
import io.legado.app.ui.widget.components.divider.PillDivider
import io.legado.app.ui.widget.components.modalBottomSheet.AppModalBottomSheet
import io.legado.app.ui.widget.components.text.AppText
import java.util.UUID

/**
 * 世界书（Lorebook）可见管理面板。
 * 让原先只藏在工具层的世界书变成用户能看见、能新建/编辑/删除的功能：
 * 按关键词命中把设定/人物/术语注入 AI 提示词。数据由 [AiWorldBookManager] 持久化。
 */
@Composable
fun AiWorldBookSheet(
    show: Boolean,
    onDismissRequest: () -> Unit,
) {
    var books by remember(show) { mutableStateOf(AiWorldBookManager.all()) }
    var editing by remember(show) { mutableStateOf<AiWorldBook?>(null) }

    fun refresh() { books = AiWorldBookManager.all() }

    AppModalBottomSheet(
        show = show,
        onDismissRequest = onDismissRequest,
        title = stringResource(R.string.ai_worldbook_title),
        animateContentSize = false,
    ) {
        if (editing != null) {
            WorldBookEditor(
                book = editing!!,
                onBack = { editing = null; refresh() },
            )
        } else {
            WorldBookList(
                books = books,
                onEdit = { editing = it },
                onNew = {
                    editing = AiWorldBook(id = UUID.randomUUID().toString(), name = "")
                },
                onToggle = { book, on ->
                    AiWorldBookManager.upsert(book.copy(enabled = on)); refresh()
                },
                onDelete = { AiWorldBookManager.delete(it.id); refresh() },
            )
        }
    }
}

@Composable
private fun WorldBookList(
    books: List<AiWorldBook>,
    onEdit: (AiWorldBook) -> Unit,
    onNew: () -> Unit,
    onToggle: (AiWorldBook, Boolean) -> Unit,
    onDelete: (AiWorldBook) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 520.dp)
            .verticalScroll(rememberScrollState())
    ) {
        AppText(
            text = stringResource(R.string.ai_worldbook_desc),
            style = LegadoTheme.typography.bodySmall,
            color = LegadoTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
        )
        Spacer(Modifier.height(4.dp))
        if (books.isEmpty()) {
            AppText(
                text = stringResource(R.string.ai_worldbook_empty),
                style = LegadoTheme.typography.bodyMedium,
                color = LegadoTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 16.dp),
            )
        }
        books.forEach { book ->
            NormalCard(
                modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
                onClick = { onEdit(book) },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        AppText(
                            text = book.name.ifBlank { stringResource(R.string.ai_worldbook_untitled) },
                            style = LegadoTheme.typography.bodyLarge,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
                        )
                        AppText(
                            text = stringResource(
                                R.string.ai_worldbook_meta,
                                if (book.scope == "book") stringResource(R.string.ai_worldbook_scope_book)
                                else stringResource(R.string.ai_worldbook_scope_global),
                                book.entries.size,
                            ),
                            style = LegadoTheme.typography.bodySmall,
                            color = LegadoTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Switch(checked = book.enabled, onCheckedChange = { onToggle(book, it) })
                    Spacer(Modifier.width(4.dp))
                    Icon(
                        imageVector = Icons.Default.Delete,
                        contentDescription = stringResource(R.string.delete),
                        tint = LegadoTheme.colorScheme.error,
                        modifier = Modifier
                            .size(24.dp)
                            .padding(2.dp)
                            .clickableSafe { onDelete(book) },
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        MediumTonalButton(
            onClick = onNew,
            icon = Icons.Default.Add,
            contentDescription = stringResource(R.string.ai_worldbook_new),
        )
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun WorldBookEditor(
    book: AiWorldBook,
    onBack: () -> Unit,
) {
    var draft by remember(book.id) { mutableStateOf(book) }
    var entryEditing by remember(book.id) { mutableStateOf<AiWorldBookEntry?>(null) }

    fun saveBook() {
        if (draft.name.isBlank()) return
        AiWorldBookManager.upsert(draft)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 520.dp)
            .verticalScroll(rememberScrollState())
    ) {
        MediumTonalButton(onClick = {
            saveBook()
            onBack()
        }, contentDescription = stringResource(R.string.ai_worldbook_save))
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = draft.name,
            onValueChange = { draft = draft.copy(name = it) },
            label = { AppText(stringResource(R.string.ai_worldbook_name)) },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            value = draft.description,
            onValueChange = { draft = draft.copy(description = it) },
            label = { AppText(stringResource(R.string.ai_worldbook_desc_label)) },
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            AppText(
                text = stringResource(R.string.ai_worldbook_scope_global),
                style = LegadoTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            Switch(
                checked = draft.scope == "book",
                onCheckedChange = { draft = draft.copy(scope = if (it) "book" else "global") },
            )
        }
        AppText(
            text = stringResource(R.string.ai_worldbook_scope_hint),
            style = LegadoTheme.typography.bodySmall,
            color = LegadoTheme.colorScheme.onSurfaceVariant,
        )
        PillDivider()
        AppText(
            text = stringResource(R.string.ai_worldbook_entries),
            style = LegadoTheme.typography.titleSmall,
        )
        if (entryEditing != null) {
            EntryEditor(
                entry = entryEditing!!,
                onDone = { edited ->
                    val list = draft.entries.toMutableList()
                    val idx = list.indexOfFirst { it.id == edited.id }
                    if (idx >= 0) list[idx] = edited else list.add(edited)
                    draft = draft.copy(entries = list)
                    entryEditing = null
                    saveBook()
                },
                onCancel = { entryEditing = null },
            )
        } else {
            draft.entries.forEach { entry ->
                NormalCard(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
                    onClick = { entryEditing = entry },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            AppText(entry.title.ifBlank { stringResource(R.string.ai_worldbook_untitled) },
                                style = LegadoTheme.typography.bodyMedium)
                            AppText(
                                entry.content.take(60),
                                style = LegadoTheme.typography.bodySmall,
                                color = LegadoTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                        Icon(
                            Icons.Default.Delete,
                            contentDescription = stringResource(R.string.delete),
                            tint = LegadoTheme.colorScheme.error,
                            modifier = Modifier.size(24.dp).clickableSafe {
                                draft = draft.copy(entries = draft.entries.filterNot { it.id == entry.id }.toMutableList())
                                saveBook()
                            },
                        )
                    }
                }
            }
            MediumTonalButton(onClick = {
                entryEditing = AiWorldBookEntry(
                    id = UUID.randomUUID().toString(), content = ""
                )
            }, icon = Icons.Default.Add, contentDescription = stringResource(R.string.ai_worldbook_entry_new))
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun EntryEditor(
    entry: AiWorldBookEntry,
    onDone: (AiWorldBookEntry) -> Unit,
    onCancel: () -> Unit,
) {
    var draft by remember(entry.id) { mutableStateOf(entry) }
    var keywordsText by remember(entry.id) {
        mutableStateOf(entry.keywords.joinToString(","))
    }
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        OutlinedTextField(
            value = draft.title,
            onValueChange = { draft = draft.copy(title = it) },
            label = { AppText(stringResource(R.string.ai_worldbook_entry_title)) },
            modifier = Modifier.fillMaxWidth(), singleLine = true,
        )
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            value = draft.content,
            onValueChange = { draft = draft.copy(content = it) },
            label = { AppText(stringResource(R.string.ai_worldbook_entry_content)) },
            modifier = Modifier.fillMaxWidth().heightIn(min = 80.dp),
        )
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            value = keywordsText,
            onValueChange = { keywordsText = it },
            label = { AppText(stringResource(R.string.ai_worldbook_entry_keywords)) },
            modifier = Modifier.fillMaxWidth(),
        )
        AppText(
            text = stringResource(R.string.ai_worldbook_entry_keywords_hint),
            style = LegadoTheme.typography.bodySmall,
            color = LegadoTheme.colorScheme.onSurfaceVariant,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            AppText(stringResource(R.string.ai_worldbook_entry_constant),
                style = LegadoTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Switch(checked = draft.constant, onCheckedChange = { draft = draft.copy(constant = it) })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            AppText(stringResource(R.string.ai_worldbook_entry_enabled),
                style = LegadoTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Switch(checked = draft.enabled, onCheckedChange = { draft = draft.copy(enabled = it) })
        }
        Spacer(Modifier.height(6.dp))
        Row {
            MediumTonalButton(onClick = {
                onDone(draft.copy(keywords = keywordsText.split(",").map { it.trim() }.filter { it.isNotBlank() }.toMutableList()))
            }, contentDescription = stringResource(R.string.ai_worldbook_save))
            Spacer(Modifier.width(8.dp))
            MediumTonalButton(onClick = onCancel, contentDescription = stringResource(R.string.cancel))
        }
    }
}

/** 给 Icon 加点击（避免额外记住 interaction source 的复杂写法）。 */
private fun Modifier.clickableSafe(onClick: () -> Unit): Modifier =
    this.clickable(onClick = onClick)
