package io.legado.app.help.ai

import io.legado.app.domain.model.AiWorldBook
import io.legado.app.domain.model.AiWorldBookEntry
import io.legado.app.help.config.AtomicTextFileStore
import io.legado.app.utils.GSON
import splitties.init.appCtx
import java.io.File

/**
 * 世界书管理器：单例 + JSON 文件持久化（原子写），不依赖 Room。
 * 对话构建时按关键词命中检索条目，注入 system prompt。
 */
object AiWorldBookManager {

    private val storeFile = File(appCtx.filesDir, "ai_world_books.json")
    private val store = AtomicTextFileStore(storeFile)

    @Volatile
    private var cache: MutableList<AiWorldBook>? = null

    private val lock = Any()

    fun all(): List<AiWorldBook> = synchronized(lock) {
        cache ?: load().also { cache = it }
    }

    fun get(id: String): AiWorldBook? = all().firstOrNull { it.id == id }

    fun upsert(book: AiWorldBook) = synchronized(lock) {
        val list = all().toMutableList()
        val idx = list.indexOfFirst { it.id == book.id }
        if (idx >= 0) list[idx] = book else list.add(book)
        persist(list)
    }

    fun delete(id: String): Boolean = synchronized(lock) {
        val list = all().toMutableList()
        val removed = list.removeAll { it.id == id }
        if (removed) persist(list)
        removed
    }

    /**
     * 按对话文本检索应注入的条目。
     * @param bookKey 当前书籍标识（"" 表示全局对话）；scope=book 的条目只在匹配时参与。
     * @return 已排序的条目内容列表（标题 + 正文），调用方负责拼进提示词。
     */
    fun retrieve(text: String, bookKey: String = ""): List<Pair<String, String>> {
        val lower = text.lowercase()
        val candidates = mutableListOf<Pair<Int, AiWorldBookEntry>>()
        all().filter { it.enabled }.forEach { book ->
            if (book.scope == "book" && book.bookKey.isNotBlank() && book.bookKey != bookKey) return@forEach
            book.entries.filter { it.enabled }.forEach { entry ->
                val score = score(entry, lower)
                if (score > 0) candidates += score to entry
            }
        }
        val maxTotal = 4800
        val result = mutableListOf<Pair<String, String>>()
        var used = 0
        candidates.sortedWith(compareByDescending<Pair<Int, AiWorldBookEntry>> { it.first }
            .thenBy { it.second.order })
            .take(12)
            .forEach { (_, entry) ->
                val body = entry.content.take(1200)
                if (used + body.length > maxTotal) return@forEach
                result += (entry.title.ifBlank { "设定" }) to body
                used += body.length
            }
        return result
    }

    private fun score(entry: AiWorldBookEntry, lowerText: String): Int {
        if (entry.constant) return 1000 + entry.priority
        var best = 0
        entry.keywords.forEach { kw ->
            val k = kw.trim().lowercase()
            if (k.isNotBlank() && lowerText.contains(k)) {
                best = maxOf(best, 100 + k.length + entry.priority)
            }
        }
        return best
    }

    private fun load(): MutableList<AiWorldBook> {
        if (!storeFile.exists()) return mutableListOf()
        return runCatching {
            val type = object : com.google.gson.reflect.TypeToken<MutableList<AiWorldBook>>() {}.type
            GSON.fromJson<MutableList<AiWorldBook>>(storeFile.readText(Charsets.UTF_8), type)
                ?: mutableListOf()
        }.getOrElse { mutableListOf() }
    }

    private fun persist(list: List<AiWorldBook>) {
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
