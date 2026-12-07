package io.legado.app.domain.model

/** 扩展记忆条目：带标签、重要性与启用开关，存 JSON 文件（不进 Room）。 */
data class AiExtendedMemory(
    val id: String,
    val content: String,
    val tags: List<String> = emptyList(),
    val importance: Int = 0,
    val enabled: Boolean = true,
    val updatedAt: Long = System.currentTimeMillis(),
)
