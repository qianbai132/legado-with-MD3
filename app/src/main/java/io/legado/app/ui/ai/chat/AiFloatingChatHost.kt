package io.legado.app.ui.ai.chat

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.legado.app.R
import io.legado.app.ui.book.read.AiBookChatWindow
import io.legado.app.ui.theme.LegadoTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * AI 对话悬浮窗的全局状态。悬浮窗从阅读页提升到 MainActivity 顶层后，可全 App 显示；
 * 最小化只收起窗口 UI，不销毁 ViewModel、不取消正在运行的生成任务。
 */
object AiFloatingChatController {
    data class ChatRequest(
        val bookUrl: String,
        val bookName: String,
        val chapterTitle: String = "",
        val skillId: String? = null,
        val skillName: String? = null,
        /** 划词「AI」入口带进来的文字，预填到聊天输入框。 */
        val initialDraft: String = "",
        /** 划词动作(翻译/生图/总结等)打开即自动发送的完整 prompt。 */
        val initialPrompt: String = "",
        /**
         * 每次打开生成的唯一 id。最小化/恢复复用同一请求(nonce 不变)→不重复初始化、不打断生成；
         * 再次划词/重新打开是新请求(nonce 变化)→正常初始化。
         */
        val nonce: String = System.nanoTime().toString(),
    )

    private val _request = MutableStateFlow<ChatRequest?>(null)
    val request = _request.asStateFlow()

    private val _minimized = MutableStateFlow(false)
    val minimized = _minimized.asStateFlow()

    /** 全局悬浮球开关：无对话时是否显示常驻 AI 入口。 */
    private val _globalFabVisible = MutableStateFlow(true)
    val globalFabVisible = _globalFabVisible.asStateFlow()

    fun setGlobalFabVisible(visible: Boolean) {
        _globalFabVisible.value = visible
    }

    /**
     * 当前是否处于阅读页。阅读页有自己的 AiQuickFab（贴边半隐藏、带书籍上下文），
     * 因此当阅读页活跃时隐藏全局悬浮球，保证任意时刻屏幕上只有一个 AI 入口，避免两个球重叠。
     */
    private val _readerPageActive = MutableStateFlow(false)
    val readerPageActive = _readerPageActive.asStateFlow()

    fun setReaderPageActive(active: Boolean) {
        _readerPageActive.value = active
    }

    /** 全局悬浮球位置（dp），跨页面保留。 */
    private val _globalFabX = MutableStateFlow(0f)
    val globalFabX = _globalFabX.asStateFlow()
    private val _globalFabY = MutableStateFlow(0f)
    val globalFabY = _globalFabY.asStateFlow()

    fun setGlobalFabPosition(x: Float, y: Float) {
        _globalFabX.value = x
        _globalFabY.value = y
    }

    /** 从任意页面打开一个不带书籍上下文的全局对话。 */
    fun openGlobal() {
        _request.value = ChatRequest(
            bookUrl = GLOBAL_BOOK_URL,
            bookName = "",
            chapterTitle = "",
            skillId = null,
            skillName = null,
            initialDraft = "",
        )
        _minimized.value = false
    }

    val isGlobalRequest: Boolean
        get() = _request.value?.bookUrl == GLOBAL_BOOK_URL

    const val GLOBAL_BOOK_URL = "__global__"

    /** 最小化气泡的位置（dp），跨页面保留。 */
    private val _bubbleX = MutableStateFlow(0f)
    val bubbleX = _bubbleX.asStateFlow()
    private val _bubbleY = MutableStateFlow(0f)
    val bubbleY = _bubbleY.asStateFlow()

    fun open(req: ChatRequest) {
        _request.value = req
        _minimized.value = false
    }

    fun minimize() {
        _minimized.value = true
    }

    fun restore() {
        _minimized.value = false
    }

    fun close() {
        _request.value = null
        _minimized.value = false
    }

