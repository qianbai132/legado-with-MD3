package io.legado.app.help.ai

import io.legado.app.domain.model.AiExtendedMemory
import io.legado.app.help.config.AtomicTextFileStore
import io.legado.app.utils.GSON
import splitties.init.appCtx
import java.io.File

/**
 * 扩展记忆：不改动 Room 的 ai_memory 表，用 JSON 文件实现带全文检索的记忆。
 * 零数据库迁移风险、零数据丢失。提供关键词子串检索 + importance 评分，
 * 代替 Archive 的 FTS4/bm25（损失相关性排序，但保留全部数据）。
 */
object AiMemoryExtended {

    private val storeFile = File(appCtx.filesDir, "ai_memory_extended.json")
    private val store = AtomicTextFileStore(storeFile)
    private val lock = Any()

    @Volatile
    private var cache: MutableList<AiExtendedMemory>? = null

    fun all(): List<AiExtendedMemory> = synchronized(lock) {
        cache ?: load().also { cache = it }
    }

    fun upsert(memory: AiExtendedMemory) = synchronized(lock) {
        val list = all().toMutableList()
        val idx = list.indexOfFirst { it.id == memory.id }
        if (idx >= 0) list[idx] = memory else list.add(memory)
        persist(list)
    }

    fun delete(id: String): Boolean = synchronized(lock) {
        val list = all().toMutableList()
        val removed = list.removeAll { it.id == id }
        if (removed) persist(list)
        removed
    }

    /** 关键词全文检索：子串命中 + importance 加权，返回最相关的若干条。 */
    fun search(query: String, limit: Int = 10): List<AiExtendedMemory> {
        if (query.isBlank()) return all().sortedByDescending { it.importance }.take(limit)
        val lower = query.lowercase().split(Regex("[\\s,，]+")).filter { it.isNotBlank() }
        return all().mapNotNull { m ->
            val hay = (m.content + " " + m.tags.joinToString(" ")).lowercase()
            val hits = lower.count { hay.contains(it) }
            if (hits > 0) (hits * 10 + m.importance) to m else null
        }
            .sortedByDescending { it.first }
            .map { it.second }
            .take(limit)
    }

    /** 供提示词注入：按 importance 取高价值记忆。 */
    fun forPrompt(limit: Int = 20): List<AiExtendedMemory> =
        all().filter { it.enabled }.sortedByDescending { it.importance }.take(limit)

    private fun load(): MutableList<AiExtendedMemory> {
        if (!storeFile.exists()) return mutableListOf()
        return runCatching {
            val type = object : com.google.gson.reflect.TypeToken<MutableList<AiExtendedMemory>>() {}.type
            GSON.fromJson<MutableList<AiExtendedMemory>>(storeFile.readText(Charsets.UTF_8), type)
                ?: mutableListOf()
        }.getOrElse { mutableListOf() }
    }

    private fun persist(list: List<AiExtendedMemory>) {
        val text = GSON.toJson(list)
        store.writeVerified(text) { raw ->
            val t = raw.trim()
            t.startsWith("[") && t.endsWith("]") && runCatching {
                GSON.fromJson(t, com.google.gson.JsonArray::class.java) != null
            }.getOrDefault(false)
        }
        cache = list.toMutableList()
    }
}
