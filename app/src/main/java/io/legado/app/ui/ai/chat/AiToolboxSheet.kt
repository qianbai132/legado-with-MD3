package io.legado.app.ui.ai.chat

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AutoStories
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.legado.app.R
import io.legado.app.domain.model.AiToolGroup
import io.legado.app.help.config.AiToolGroupSettings
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.widget.components.button.series.MediumTonalButton
import io.legado.app.ui.widget.components.card.NormalCard
import io.legado.app.ui.widget.components.divider.PillDivider
import io.legado.app.ui.widget.components.modalBottomSheet.AppModalBottomSheet
import io.legado.app.ui.widget.components.text.AppText

/**
 * v40 可见功能：AI 工具箱面板。
 *
 * 把原本只藏在模型调用层的工具分组开关做成用户看得见、点得到的开关。
 * 开关直接读写 [AiToolGroupSettings]，立即影响 [io.legado.app.data.repository.AiToolRepository.availableTools]
 * 提供给模型的工具集合，关掉的分组不再进入 tools 列表。
 */
@Composable
fun AiToolboxSheet(
    show: Boolean,
    onDismissRequest: () -> Unit,
) {
    // 每次打开时从偏好重新读取，保证与其它入口的设置一致。
    var disabled by remember(show) {
        mutableStateOf(AiToolGroupSettings.disabledGroups())
    }
    fun isOn(group: AiToolGroup) = group !in disabled
    fun toggle(group: AiToolGroup, on: Boolean) {
        AiToolGroupSettings.setEnabled(group, on)
        disabled = AiToolGroupSettings.disabledGroups()
    }

    AppModalBottomSheet(
        show = show,
        onDismissRequest = onDismissRequest,
        title = stringResource(R.string.ai_toolbox),
        animateContentSize = false,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 520.dp)
                .verticalScroll(rememberScrollState())
        ) {
            AppText(
                text = stringResource(R.string.ai_toolbox_desc),
                style = LegadoTheme.typography.bodySmall,
                color = LegadoTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
            )
            val enabledCount = AiToolGroup.values().count { it !in disabled }
            AppText(
                text = stringResource(R.string.ai_tool_enabled_count, enabledCount, AiToolGroup.values().size),
                style = LegadoTheme.typography.labelMediumEmphasized,
                color = LegadoTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
            )
            Spacer(Modifier.height(4.dp))
            AiToolGroup.values().forEach { group ->
                val on = isOn(group)
                NormalCard(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
                    onClick = { toggle(group, !on) },
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            AppText(
                                text = stringResource(group.labelRes()),
                                style = LegadoTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium,
                            )
                            AppText(
                                text = stringResource(group.descRes()),
                                style = LegadoTheme.typography.bodySmall,
                                color = LegadoTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Switch(
                            checked = on,
                            onCheckedChange = { toggle(group, it) },
                        )
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

/** 工具分组的本地化名称。 */
private fun AiToolGroup.labelRes(): Int = when (this) {
    AiToolGroup.Reading -> R.string.ai_tool_group_reading
    AiToolGroup.Knowledge -> R.string.ai_tool_group_knowledge
    AiToolGroup.Writeback -> R.string.ai_tool_group_writeback
    AiToolGroup.Workspace -> R.string.ai_tool_group_workspace
    AiToolGroup.Memory -> R.string.ai_tool_group_memory
    AiToolGroup.Skill -> R.string.ai_tool_group_skill
    AiToolGroup.BookSource -> R.string.ai_tool_group_source
}

/** 工具分组的说明。 */
private fun AiToolGroup.descRes(): Int = when (this) {
    AiToolGroup.Reading -> R.string.ai_tool_group_reading_desc
    AiToolGroup.Knowledge -> R.string.ai_tool_group_knowledge_desc
    AiToolGroup.Writeback -> R.string.ai_tool_group_writeback_desc
    AiToolGroup.Workspace -> R.string.ai_tool_group_workspace_desc
    AiToolGroup.Memory -> R.string.ai_tool_group_memory_desc
    AiToolGroup.Skill -> R.string.ai_tool_group_skill_desc
    AiToolGroup.BookSource -> R.string.ai_tool_group_source_desc
}

/**
 * v40 可见功能：对话框输入区上方的「快捷指令」按钮行。
 *
 * 每个按钮点击后：需要文字的（联网搜索 / 生图 / 翻译 / 续写）先弹出一个小输入框收集关键词或文本，
 * 再把构造好的 prompt 交给 [onSendPrompt] 发送；总结类直接发送；工作区直接打开面板。
 * 主对话框与阅读悬浮窗共用，功能一致。
 */
@Composable
fun AiQuickActionsBar(
    enabled: Boolean,
    onSendPrompt: (String) -> Unit,
    onOpenWorkspace: () -> Unit,
    onOpenToolbox: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var pendingInput by remember { mutableStateOf<QuickInputKind?>(null) }
    var inputText by remember { mutableStateOf("") }
    val context = LocalContext.current
    // 提示词模板在 Composable 作用域预先取好，供非 Composable 的点击 lambda 使用。
    val summaryPrompt = stringResource(R.string.ai_quick_action_summary_prompt, "当前章节")

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppText(
                text = stringResource(R.string.ai_quick_actions),
                style = LegadoTheme.typography.labelMedium,
                color = LegadoTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            MediumTonalButton(
                onClick = onOpenToolbox,
                icon = Icons.Default.Build,
                contentDescription = stringResource(R.string.ai_toolbox_open),
            )
        }
        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            QuickChip(
                label = stringResource(R.string.ai_quick_action_web),
                icon = Icons.Default.Search,
                enabled = enabled,
                modifier = Modifier.weight(1f),
            ) {
                inputText = ""
                pendingInput = QuickInputKind.Web
            }
            QuickChip(
                label = stringResource(R.string.ai_quick_action_image),
                icon = Icons.Default.Image,
                enabled = enabled,
                modifier = Modifier.weight(1f),
            ) {
                inputText = ""
                pendingInput = QuickInputKind.Image
            }
            QuickChip(
                label = stringResource(R.string.ai_quick_action_summary),
                icon = Icons.Default.AutoStories,
                enabled = enabled,
                modifier = Modifier.weight(1f),
            ) {
                onSendPrompt(summaryPrompt)
            }
            QuickChip(
                label = stringResource(R.string.ai_quick_action_workspace),
                icon = Icons.Default.FolderOpen,
                enabled = enabled,
                modifier = Modifier.weight(1f),
            ) { onOpenWorkspace() }
        }
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            QuickChip(
                label = stringResource(R.string.ai_quick_action_translate),
                icon = Icons.Default.Translate,
                enabled = enabled,
                modifier = Modifier.weight(1f),
            ) {
                inputText = ""
                pendingInput = QuickInputKind.Translate
            }
            QuickChip(
                label = stringResource(R.string.ai_quick_action_continue),
                icon = Icons.Default.EditNote,
                enabled = enabled,
                modifier = Modifier.weight(1f),
            ) {
                inputText = ""
                pendingInput = QuickInputKind.Continue
            }
            Spacer(Modifier.weight(1f))
        }

        // 收集关键词/文本的小面板，避免在快捷按钮上堆叠过多输入框。
        val input = pendingInput
        if (input != null) {
            PillDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                androidx.compose.foundation.text.BasicTextField(
                    value = inputText,
                    onValueChange = { inputText = it },
                    singleLine = input == QuickInputKind.Web || input == QuickInputKind.Image,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 36.dp, max = 96.dp)
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    textStyle = LegadoTheme.typography.bodyMedium.copy(
                        color = LegadoTheme.colorScheme.onSurface
                    ),
                    cursorBrush = androidx.compose.ui.graphics.SolidColor(LegadoTheme.colorScheme.primary),
                    decorationBox = { inner ->
                        if (inputText.isEmpty()) {
                            AppText(
                                text = stringResource(
                                    when (input) {
                                        QuickInputKind.Web -> R.string.ai_quick_action_web_hint
                                        QuickInputKind.Image -> R.string.ai_quick_action_image_hint
                                        else -> R.string.ai_chat_input_hint
                                    }
                                ),
                                style = LegadoTheme.typography.bodyMedium,
                                color = LegadoTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        inner()
                    },
                )
                MediumTonalButton(
                    onClick = {
                        val text = inputText.trim()
                        if (text.isNotBlank()) {
                            val prompt = when (input) {
                                QuickInputKind.Web -> context.getString(R.string.ai_quick_action_web_prompt, text)
                                QuickInputKind.Image -> context.getString(R.string.ai_quick_action_image_prompt, text)
                                QuickInputKind.Translate -> context.getString(R.string.ai_quick_action_translate_prompt, text)
                                QuickInputKind.Continue -> context.getString(R.string.ai_quick_action_continue_prompt, text)
                            }
                            onSendPrompt(prompt)
                        }
                        pendingInput = null
                        inputText = ""
                    },
                    icon = Icons.AutoMirrored.Filled.Send,
                    enabled = inputText.isNotBlank(),
                    contentDescription = stringResource(R.string.ai_send),
                )
            }
        }
    }
}

private enum class QuickInputKind { Web, Image, Translate, Continue }

@Composable
private fun QuickChip(
    label: String,
    icon: ImageVector,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    NormalCard(
        modifier = modifier,
        onClick = if (enabled) onClick else null,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = LegadoTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(4.dp))
            AppText(
                text = label,
                style = LegadoTheme.typography.labelMediumEmphasized,
                maxLines = 1,
            )
        }
    }
}