    fun setBubblePosition(x: Float, y: Float) {
        _bubbleX.value = x
        _bubbleY.value = y
    }
}

/**
 * 挂在 MainActivity 顶层、浮在所有导航页面之上的 AI 对话宿主。
 * 有请求且未最小化时显示完整对话小窗；最小化时显示唯一的可拖动气泡（变色提示后台任务）。
 */
@Composable
fun AiFloatingChatHost() {
    val request by AiFloatingChatController.request.collectAsStateWithLifecycle()
    val minimized by AiFloatingChatController.minimized.collectAsStateWithLifecycle()
    val globalFabVisible by AiFloatingChatController.globalFabVisible.collectAsStateWithLifecycle()
    val readerPageActive by AiFloatingChatController.readerPageActive.collectAsStateWithLifecycle()
    val req = request
    if (req == null) {
        // 无对话时：常驻全局 AI 入口，任意页面可点开对话。
        // 阅读页有自己的 AiQuickFab（更贴合阅读场景），此处隐藏全局球，避免两个球重叠。
        if (globalFabVisible && !readerPageActive) {
            GlobalAiFab(onClick = { AiFloatingChatController.openGlobal() })
        }
        return
    }
    if (minimized) {
        AiFloatingChatBubble(
            onRestore = { AiFloatingChatController.restore() },
            onClose = { AiFloatingChatController.close() },
        )
    } else {
        AiBookChatWindow(
            bookUrl = req.bookUrl,
            bookName = req.bookName,
            chapterTitle = req.chapterTitle,
            skillId = req.skillId,
            skillName = req.skillName,
            initialDraft = req.initialDraft,
            initialPrompt = req.initialPrompt,
            nonce = req.nonce,
            onMinimize = { AiFloatingChatController.minimize() },
            onDismiss = { AiFloatingChatController.close() },
        )
    }
}

/** 最小化后的唯一悬浮气泡：变色提示 AI 在后台运行，可拖动、点击恢复、长按关闭。 */
@Composable
private fun AiFloatingChatBubble(
    onRestore: () -> Unit,
    onClose: () -> Unit,
) {
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val screenW = configuration.screenWidthDp.toFloat()
    val screenH = configuration.screenHeightDp.toFloat()
    val size = 56f
    var offsetX by remember { mutableFloatStateOf(AiFloatingChatController.bubbleX.value) }
    var offsetY by remember { mutableFloatStateOf(AiFloatingChatController.bubbleY.value) }
    var dragging by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (offsetX == 0f && offsetY == 0f) {
            offsetX = (screenW - size - 16f).coerceAtLeast(0f)
            offsetY = (screenH - size - 96f).coerceAtLeast(0f)
        }
    }
    LaunchedEffect(screenW, screenH) {
        offsetX = offsetX.coerceIn(0f, (screenW - size).coerceAtLeast(0f))
        offsetY = offsetY.coerceIn(0f, (screenH - size).coerceAtLeast(0f))
    }
    val shownX by animateFloatAsState(
        targetValue = offsetX,
        animationSpec = if (dragging) snap() else tween(200, easing = FastOutSlowInEasing),
        label = "aiBubbleX",
    )
    val shownY by animateFloatAsState(
        targetValue = offsetY,
        animationSpec = if (dragging) snap() else tween(200, easing = FastOutSlowInEasing),
        label = "aiBubbleY",
    )
    // 最小化状态用主色强调（区别于普通悬浮球），提示 AI 仍在后台运行。
    val bubbleColor = LegadoTheme.colorScheme.primary
    val bubbleContentColor = LegadoTheme.colorScheme.onPrimary
    Surface(
        shape = RoundedCornerShape(28.dp),
        color = bubbleColor,
        shadowElevation = 10.dp,
        modifier = Modifier
            .offset(x = shownX.dp, y = shownY.dp)
            .size(size.dp)
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragStart = { dragging = true },
                    onDragEnd = {
                        dragging = false
                        AiFloatingChatController.setBubblePosition(offsetX, offsetY)
                    },
                    onDragCancel = { dragging = false },
                ) { change, amount ->
                    change.consume()
                    offsetX = (offsetX + amount.x / density.density)
                        .coerceIn(0f, (screenW - size).coerceAtLeast(0f))
                    offsetY = (offsetY + amount.y / density.density)
                        .coerceIn(0f, (screenH - size).coerceAtLeast(0f))
                }
            }
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { onRestore() },
                    onLongPress = { onClose() },
                )
            },
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = Icons.Default.AutoAwesome,
                contentDescription = stringResource(R.string.ai_chat),
                tint = bubbleContentColor,
            )
        }
    }
}

