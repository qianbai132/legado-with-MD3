package io.legado.app.ui.book.read

import android.content.ClipData
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.legado.app.R
import io.legado.app.domain.model.AiErrorKind
import io.legado.app.domain.model.AiMessageRole
import io.legado.app.ui.ai.chat.AiAddMenuTrigger
import io.legado.app.ui.ai.chat.AiChatScreen
import io.legado.app.ui.ai.chat.AiChatEffect
import io.legado.app.ui.ai.chat.AiChatIntent
import io.legado.app.ui.ai.chat.AiChatOverflowMenu
import io.legado.app.ui.ai.chat.AiChatViewModel
import io.legado.app.ui.ai.chat.AiConversationMenuSheet
import io.legado.app.ui.ai.chat.AiGeneratedMessageContent
import io.legado.app.ui.ai.chat.AiReadingContext
import io.legado.app.ui.ai.chat.AiQuickActionsBar
import io.legado.app.ui.ai.chat.AiToolboxSheet
import io.legado.app.ui.ai.chat.AiWorkspaceSheet
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.widget.components.button.series.MediumTonalButton
import io.legado.app.ui.widget.components.button.series.SmallPlainButton
import io.legado.app.ui.widget.components.card.GlassCard
import io.legado.app.ui.widget.components.text.AppText
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest
import org.koin.androidx.compose.koinViewModel

private fun aiMiniErrorText(kind: AiErrorKind): Int = when (kind) {
    AiErrorKind.RATE_LIMIT -> R.string.ai_error_rate_limit
    AiErrorKind.AUTH -> R.string.ai_error_auth
    AiErrorKind.SERVER -> R.string.ai_error_server
    AiErrorKind.NETWORK -> R.string.ai_error_network
    AiErrorKind.UNKNOWN -> R.string.ai_error_generic
}

/**
 * 阅读页内的 AI 对话悬浮小窗：可拖动、比早期版本更小，每本书一个独立会话。
 * 顶栏左侧折叠菜单放「新对话 + 历史会话（长按多选/置顶/重命名）」，
 * 右侧溢出菜单放「新对话 / 最大化 / 最小化 / 关闭」；
 * 输入栏前置「添加」触发器（切换模型 + 思考模式 + 技能）。
 * 布局与主问答框一致，只是压缩到浮层尺寸。
 */
