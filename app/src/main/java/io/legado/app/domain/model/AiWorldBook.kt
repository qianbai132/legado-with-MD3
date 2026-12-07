package io.legado.app.domain.model

/**
 * 世界书（Lorebook）数据模型：按关键词命中把条目内容注入 AI 提示词，
 * 用于让 AI 记住书名设定、人物、术语等。存 JSON 文件，不进 Room。
 */

data class AiWorldBook(
    val id: String,
    val name: String,
    val description: String = "",
    val enabled: Boolean = true,
    /** global = 对所有对话生效；book = 仅绑定 bookKey 的书生效。 */
    val scope: String = "global",
    val bookKey: String = "",
    /** 一次对话最多注入的条目数。 */
    val maxEntries: Int = 12,
    val entries: MutableList<AiWorldBookEntry> = mutableListOf(),
)

data class AiWorldBookEntry(
    val id: String,
    val title: String = "",
    val content: String,
    /** 触发注入的关键词（大小写不敏感的子串匹配）。 */
    val keywords: MutableList<String> = mutableListOf(),
    val enabled: Boolean = true,
    /** 常驻条目：无视关键词，每次都注入。 */
    val constant: Boolean = false,
    val priority: Int = 0,
    /** 0 = 默认位置（提示词末尾）。 */
    val order: Int = 0,
)
