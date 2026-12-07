package io.legado.app.help.ai

import android.content.Intent
import io.legado.app.service.AiChatGenerationService
import io.legado.app.utils.startForegroundServiceCompat
import splitties.init.appCtx
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * AI 任务前台保活注册表。
 * 任务发起时 retain()，流式过程中 update() 刷新通知栏进度，结束 release()。
 * 只要还有活跃任务，前台服务就保持运行，切 App / 锁屏 / 最小化对话窗都不中断生成。
 */
object AiTaskKeepAlive {

    private const val NOTIFY_THROTTLE_MILLIS = 700L
    private const val MAX_CONTENT_LENGTH = 160

    data class TaskState(
        val id: String,
        val title: String,
        val content: String = "",
        val progressText: String = "",
        val kind: String = KIND_GENERIC,
        val updatedAt: Long = System.currentTimeMillis()
    ) {
        val displayText: String
            get() = listOf(content, progressText)
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .joinToString(" · ")
                .ifBlank { title }
    }

    const val KIND_GENERIC = "generic"
    const val KIND_CHAT = "chat"
    const val KIND_READ_AI = "read_ai"
    const val KIND_IMAGE = "image"
    const val KIND_TRANSLATE = "translate"

    private val activeTasks = ConcurrentHashMap<String, TaskState>()
    private var lastNotifyAt = 0L

    val activeCount: Int get() = activeTasks.size

    val title: String get() = latestTask()?.title ?: "AI任务处理中"

    val content: String get() = latestTask()?.displayText ?: title

    fun activeTaskSnapshot(): List<TaskState> =
        activeTasks.values.sortedByDescending { it.updatedAt }

    /** 注册一个后台任务，返回 taskId，结束时传给 release()。 */
    fun retain(title: String, content: String = "", kind: String = KIND_GENERIC): String {
        val taskId = UUID.randomUUID().toString()
        activeTasks[taskId] = TaskState(
            id = taskId,
            title = title.ifBlank { "AI任务处理中" },
            content = cleanContent(content),
            kind = kind
        )
        notifyService(AiChatGenerationService.ACTION_REFRESH, force = true)
        return taskId
    }

    /** 流式更新通知栏进度（有节流，避免刷新过频）。 */
    fun update(
        taskId: String?,
        title: String? = null,
        content: String? = null,
        progressText: String? = null,
        force: Boolean = false
    ) {
        if (taskId.isNullOrBlank()) return
        val current = activeTasks[taskId] ?: return
        activeTasks[taskId] = current.copy(
            title = title?.takeIf { it.isNotBlank() } ?: current.title,
            content = content?.let(::cleanContent) ?: current.content,
            progressText = progressText?.let(::cleanContent) ?: current.progressText,
            updatedAt = System.currentTimeMillis()
        )
        notifyService(AiChatGenerationService.ACTION_REFRESH, force = force)
    }

    /** 任务结束。最后一个任务释放时停止前台服务。 */
    fun release(taskId: String?) {
        if (taskId.isNullOrBlank()) return
        activeTasks.remove(taskId)
        notifyService(
            if (activeTasks.isEmpty()) AiChatGenerationService.ACTION_STOP
            else AiChatGenerationService.ACTION_REFRESH,
            force = true
        )
    }

    private fun latestTask(): TaskState? = activeTaskSnapshot().maxByOrNull { it.updatedAt }

    private fun notifyService(action: String, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && action == AiChatGenerationService.ACTION_REFRESH &&
            now - lastNotifyAt < NOTIFY_THROTTLE_MILLIS
        ) {
            return
        }
        lastNotifyAt = now
        val intent = Intent(appCtx, AiChatGenerationService::class.java).apply { this.action = action }
        runCatching { appCtx.startForegroundServiceCompat(intent) }
    }

    private fun cleanContent(raw: String): String = raw
        .replace(Regex("data:image/[^\\s\"')]+"), "data:image/<stored>")
        .replace(Regex("```legado-tool-events[\\s\\S]*?```"), "")
        .replace(Regex("\\s+"), " ")
        .trim()
        .take(MAX_CONTENT_LENGTH)
}