@Composable
fun AiBookChatWindow(
    bookUrl: String,
    bookName: String,
    chapterTitle: String,
    skillId: String?,
    skillName: String?,
    initialDraft: String = "",
    initialPrompt: String = "",
    nonce: String = "",
    onMinimize: () -> Unit,
    onDismiss: () -> Unit,
) {
    // 同一本书复用同一个 ViewModel（同一会话），最小化/恢复不重建会话。
    val viewModel: AiChatViewModel = koinViewModel(key = "bookChat_${bookUrl.hashCode()}")
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current

    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val screenW = configuration.screenWidthDp.toFloat()
    val screenH = configuration.screenHeightDp.toFloat()

    var maximized by remember { mutableStateOf(false) }
    // 最大化：铺满整个屏幕（与主对话框一致）；还原：小窗。
    // 顶部/底部系统栏都要扣除：只扣顶部会让输入框压在底部导航栏上，
    // 这正是「最大化后 UI 乱、内容空白、输入框贴到底栏」的根因之一。
    val systemBarsPadding = WindowInsets.systemBars.asPaddingValues()
    val statusBarH = with(density) {
        systemBarsPadding.calculateTopPadding().toPx() / density.density
    }
    val navBarH = with(density) {
        systemBarsPadding.calculateBottomPadding().toPx() / density.density
    }
    val winW = if (maximized) screenW else (screenW - 56f).coerceAtMost(480f)
    val winH = if (maximized) {
        (screenH - statusBarH - navBarH).coerceAtLeast(240f)
    } else {
        (screenH * 0.5f).coerceIn(300f, 480f)
    }

    var offsetX by remember { mutableFloatStateOf((screenW - winW) / 2f) }
    var offsetY by remember { mutableFloatStateOf((screenH - winH) / 2f) }
    var dragging by remember { mutableStateOf(false) }
    LaunchedEffect(screenW, screenH, maximized) {
        if (maximized) {
            // 铺满：从状态栏下方开始占满全屏，无左右边距。
            offsetX = 0f
            offsetY = statusBarH
        } else {
            offsetX = offsetX.coerceIn(0f, (screenW - winW).coerceAtLeast(0f))
            offsetY = offsetY.coerceIn(0f, (screenH - winH).coerceAtLeast(0f))
        }
    }
    val shownX by animateFloatAsState(
        targetValue = offsetX,
        animationSpec = if (dragging) snap() else tween(200, easing = FastOutSlowInEasing),
        label = "miniChatX",
    )
    val shownY by animateFloatAsState(
        targetValue = offsetY,
        animationSpec = if (dragging) snap() else tween(200, easing = FastOutSlowInEasing),
        label = "miniChatY",
    )

    // 键盘避让：悬浮窗是绝对 offset 定位，输入法弹出不会自动避让。
    // - 小窗：只上移「窗口底部越过键盘顶部」的那部分距离，保证输入框露出即可，
    //   不再整体上移一个键盘高度（此前会顶到屏幕顶部，用户反馈要往下移一点）。
    // - 全屏：顶部固定在状态栏下方，只缩短窗口高度让底部随键盘上抬。
    val imeHeightDp = with(density) {
        WindowInsets.ime.asPaddingValues().calculateBottomPadding().toPx() / density.density
    }.coerceAtLeast(0f)
    val keyboardTopY = screenH - imeHeightDp
    val effectiveY = if (!maximized) {
        // 仅当下边被键盘挡住时才上移，且保留 8dp 上边距；键盘收起时回到原位。
        val overlap = (shownY + winH - keyboardTopY + 8f).coerceAtLeast(0f)
        (shownY - overlap).coerceAtLeast(8f)
    } else {
        shownY
    }
    // 全屏随键盘缩短高度（底部上抬）；小窗高度不变。
    // 返回确定高度而非区间：Column 里消息列表用 weight(1f) 分配剩余空间，
    // 父容器只有 heightIn 而没有确定高度时 weight 无法分配 → 内容区塌陷成空白。
    val effectiveWinH = if (maximized) {
        (winH - imeHeightDp).coerceAtLeast(240f)
    } else {
        winH
    }

    val context = LocalContext.current
    var toast by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        viewModel.effects.collectLatest { effect ->
            when (effect) {
                is AiChatEffect.ShowMessage -> toast = effect.message
                is AiChatEffect.ShowAiError -> toast = context.getString(aiMiniErrorText(effect.kind))
            }
        }
    }
    LaunchedEffect(toast) {
        if (toast != null) {
            delay(2200)
            toast = null
        }
    }
    // 复用会话：按 bookUrl 找/建会话并设置阅读上下文，不再每次新建。
    LaunchedEffect(bookUrl, skillId) {
        viewModel.onIntent(
            AiChatIntent.OpenBookChat(
                context = AiReadingContext(
                    bookUrl = bookUrl,
                    bookName = bookName,
                    chapterTitle = chapterTitle,
                ),
                skillId = skillId,
                skillName = skillName,
                initialDraft = initialDraft,
                nonce = nonce,
            )
        )
    }
    // 划词动作(翻译/生图/总结)带进来的 prompt：打开即自动发送一次。
    // 去重放在 ViewModel 并按 nonce 判定，最小化恢复/组合重建后不重复发送。
    LaunchedEffect(initialPrompt, nonce) {
        viewModel.sendInitialPromptOnce(initialPrompt, nonce)
    }

    var menuSheetShown by remember { mutableStateOf(false) }
    var overflowExpanded by remember { mutableStateOf(false) }
    var toolboxShown by remember { mutableStateOf(false) }

    Surface(
        // 全屏铺满时去掉圆角与阴影，还原为小窗时保持圆角浮层。
        shape = RoundedCornerShape(if (maximized) 0.dp else 20.dp),
        color = LegadoTheme.colorScheme.surfaceContainerHigh,
        shadowElevation = if (maximized) 0.dp else 12.dp,
        tonalElevation = 3.dp,
        modifier = Modifier
            .offset(x = shownX.dp, y = effectiveY.dp)
            .width(winW.dp)
            .height(effectiveWinH.dp),
    ) {
        if (maximized) {
            // 最大化：直接复用主对话框那一套 UI 组件，共用同一个 ViewModel。
            // 会话、流式生成、思考链、工具时间线全部连续，UI 与主对话完全一致，
            // 不再用浮层自己那套简化渲染（那正是「最大化后 UI 乱」的根因）。
            AiChatScreen(
                state = state,
                effects = viewModel.effects,
                onIntent = { viewModel.onIntent(it) },
                onBackClick = { maximized = false },
                onOpenBookInfo = { },
                embedded = true,
                onMinimize = onMinimize,
                onMaximize = { maximized = false },
                maximized = true,
            )
        } else {
        Column(Modifier.fillMaxWidth()) {
            // 顶栏：左折叠菜单 / 中间可拖动标题 / 右溢出菜单。
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MediumTonalButton(
                    onClick = { menuSheetShown = true },
                    icon = Icons.Default.Menu,
                    contentDescription = stringResource(R.string.ai_chat_menu),
                )
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .pointerInput(Unit) {
                            detectDragGestures(
                                onDragStart = { dragging = true },
                                onDragCancel = { dragging = false },
                                onDragEnd = { dragging = false },
                            ) { change, amount ->
                                change.consume()
                                if (!maximized) {
                                    offsetX = (offsetX + amount.x / density.density)
                                        .coerceIn(0f, (screenW - winW).coerceAtLeast(0f))
                                    offsetY = (offsetY + amount.y / density.density)
                                        .coerceIn(0f, (screenH - winH).coerceAtLeast(0f))
                                }
                            }
                        }
                        .padding(horizontal = 8.dp),
                ) {
                    AppText(
                        text = state.activeSkillName?.takeIf { it.isNotBlank() }
                            ?: stringResource(R.string.ai_chat),
                        style = LegadoTheme.typography.titleSmallEmphasized,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Box {
                    MediumTonalButton(
                        onClick = { overflowExpanded = true },
                        icon = Icons.Default.MoreVert,
                        contentDescription = stringResource(R.string.ai_more),
                    )
                    AiChatOverflowMenu(
                        expanded = overflowExpanded,
                        onDismiss = { overflowExpanded = false },
                        onNewChat = { viewModel.onIntent(AiChatIntent.NewBookChat) },
                        onMaximize = { maximized = !maximized },
                        onMinimize = onMinimize,
                        onClose = onDismiss,
                        maximized = maximized,
                    )
                }
            }

            if (toast != null) {
                AppText(
                    text = toast.orEmpty(),
                    style = LegadoTheme.typography.labelMedium,
                    color = LegadoTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            // 消息列表。
            val listState = rememberLazyListState()
            LaunchedEffect(state.messages.size, state.streamingMessage != null) {
                if (state.messages.isNotEmpty()) {
                    runCatching { listState.animateScrollToItem(state.messages.size - 1) }
                }
            }
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp),
                verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp),
            ) {
                items(state.messages, key = { it.id }) { msg ->
                    // 与主对话框完全一致的富文本渲染：Markdown / 思考链 / 工具时间线 / 书籍卡片 / 复制 / 分支。
                    val isUser = msg.role == AiMessageRole.USER
                    val messageCard = @Composable {
                        AiGeneratedMessageContent(
                            isUser = isUser,
                            isAssistant = msg.role == AiMessageRole.ASSISTANT,
                            isStreaming = false,
                            message = msg,
                            onCopy = {
                                scope.launch {
                                    runCatching {
                                        clipboard.setClipEntry(
                                            ClipEntry(ClipData.newPlainText("content", msg.content))
                                        )
                                    }
                                }
                            },
                            onRegenerate = if (msg.role == AiMessageRole.ASSISTANT && msg.parentMessageId != null) {
                                { viewModel.onIntent(AiChatIntent.RegenerateMessage(msg.id)) }
                            } else null,
                            onSwitchBranch = if (msg.totalBranches > 1) { direction ->
                                val siblings = state.messages.filter {
                                    it.parentMessageId == msg.parentMessageId && it.role == msg.role
                                }
                                val currentIdx = siblings.indexOfFirst { it.id == msg.id }
                                if (currentIdx >= 0) {
                                    val targetIdx = when (direction) {
                                        -1 -> (currentIdx - 1).coerceAtLeast(0)
                                        1 -> (currentIdx + 1).coerceAtMost(siblings.size - 1)
                                        else -> currentIdx
                                    }
                                    siblings.getOrNull(targetIdx)?.let {
                                        viewModel.onIntent(AiChatIntent.SwitchBranch(it.id))
                                    }
                                }
                            } else null,
                            modifier = if (isUser) Modifier.padding(12.dp)
                            else Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                        )
                    }
                    if (isUser) {
                        androidx.compose.foundation.layout.Box(
                            modifier = Modifier.fillMaxWidth(),
                            contentAlignment = Alignment.CenterEnd,
                        ) {
                            GlassCard(
                                containerColor = LegadoTheme.colorScheme.secondaryContainer,
                                modifier = Modifier.fillMaxWidth(0.92f),
                            ) { messageCard() }
                        }
                    } else {
                        messageCard()
                    }
                }
                state.streamingMessage?.let { streaming ->
                    item {
                        AiGeneratedMessageContent(
                            isUser = false,
                            isAssistant = true,
                            isStreaming = true,
                            message = streaming,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                        )
                    }
                }
            }

            // 快捷指令按钮行已按用户要求移除（功能可从顶栏工具箱、+号菜单、划词菜单进入）。

            // 输入栏：前置「添加」触发器（切换模型 + 思考模式 + 技能）。
            // 划词「AI」入口带进来的文字预填到输入框。
            var draft by remember { mutableStateOf(if (skillId == null) initialDraft else "") }
            LaunchedEffect(initialDraft) {
                if (initialDraft.isNotBlank()) draft = initialDraft
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AiAddMenuTrigger(
                    reasoningLevel = state.reasoningLevel,
                    skills = state.availableSkills,
                    enabled = !state.isSending,
                    models = state.availableModels,
                    currentModelId = state.currentModelId,
                    onSelectModel = { viewModel.onIntent(AiChatIntent.SelectModel(it)) },
                    onLevelChange = { viewModel.onIntent(AiChatIntent.UpdateReasoningLevel(it)) },
                    onStartSkill = { viewModel.onIntent(AiChatIntent.StartSkillTask(it)) },
                )
                Spacer(Modifier.size(6.dp))
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = LegadoTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 40.dp, max = 96.dp),
                ) {
                    BasicTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        enabled = !state.isSending,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        textStyle = LegadoTheme.typography.bodyMedium.copy(
                            color = LegadoTheme.colorScheme.onSurface
                        ),
                        cursorBrush = SolidColor(LegadoTheme.colorScheme.primary),
                        decorationBox = { inner ->
                            if (draft.isEmpty()) {
                                AppText(
                                    text = stringResource(R.string.ai_chat_input_hint),
                                    style = LegadoTheme.typography.bodyMedium,
                                    color = LegadoTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            inner()
                        },
                    )
                }
                Spacer(Modifier.size(6.dp))
                SmallPlainButton(
                    onClick = {
                        val text = draft.trim()
                        if (text.isNotBlank()) {
                            draft = ""
                            viewModel.onIntent(AiChatIntent.SendMessage(text))
                        }
                    },
                    icon = Icons.AutoMirrored.Filled.Send,
                    contentDescription = stringResource(R.string.ai_send),
                )
            }
        }
        } // else：小窗自己那套紧凑 UI
    }

    AiConversationMenuSheet(
        show = menuSheetShown,
        onDismissRequest = { menuSheetShown = false },
        conversations = state.conversations,
        currentConversationId = state.currentConversationId,
        onNewChat = { viewModel.onIntent(AiChatIntent.NewBookChat) },
        onSelectConversation = { viewModel.onIntent(AiChatIntent.SelectConversation(it)) },
        onDeleteConversations = { viewModel.onIntent(AiChatIntent.DeleteConversations(it)) },
        onRenameConversation = { id, title -> viewModel.onIntent(AiChatIntent.RenameConversation(id, title)) },
        onSetPinned = { ids, pinned -> viewModel.onIntent(AiChatIntent.SetConversationsPinned(ids, pinned)) },
    )

    // v40 可见功能：工具箱分组开关 + 工作区面板，与主对话框功能一致。
    AiToolboxSheet(
        show = toolboxShown,
        onDismissRequest = { toolboxShown = false },
    )
    if (state.workspaceOpen) {
        AiWorkspaceSheet(
            artifacts = state.workspaceArtifacts,
            workspaceFiles = state.workspaceFiles,
            onExport = { viewModel.onIntent(AiChatIntent.ExportWorkspace) },
            onSaveCurrent = { viewModel.onIntent(AiChatIntent.SaveConversationToWorkspace) },
            onDismiss = { viewModel.onIntent(AiChatIntent.CloseWorkspace) },
        )
    }
}