/**
 * 常驻全局 AI 入口悬浮球：无对话、且不在阅读页时显示，点击即可打开全局对话。
 * 可拖动、位置跨页面保留；松手吸附到左右边缘，避免停在屏幕中间遮挡正文。
 *
 * 注意：这里刻意**不做长按隐藏**——此前长按会直接隐藏且没有恢复入口，
 * 用户反馈「长按消失后找不到」。现在长按改为无副作用，球始终可见可恢复。
 */
@Composable
private fun GlobalAiFab(onClick: () -> Unit) {
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val screenW = configuration.screenWidthDp.toFloat()
    val screenH = configuration.screenHeightDp.toFloat()
    val size = 52f
    // 边界约束：顶部留出状态栏，底部留出导航栏/听书胶囊，避免挡住内容和误触。
    val topLimit = 72f
    val bottomGap = 132f
    val minY = topLimit
    val maxY = (screenH - size - bottomGap).coerceAtLeast(minY)
    val maxX = (screenW - size).coerceAtLeast(0f)

    var offsetX by remember { mutableFloatStateOf(AiFloatingChatController.globalFabX.value) }
    var offsetY by remember { mutableFloatStateOf(AiFloatingChatController.globalFabY.value) }
    var dragging by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (offsetX == 0f && offsetY == 0f) {
            offsetX = maxX - 16f
            offsetY = maxY
        }
    }
    LaunchedEffect(screenW, screenH) {
        offsetX = offsetX.coerceIn(0f, maxX)
        offsetY = offsetY.coerceIn(minY, maxY)
    }
    val shownX by animateFloatAsState(
        targetValue = offsetX,
        animationSpec = if (dragging) snap() else tween(200, easing = FastOutSlowInEasing),
        label = "globalAiFabX",
    )
    val shownY by animateFloatAsState(
        targetValue = offsetY,
        animationSpec = if (dragging) snap() else tween(200, easing = FastOutSlowInEasing),
        label = "globalAiFabY",
    )
    Surface(
        shape = RoundedCornerShape(26.dp),
        color = LegadoTheme.colorScheme.primaryContainer,
        shadowElevation = 8.dp,
        modifier = Modifier
            .offset(x = shownX.dp, y = shownY.dp)
            .size(size.dp)
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragStart = { dragging = true },
                    onDragEnd = {
                        dragging = false
                        // 松手吸附到左右边缘，避免停在正中间挡正文。
                        offsetX = if (offsetX < screenW / 2f) 8f else maxX - 8f
                        offsetY = offsetY.coerceIn(minY, maxY)
                        AiFloatingChatController.setGlobalFabPosition(offsetX, offsetY)
                    },
                    onDragCancel = { dragging = false },
                ) { change, amount ->
                    change.consume()
                    offsetX = (offsetX + amount.x / density.density).coerceIn(0f, maxX)
                    offsetY = (offsetY + amount.y / density.density).coerceIn(minY, maxY)
                }
            }
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { onClick() },
                    // 长按不再隐藏，避免「消失后找不到」；无副作用即可。
                )
            },
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = Icons.Default.AutoAwesome,
                contentDescription = stringResource(R.string.ai_chat),
                tint = LegadoTheme.colorScheme.onPrimaryContainer,
            )
        }
    }
}
