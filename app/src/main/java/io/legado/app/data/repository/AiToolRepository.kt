package io.legado.app.data.repository

import com.google.gson.JsonObject
import io.legado.app.data.dao.AiArtifactDao
import io.legado.app.data.dao.BookChapterDao
import io.legado.app.data.dao.BookDao
import io.legado.app.data.dao.BookSourceDao
import io.legado.app.data.dao.RssSourceDao
import io.legado.app.data.dao.BookmarkDao
import io.legado.app.data.dao.ReadRecordDao
import io.legado.app.data.entities.AiArtifact
import io.legado.app.data.entities.AiMemory
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookCharacterEvent
import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.data.entities.BookCharacterRelation
import io.legado.app.data.entities.BookKnowledgeEntry
import io.legado.app.data.entities.BookOutlineNode
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.RssSource
import io.legado.app.data.entities.SearchBook
import io.legado.app.domain.gateway.AiMemoryGateway
import io.legado.app.domain.gateway.AiProfileGateway
import io.legado.app.domain.gateway.AiToolGateway
import io.legado.app.domain.gateway.BookKnowledgeGateway
import io.legado.app.domain.gateway.PrivateAccessGateway
import io.legado.app.domain.model.AiToolCall
import io.legado.app.domain.model.AiToolGroup
import io.legado.app.domain.model.AiToolDefinition
import io.legado.app.domain.model.AiToolResult
import io.legado.app.help.ai.AiWorldBookManager
import io.legado.app.help.ai.AiMemoryExtended
import io.legado.app.domain.model.AiWorldBook
import io.legado.app.domain.model.AiImageRequest
import io.legado.app.domain.model.AiExtendedMemory
import io.legado.app.domain.model.AiCapability
import io.legado.app.domain.model.AiWorldBookEntry
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.ContentProcessor
import io.legado.app.help.config.AiImageModelSettings
import io.legado.app.help.config.AppConfigStore
import io.legado.app.constant.PreferKey
import io.legado.app.help.source.exploreKinds
import io.legado.app.model.Debug
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.app.help.http.BackstageWebView
import io.legado.app.model.webBook.WebBook
import io.legado.app.utils.GSON
import io.legado.app.utils.MD5Utils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext
import kotlin.uuid.Uuid

class AiToolRepository(
    private val bookDao: BookDao,
    private val bookChapterDao: BookChapterDao,
    private val bookmarkDao: BookmarkDao,
    private val readRecordDao: ReadRecordDao,
    private val aiArtifactDao: AiArtifactDao,
    private val aiMemoryGateway: AiMemoryGateway,
    private val bookKnowledgeGateway: BookKnowledgeGateway,
    private val privateAccessGateway: PrivateAccessGateway,
    private val aiProfileGateway: AiProfileGateway,
    private val bookSourceRepository: BookSourceRepository,
    private val bookSourceDao: BookSourceDao,
    private val rssSourceDao: RssSourceDao,
    private val aiImageGateway: io.legado.app.domain.gateway.AiImageGateway,
) : AiToolGateway {

    /**
     * 私密书在未获准时一律当作**不存在**：书名、简介、目录、正文都不交给模型。
     *
     * 判定复用与书架/详情页同一套规则（单本标记 ∪ 所属私密分组 + 授权），工具全是同步拼接，
     * 所以走同步读——调用方已经在 Dispatchers.IO 上（见 [execute]）。
     * 返回的错误刻意与"书不存在"完全一致，不泄露"这本书是私密的"。
     */
    private fun isReadable(bookUrl: String): Boolean {
        val facts = bookDao.privateFacts(bookUrl)
        return !facts.isPrivate ||
                privateAccessGateway.isGrantedNow(bookUrl, facts.groupMask)
    }

    private fun Book.isReadable(): Boolean = isReadable(bookUrl)

    /** 只有书名+作者时（书签、阅读统计）按名作者反查一次再判定；查不到就当与私密无关 */
    private fun isReadable(name: String, author: String): Boolean {
        if (name.isBlank() || author.isBlank()) return true
        val book = bookDao.getBook(name, author) ?: return true
        return book.isReadable()
    }

    /**
     * 按需精简后的工具白名单：只放行书源相关、联网搜索、AI 生图、技能加载入口，
     * 以及新增的 App 设置读写工具。其余工具（阅读/知识库/写回/记忆/普通工作区文件）
     * 一律不进入模型请求，减少上下文占用与误调用。
     *
     * 书源驯兽师完整工作流依赖：书源组全部工具 + 工作区书源文件工具
     * （create/import/apply/debug book_source_file），这些必须放行，否则书源做不完整。
     */
    private val allowedToolNames: Set<String> = setOf(
        // 技能加载入口（书源驯兽师靠它加载）
        TOOL_LOAD_SKILL,
        // 书源组：列/读/建/改书源、抓网页、联网搜索、真实搜索、调试、阅读网络工具
        TOOL_LIST_BOOK_SOURCES, TOOL_GET_BOOK_SOURCE, TOOL_CREATE_BOOK_SOURCE,
        TOOL_UPDATE_BOOK_SOURCE, TOOL_FETCH_WEB_PAGE, TOOL_WEB_SEARCH,
        TOOL_SEARCH_WITH_BOOK_SOURCE, TOOL_DEBUG_BOOK_SOURCE,
        TOOL_READING_AJAX, TOOL_READING_WEBVIEW,
        // 工作区书源工作流：建文件/导出文件/应用/调试
        TOOL_WS_CREATE_BOOK_SOURCE_FILE, TOOL_WS_IMPORT_BOOK_SOURCE,
        TOOL_WS_APPLY_BOOK_SOURCE, TOOL_WS_DEBUG_BOOK_SOURCE,
        // 订阅源（RSS）组：列/读/建/改订阅源
        TOOL_LIST_RSS_SOURCES, TOOL_GET_RSS_SOURCE, TOOL_CREATE_RSS_SOURCE,
        TOOL_UPDATE_RSS_SOURCE,
        // AI 生图
        TOOL_GENERATE_IMAGE,
        // App 设置读写
        TOOL_APP_SETTINGS_LIST, TOOL_APP_SETTING_GET, TOOL_APP_SETTING_SET,
    )

    override fun availableTools(): List<AiToolDefinition> {
        // 精简版：白名单工具无条件放行，不受历史分组开关影响，确保书源/联网/生图/设置必在。
        // 其余工具一律不进入模型请求。
        return tools.filter { it.name in allowedToolNames }
    }

    override fun requiresConfirmation(toolName: String): Boolean {
        return toolName in confirmationRequiredTools
    }

    override suspend fun execute(call: AiToolCall): AiToolResult = withContext(Dispatchers.IO) {
        val args = call.arguments.toJsonObject()
        val content = when (call.name) {
            TOOL_SEARCH_BOOKS -> searchBooks(args)
            TOOL_GET_BOOK_DETAIL -> getBookDetail(args)
            TOOL_LIST_BOOK_CHAPTERS -> listBookChapters(args)
            TOOL_GET_CHAPTER_CONTENT -> getChapterContent(args)
            TOOL_GET_CHAPTER_WINDOW -> getChapterWindow(args)
            TOOL_SEARCH_CHAPTER_CONTENT -> searchChapterContent(args)
            TOOL_SEARCH_BOOKMARKS -> searchBookmarks(args)
            TOOL_GET_READING_STATS -> getReadingStats(args)
            TOOL_GET_AI_ARTIFACTS -> getAiArtifacts(args)
            TOOL_SEARCH_BOOK_CHARACTERS -> searchBookCharacters(args)
            TOOL_GET_CHARACTER_PROFILE -> getCharacterProfile(args)
            TOOL_SEARCH_BOOK_KNOWLEDGE -> searchBookKnowledge(args)
            TOOL_GET_BOOK_OUTLINE -> getBookOutline(args)
            TOOL_SAVE_AI_ARTIFACT -> saveAiArtifact(args)
            TOOL_SAVE_BOOK_CHARACTER_PROFILE -> saveBookCharacterProfile(args)
            TOOL_SAVE_BOOK_CHARACTER_EVENT -> saveBookCharacterEvent(args)
            TOOL_SAVE_BOOK_CHARACTER_RELATION -> saveBookCharacterRelation(args)
            TOOL_SAVE_BOOK_KNOWLEDGE_ENTRY -> saveBookKnowledgeEntry(args)
            TOOL_SAVE_BOOK_OUTLINE_NODE -> saveBookOutlineNode(args)
            TOOL_SAVE_MEMORY -> saveMemory(args)
            TOOL_RECALL_MEMORY -> recallMemory(args)
            TOOL_DELETE_MEMORY -> deleteMemory(args)
            TOOL_LOAD_SKILL -> loadSkill(args)
            TOOL_LIST_BOOK_SOURCES -> listBookSources(args)
            TOOL_GET_BOOK_SOURCE -> getBookSource(args)
            TOOL_CREATE_BOOK_SOURCE -> createBookSource(args)
            TOOL_UPDATE_BOOK_SOURCE -> updateBookSource(args)
            TOOL_FETCH_WEB_PAGE -> fetchWebPage(args)
            TOOL_WEB_SEARCH -> webSearch(args)
            TOOL_SEARCH_WITH_BOOK_SOURCE -> searchWithBookSource(args)
            TOOL_DEBUG_BOOK_SOURCE -> debugBookSource(args)
            TOOL_LIST_RSS_SOURCES -> listRssSources(args)
            TOOL_GET_RSS_SOURCE -> getRssSource(args)
            TOOL_CREATE_RSS_SOURCE -> createRssSource(args)
            TOOL_UPDATE_RSS_SOURCE -> updateRssSource(args)
            TOOL_WS_LIST_FILES -> AiWorkspaceToolKit.listFiles(args)
            TOOL_WS_READ_FILE -> AiWorkspaceToolKit.readFile(args)
            TOOL_WS_SEARCH_FILES -> AiWorkspaceToolKit.searchFiles(args)
            TOOL_WS_WRITE_FILE -> AiWorkspaceToolKit.writeFile(args)
            TOOL_WS_REPLACE_TEXT -> AiWorkspaceToolKit.replaceText(args)
            TOOL_WS_REPLACE_REGEX -> AiWorkspaceToolKit.replaceRegex(args)
            TOOL_WS_INSERT_TEXT -> AiWorkspaceToolKit.insertText(args)
            TOOL_WS_DELETE_FILE -> AiWorkspaceToolKit.deleteFile(args)
            TOOL_WS_LIST_BACKUPS -> AiWorkspaceToolKit.listBackups(args)
            TOOL_WS_RESTORE_BACKUP -> AiWorkspaceToolKit.restoreBackup(args)
            TOOL_WS_READ_LINES -> AiWorkspaceToolKit.readLines(args)
            TOOL_WS_READ_MATCHES -> AiWorkspaceToolKit.readMatches(args)
            TOOL_WS_SAVE_INPUT_FILE -> AiWorkspaceToolKit.saveInputFile(args)
            TOOL_WS_EDIT_FILE -> AiWorkspaceToolKit.editFile(args)
            TOOL_WS_EDIT_LINES -> AiWorkspaceToolKit.editLines(args)
            TOOL_WS_DIFF_FILE -> AiWorkspaceToolKit.diffFile(args)
            TOOL_WS_CREATE_BACKUP -> AiWorkspaceToolKit.createBackup(args)
            TOOL_WS_CREATE_BOOK_SOURCE_FILE -> AiWorkspaceToolKit.createBookSourceFile(args)
            TOOL_WS_IMPORT_BOOK_SOURCE -> AiWorkspaceToolKit.importBookSource(args)
            TOOL_WS_APPLY_BOOK_SOURCE -> AiWorkspaceToolKit.applyBookSource(args)
            TOOL_WS_DEBUG_BOOK_SOURCE -> AiWorkspaceToolKit.debugBookSource(args)
            TOOL_WB_LIST -> listWorldBooks(args)
            TOOL_WB_UPSERT -> upsertWorldBook(args)
            TOOL_WB_DELETE -> deleteWorldBook(args)
            TOOL_WB_UPSERT_ENTRY -> upsertWorldBookEntry(args)
            TOOL_WB_DELETE_ENTRY -> deleteWorldBookEntry(args)
            TOOL_GENERATE_IMAGE -> generateImage(args)
            TOOL_READING_AJAX -> readingAjax(args)
            TOOL_READING_WEBVIEW -> readingWebview(args)
            TOOL_SAVE_EXT_MEMORY -> saveExtendedMemory(args)
            TOOL_SEARCH_EXT_MEMORY -> searchExtendedMemory(args)
            TOOL_APP_SETTINGS_LIST -> appSettingsList(args)
            TOOL_APP_SETTING_GET -> appSettingGet(args)
            TOOL_APP_SETTING_SET -> appSettingSet(args)
            else -> """{"error":"Unknown tool: ${call.name}"}"""
        }
        AiToolResult(
            callId = call.id,
            name = call.name,
            content = content
        )
    }

    /**
     * AI 可读写的安全设置项白名单：key -> (中文名, 类型)。
     * 类型取值：boolean / int / long / float / string。
     * 仅这些项对 AI 可见可改；私密、加密、备份路径、WebDAV 凭据、签名等危险项一律不在表内。
     */
    private val safeSettings: Map<String, Pair<String, String>> = linkedMapOf(
        PreferKey.fontScale to ("正文字号缩放(整数)" to "int"),
        PreferKey.readBodyToLh to ("正文行距适配" to "boolean"),
        PreferKey.themeMode to ("主题模式(0浅色/1深色/2跟随)" to "string"),
        PreferKey.antiAlias to ("字体抗锯齿" to "boolean"),
        PreferKey.userAgent to ("网络 User-Agent" to "string"),
        PreferKey.showUnread to ("显示未读标记" to "boolean"),
        PreferKey.showUnreadNew to ("显示未读小红点" to "boolean"),
        PreferKey.hideStatusBar to ("阅读时隐藏状态栏" to "boolean"),
        PreferKey.hideNavigationBar to ("阅读时隐藏导航栏" to "boolean"),
        PreferKey.keepLight to ("阅读时保持亮屏(0关/1开)" to "string"),
        PreferKey.readAloudByPage to ("朗读按页分行" to "boolean"),
        PreferKey.ttsFollowSys to ("朗读跟随系统音量" to "boolean"),
        PreferKey.ttsSpeechRate to ("朗读语速(整数)" to "int"),
        PreferKey.autoReadSpeed to ("自动阅读速度" to "int"),
        PreferKey.webPort to ("Web 服务端口" to "int"),
        PreferKey.threadCount to ("下载线程数" to "int"),
        PreferKey.cacheBookThreadCount to ("缓存下载线程数" to "int"),
        PreferKey.preDownloadNum to ("预下载章节数" to "int"),
        PreferKey.bookshelfSort to ("书架排序方式" to "int"),
        PreferKey.bookshelfLayout to ("书架布局" to "int"),
        PreferKey.autoChangeSource to ("自动换源" to "boolean"),
        PreferKey.chineseConverterType to ("简繁转换类型" to "int"),
        PreferKey.recordLog to ("记录日志" to "boolean"),
    )

    private fun readSettingValue(key: String, type: String): Any? = when (type) {
        "boolean" -> AppConfigStore.getBoolean(key)
        "int" -> AppConfigStore.getInt(key)
        "long" -> AppConfigStore.getLong(key)
        "float" -> AppConfigStore.getFloat(key)
        else -> AppConfigStore.getString(key)
    }

    private fun appSettingsList(args: JsonObject): String {
        val query = args.string("query")?.trim().orEmpty()
        val items = safeSettings.filter { (key, meta) ->
            query.isBlank() || key.contains(query, true) || meta.first.contains(query)
        }.map { (key, meta) ->
            mapOf(
                "key" to key,
                "name" to meta.first,
                "type" to meta.second,
                "value" to (readSettingValue(key, meta.second)?.toString() ?: "")
            )
        }
        return GSON.toJson(mapOf("ok" to true, "count" to items.size, "settings" to items))
    }

    private fun appSettingGet(args: JsonObject): String {
        val key = args.string("key")?.trim().orEmpty()
        val meta = safeSettings[key]
            ?: return GSON.toJson(mapOf("ok" to false, "error" to "Setting not allowed or unknown: $key. Call app_settings_list first."))
        return GSON.toJson(
            mapOf(
                "ok" to true, "key" to key, "name" to meta.first,
                "type" to meta.second, "value" to (readSettingValue(key, meta.second)?.toString() ?: "")
            )
        )
    }

    private fun appSettingSet(args: JsonObject): String {
        val key = args.string("key")?.trim().orEmpty()
        val meta = safeSettings[key]
            ?: return GSON.toJson(mapOf("ok" to false, "error" to "Setting not allowed or unknown: $key. Call app_settings_list first."))
        val raw = args.string("value")?.trim().orEmpty()
        return runCatching {
            when (meta.second) {
                "boolean" -> {
                    val v = when (raw.lowercase()) {
                        "true", "1", "yes", "on" -> true
                        "false", "0", "no", "off" -> false
                        else -> throw IllegalArgumentException("value must be true/false")
                    }
                    AppConfigStore.putBoolean(key, v)
                }
                "int" -> AppConfigStore.putInt(key, raw.toInt())
                "long" -> AppConfigStore.putLong(key, raw.toLong())
                "float" -> AppConfigStore.putFloat(key, raw.toFloat())
                else -> AppConfigStore.putString(key, raw)
            }
            GSON.toJson(
                mapOf(
                    "ok" to true, "key" to key, "name" to meta.first,
                    "type" to meta.second, "value" to (readSettingValue(key, meta.second)?.toString() ?: raw)
                )
            )
        }.getOrElse { e ->
            GSON.toJson(mapOf("ok" to false, "error" to "Invalid value for ${meta.second} setting: ${e.message}"))
        }
    }

    /**
     * 渐进式 Skill 加载：不传 name 时只返回「名称 + 描述」索引；传 name 才返回
     * 完整 SKILL.md 正文。只暴露已启用的 Skill，避免长文本常驻系统提示词。
     */
    private suspend fun loadSkill(args: JsonObject): String {
        val skills = aiProfileGateway.listSkills().filter { it.enabled }
        val name = args.string("name")?.trim().orEmpty()
        val result: Map<String, Any?> = if (name.isBlank()) {
            mapOf(
                "ok" to true,
                "hint" to "Call load_skill again with a name to load the full SKILL.md body.",
                "skills" to skills.map { mapOf("name" to it.name, "description" to it.description) }
            )
        } else {
            val skill = skills.firstOrNull { it.name.equals(name, ignoreCase = true) }
            if (skill == null) {
                mapOf(
                    "ok" to false,
                    "error" to "Skill not found: $name",
                    "available" to skills.map { it.name }
                )
            } else {
                mapOf(
                    "ok" to true,
                    "name" to skill.name,
                    "description" to skill.description,
                    "content" to skill.content
                )
            }
        }
        return GSON.toJson(result)
    }

    private fun searchBooks(args: JsonObject): String {
        val query = args.string("query").orEmpty().trim()
        val limit = args.int("limit", 8).coerceIn(1, 20)
        val books = bookDao.all
            .asSequence()
            .filter { it.isReadable() }
            .filter { book ->
                query.isBlank() ||
                    book.name.contains(query, ignoreCase = true) ||
                    book.author.contains(query, ignoreCase = true) ||
                    book.originName.contains(query, ignoreCase = true)
            }
            .sortedByDescending { it.durChapterTime }
            .take(limit)
            .map { it.toSummaryMap() }
            .toList()
        return GSON.toJson(mapOf("books" to books))
    }

    private fun getBookDetail(args: JsonObject): String {
        val book = resolveBook(args) ?: return """{"error":"Book not found"}"""
        return GSON.toJson(
            book.toSummaryMap() + mapOf(
                "bookUrl" to book.bookUrl,
                "kind" to book.kind,
                "intro" to book.getDisplayIntro(),
                "remark" to book.remark,
                "latestChapterTitle" to book.latestChapterTitle,
                "lastCheckCount" to book.lastCheckCount,
                "canUpdate" to book.canUpdate
            )
        )
    }

    private fun listBookChapters(args: JsonObject): String {
        val book = resolveBook(args) ?: return """{"error":"Book not found"}"""
        val query = args.string("query").orEmpty().trim()
        val start = args.int("start", 0).coerceAtLeast(0)
        val limit = args.int("limit", 20).coerceIn(1, 80)
        val chapters = if (query.isBlank()) {
            bookChapterDao.getChapterList(book.bookUrl, start, start + limit - 1)
        } else {
            bookChapterDao.search(book.bookUrl, query).drop(start).take(limit)
        }
        return GSON.toJson(
            mapOf(
                "book" to book.toIdentityMap(),
                "chapters" to chapters.map {
                    mapOf(
                        "index" to it.index,
                        "title" to it.title,
                        "isVolume" to it.isVolume,
                        "wordCount" to it.wordCount,
                        "tag" to it.tag
                    )
                }
            )
        )
    }

    private fun getChapterContent(args: JsonObject): String {
        val book = resolveBook(args) ?: return """{"error":"Book not found"}"""
        val chapterIndex = args.int("chapterIndex", book.durChapterIndex).coerceAtLeast(0)
        val maxChars = args.int("maxChars", 6000).coerceIn(500, 12000)
        val chapter = bookChapterDao.getChapter(book.bookUrl, chapterIndex)
            ?: return """{"error":"Chapter not found"}"""
        val rawContent = BookHelp.getContent(book, chapter)
            ?: return """{"error":"Chapter content is not cached locally"}"""
        val content = ContentProcessor.get(book.name, book.origin)
            .getContent(book, chapter, rawContent, includeTitle = false)
            .toString()
            .take(maxChars)
        return GSON.toJson(
            mapOf(
                "book" to book.toIdentityMap(),
                "chapter" to mapOf("index" to chapter.index, "title" to chapter.title),
                "truncated" to (content.length < rawContent.length),
                "content" to content
            )
        )
    }

    private fun getChapterWindow(args: JsonObject): String {
        val book = resolveBook(args) ?: return """{"error":"Book not found"}"""
        val centerChapterIndex = args.int("chapterIndex", book.durChapterIndex).coerceAtLeast(0)
        val before = args.int("before", 1).coerceIn(0, 5)
        val after = args.int("after", 1).coerceIn(0, 5)
        val maxCharsPerChapter = args.int("maxCharsPerChapter", 2500).coerceIn(300, 6000)
        val start = (centerChapterIndex - before).coerceAtLeast(0)
        val end = centerChapterIndex + after
        val chapters = bookChapterDao.getChapterList(book.bookUrl, start, end)
            .map { chapter ->
                val rawContent = BookHelp.getContent(book, chapter)
                val processedContent = rawContent?.let {
                    ContentProcessor.get(book.name, book.origin)
                        .getContent(book, chapter, it, includeTitle = false)
                        .toString()
                }
                mapOf(
                    "index" to chapter.index,
                    "title" to chapter.title,
                    "isCenter" to (chapter.index == centerChapterIndex),
                    "isCached" to (processedContent != null),
                    "truncated" to ((processedContent?.length ?: 0) > maxCharsPerChapter),
                    "content" to processedContent.orEmpty().take(maxCharsPerChapter)
                )
            }
        return GSON.toJson(
            mapOf(
                "book" to book.toIdentityMap(),
                "centerChapterIndex" to centerChapterIndex,
                "chapters" to chapters
            )
        )
    }

    private fun searchChapterContent(args: JsonObject): String {
        val book = resolveBook(args) ?: return """{"error":"Book not found"}"""
        val query = args.string("query").orEmpty().trim()
        if (query.isBlank()) return """{"error":"query is required"}"""
        val aroundChapterIndex = args.int("aroundChapterIndex", book.durChapterIndex)
        val limit = args.int("limit", 6).coerceIn(1, 20)
        val maxChars = args.int("maxChars", 800).coerceIn(200, 2000)
        val chapters = bookChapterDao.getChapterList(book.bookUrl)
            .sortedWith(
                compareBy<io.legado.app.data.entities.BookChapter> {
                    kotlin.math.abs(it.index - aroundChapterIndex)
                }.thenBy { it.index }
            )
        val matches = mutableListOf<Map<String, Any?>>()
        for (chapter in chapters) {
            if (matches.size >= limit) break
            val rawContent = BookHelp.getContent(book, chapter) ?: continue
            val content = ContentProcessor.get(book.name, book.origin)
                .getContent(book, chapter, rawContent, includeTitle = false)
                .toString()
            val titleMatch = chapter.title.contains(query, ignoreCase = true)
            val contentIndex = content.indexOf(query, ignoreCase = true)
            if (!titleMatch && contentIndex < 0) continue
            val excerpt = if (contentIndex >= 0) {
                content.excerptAround(contentIndex, maxChars)
            } else {
                content.take(maxChars)
            }
            matches += mapOf(
                "index" to chapter.index,
                "title" to chapter.title,
                "matchedTitle" to titleMatch,
                "excerpt" to excerpt,
                "truncated" to (excerpt.length < content.length)
            )
        }
        return GSON.toJson(
            mapOf(
                "book" to book.toIdentityMap(),
                "query" to query,
                "aroundChapterIndex" to aroundChapterIndex,
                "matches" to matches
            )
        )
    }

    private fun searchBookmarks(args: JsonObject): String {
        val query = args.string("query").orEmpty().trim()
        val limit = args.int("limit", 10).coerceIn(1, 30)
        val bookName = args.string("bookName")?.trim().orEmpty()
        val bookAuthor = args.string("bookAuthor")?.trim().orEmpty()
        val bookmarks = bookmarkDao.all
            .asSequence()
            // 私密书未获准时连笔记与正文片段都不给
            .filter { isReadable(it.bookName, it.bookAuthor) }
            .filter { bookmark ->
                (bookName.isBlank() || bookmark.bookName.equals(bookName, ignoreCase = true)) &&
                    (bookAuthor.isBlank() || bookmark.bookAuthor.equals(bookAuthor, ignoreCase = true)) &&
                    (query.isBlank() ||
                        bookmark.bookName.contains(query, ignoreCase = true) ||
                        bookmark.bookAuthor.contains(query, ignoreCase = true) ||
                        bookmark.chapterName.contains(query, ignoreCase = true) ||
                        bookmark.content.contains(query, ignoreCase = true) ||
                        bookmark.bookText.contains(query, ignoreCase = true))
            }
            .sortedWith(compareBy({ it.bookName }, { it.chapterIndex }, { it.chapterPos }))
            .take(limit)
            .map {
                mapOf(
                    "bookName" to it.bookName,
                    "bookAuthor" to it.bookAuthor,
                    "chapterIndex" to it.chapterIndex,
                    "chapterName" to it.chapterName,
                    "chapterPos" to it.chapterPos,
                    "note" to it.content,
                    "text" to it.bookText.take(500),
                    "time" to it.time
                )
            }
            .toList()
        return GSON.toJson(mapOf("bookmarks" to bookmarks))
    }

    private fun getReadingStats(args: JsonObject): String {
        val query = args.string("query").orEmpty().trim()
        val date = args.string("date")?.trim().orEmpty()
        val limit = args.int("limit", 10).coerceIn(1, 30)
        val records = readRecordDao.all
            .asSequence()
            .filter { isReadable(it.bookName, it.bookAuthor) }
            .filter {
                query.isBlank() ||
                    it.bookName.contains(query, ignoreCase = true) ||
                    it.bookAuthor.contains(query, ignoreCase = true)
            }
            .sortedByDescending { it.lastRead }
            .take(limit)
            .map {
                mapOf(
                    "bookName" to it.bookName,
                    "bookAuthor" to it.bookAuthor,
                    "readTimeMillis" to it.readTime,
                    "lastReadTime" to it.lastRead
                )
            }
            .toList()
        val dailyDetails = readRecordDao.allDetail
            .asSequence()
            .filter {
                (date.isBlank() || it.date == date) &&
                    (query.isBlank() ||
                        it.bookName.contains(query, ignoreCase = true) ||
                        it.bookAuthor.contains(query, ignoreCase = true))
            }
            .sortedWith(compareByDescending<io.legado.app.data.entities.readRecord.ReadRecordDetail> { it.date }
                .thenByDescending { it.lastReadTime })
            .take(limit)
            .map {
                mapOf(
                    "date" to it.date,
                    "bookName" to it.bookName,
                    "bookAuthor" to it.bookAuthor,
                    "readTimeMillis" to it.readTime,
                    "readWords" to it.readWords,
                    "firstReadTime" to it.firstReadTime,
                    "lastReadTime" to it.lastReadTime
                )
            }
            .toList()
        return GSON.toJson(
            mapOf(
                "totalReadTimeMillis" to readRecordDao.all.sumOf { it.readTime },
                "recentRecords" to records,
                "dailyDetails" to dailyDetails
            )
        )
    }

    private suspend fun getAiArtifacts(args: JsonObject): String {
        val book = resolveBook(args)
        val taskType = args.string("taskType")?.trim()?.takeIf { it.isNotBlank() }
        val chapterIndex = args.string("chapterIndex")?.toIntOrNull()
        val limit = args.int("limit", 8).coerceIn(1, 30)
        val artifacts = aiArtifactDao.queryArtifacts(
            bookUrl = book?.bookUrl,
            taskType = taskType,
            chapterIndex = chapterIndex,
            limit = limit
        ).map {
            mapOf(
                "id" to it.id,
                "bookUrl" to it.bookUrl,
                "chapterIndex" to it.chapterIndex,
                "taskType" to it.taskType,
                "status" to it.status,
                "modelProfileId" to it.modelProfileId,
                "updatedAt" to it.updatedAt,
                "output" to it.output.orEmpty().take(4000),
                "errorMessage" to it.errorMessage,
                "truncated" to (it.output.orEmpty().length > 4000)
            )
        }
        return GSON.toJson(
            mapOf(
                "book" to book?.toIdentityMap(),
                "artifacts" to artifacts
            )
        )
    }

    private suspend fun searchBookCharacters(args: JsonObject): String {
        val book = resolveBook(args) ?: return """{"error":"Book not found"}"""
        val query = args.string("query").orEmpty().trim()
        val limit = args.int("limit", 8).coerceIn(1, 30)
        val profiles = bookKnowledgeGateway.searchCharacterProfiles(
            bookUrl = book.bookUrl,
            query = query,
            limit = limit,
        ).map { it.toToolMap() }
        return GSON.toJson(
            mapOf(
                "book" to book.toIdentityMap(),
                "query" to query,
                "characters" to profiles,
            )
        )
    }

    private suspend fun getCharacterProfile(args: JsonObject): String {
        val book = resolveBook(args) ?: return """{"error":"Book not found"}"""
        val idOrName = args.string("characterId")
            ?: args.string("characterName")
            ?: return """{"error":"characterId or characterName is required"}"""
        val profile = bookKnowledgeGateway.getCharacterProfile(book.bookUrl, idOrName.trim())
            ?: return """{"error":"Character not found"}"""
        val maxChapterIndex = args.string("maxChapterIndex")?.toIntOrNull()
            ?: args.string("chapterIndex")?.toIntOrNull()
        val limit = args.int("limit", 20).coerceIn(1, 60)
        val events = bookKnowledgeGateway.getCharacterEvents(
            bookUrl = book.bookUrl,
            characterId = profile.id,
            maxChapterIndex = maxChapterIndex,
            limit = limit,
        ).map { it.toToolMap() }
        val relations = bookKnowledgeGateway.getCharacterRelations(
            bookUrl = book.bookUrl,
            characterId = profile.id,
            limit = limit,
        ).map { it.toToolMap() }
        return GSON.toJson(
            mapOf(
                "book" to book.toIdentityMap(),
                "character" to profile.toToolMap(),
                "maxChapterIndex" to maxChapterIndex,
                "events" to events,
                "relations" to relations,
            )
        )
    }

    private suspend fun searchBookKnowledge(args: JsonObject): String {
        val book = resolveBook(args) ?: return """{"error":"Book not found"}"""
        val query = args.string("query").orEmpty().trim()
        val type = args.string("type")?.trim()?.takeIf { it.isNotBlank() }
        val chapterIndex = args.string("chapterIndex")?.toIntOrNull()
        val limit = args.int("limit", 12).coerceIn(1, 50)
        val entries = bookKnowledgeGateway.searchKnowledgeEntries(
            bookUrl = book.bookUrl,
            query = query,
            type = type,
            chapterIndex = chapterIndex,
            limit = limit,
        ).map { it.toToolMap() }
        return GSON.toJson(
            mapOf(
                "book" to book.toIdentityMap(),
                "query" to query,
                "type" to type,
                "chapterIndex" to chapterIndex,
                "entries" to entries,
            )
        )
    }

    private suspend fun getBookOutline(args: JsonObject): String {
        val book = resolveBook(args) ?: return """{"error":"Book not found"}"""
        val chapterIndex = args.string("chapterIndex")?.toIntOrNull()
        val nodeType = args.string("nodeType")?.trim()?.takeIf { it.isNotBlank() }
        val limit = args.int("limit", 20).coerceIn(1, 80)
        val nodes = bookKnowledgeGateway.getOutlineNodes(
            bookUrl = book.bookUrl,
            chapterIndex = chapterIndex,
            nodeType = nodeType,
            limit = limit,
        ).map { it.toToolMap() }
        return GSON.toJson(
            mapOf(
                "book" to book.toIdentityMap(),
                "chapterIndex" to chapterIndex,
                "nodeType" to nodeType,
                "outline" to nodes,
            )
        )
    }

    private suspend fun saveAiArtifact(args: JsonObject): String {
        val book = resolveBook(args) ?: return """{"error":"Book not found"}"""
        val output = args.string("output")?.trim().orEmpty()
        if (output.isBlank()) return """{"error":"output is required"}"""
        val taskType = args.string("taskType")?.trim()?.takeIf { it.isNotBlank() } ?: "ai_note"
        val chapterIndex = args.string("chapterIndex")?.toIntOrNull()
        val now = System.currentTimeMillis()
        val contentHash = MD5Utils.md5Encode(output)
        val promptHash = MD5Utils.md5Encode("tool:$TOOL_SAVE_AI_ARTIFACT:$taskType")
        val artifact = AiArtifact(
            id = "tool_${book.bookUrl}_${chapterIndex ?: "book"}_${taskType}_${contentHash}",
            taskType = taskType,
            bookUrl = book.bookUrl,
            chapterIndex = chapterIndex,
            contentHash = contentHash,
            promptHash = promptHash,
            modelProfileId = "tool",
            status = AiArtifact.STATUS_SUCCESS,
            output = output,
            createdAt = now,
            updatedAt = now
        )
        aiArtifactDao.upsert(artifact)
        return GSON.toJson(
            mapOf(
                "saved" to true,
                "artifactId" to artifact.id,
                "book" to book.toIdentityMap(),
                "taskType" to taskType,
                "chapterIndex" to chapterIndex,
                "updatedAt" to now
            )
        )
    }

    private suspend fun saveBookCharacterProfile(args: JsonObject): String {
        val book = resolveBook(args) ?: return """{"error":"Book not found"}"""
        val name = args.string("name")?.trim().orEmpty()
        if (name.isBlank()) return """{"error":"name is required"}"""
        val now = System.currentTimeMillis()
        val existing = bookKnowledgeGateway.getCharacterProfile(book.bookUrl, name)
        val profile = BookCharacterProfile(
            id = args.string("id")?.trim()?.takeIf { it.isNotBlank() }
                ?: existing?.id
                ?: "character_${MD5Utils.md5Encode("${book.bookUrl}:$name")}",
            bookUrl = book.bookUrl,
            name = name,
            aliasesJson = args.string("aliasesJson") ?: existing?.aliasesJson ?: "[]",
            avatarUri = args.string("avatarUri") ?: existing?.avatarUri,
            tagsJson = args.string("tagsJson") ?: existing?.tagsJson ?: "[]",
            role = args.string("role") ?: existing?.role.orEmpty(),
            voiceGender = args.string("voiceGender") ?: existing?.voiceGender
            ?: BookCharacterProfile.VOICE_GENDER_UNKNOWN,
            voiceAgeBand = args.string("voiceAgeBand") ?: existing?.voiceAgeBand
            ?: BookCharacterProfile.VOICE_AGE_UNKNOWN,
            personality = args.string("personality") ?: existing?.personality.orEmpty(),
            summary = args.string("summary") ?: existing?.summary.orEmpty(),
            status = args.int("status", existing?.status ?: BookCharacterProfile.STATUS_ACTIVE),
            source = args.string("source") ?: BookCharacterProfile.SOURCE_AI,
            confidence = args.float("confidence", existing?.confidence ?: 0.8f),
            createdAt = existing?.createdAt ?: now,
            updatedAt = now,
        )
        bookKnowledgeGateway.upsertCharacterProfile(profile)
        return GSON.toJson(
            mapOf(
                "saved" to true,
                "book" to book.toIdentityMap(),
                "character" to profile.toToolMap()
            )
        )
    }

    private suspend fun saveBookCharacterEvent(args: JsonObject): String {
        val book = resolveBook(args) ?: return """{"error":"Book not found"}"""
        val character = resolveCharacterForKnowledgeTool(book, args)
            ?: return """{"error":"Character not found"}"""
        val content = args.string("content")?.trim().orEmpty()
        if (content.isBlank()) return """{"error":"content is required"}"""
        val now = System.currentTimeMillis()
        val event = BookCharacterEvent(
            id = args.string("id")?.trim()?.takeIf { it.isNotBlank() } ?: Uuid.random()
                .toString(),
            bookUrl = book.bookUrl,
            characterId = character.id,
            chapterIndex = args.string("chapterIndex")?.toIntOrNull(),
            chapterTitle = args.string("chapterTitle").orEmpty(),
            eventTimeText = args.string("eventTimeText").orEmpty(),
            content = content,
            importance = args.int("importance", 0),
            sourceTextHash = args.string("sourceTextHash"),
            evidenceJson = args.string("evidenceJson") ?: "[]",
            source = args.string("source") ?: BookCharacterProfile.SOURCE_AI,
            confidence = args.float("confidence", 0.8f),
            createdAt = now,
            updatedAt = now,
        )
        bookKnowledgeGateway.upsertCharacterEvent(event)
        return GSON.toJson(
            mapOf(
                "saved" to true,
                "book" to book.toIdentityMap(),
                "event" to event.toToolMap()
            )
        )
    }

    private suspend fun saveBookCharacterRelation(args: JsonObject): String {
        val book = resolveBook(args) ?: return """{"error":"Book not found"}"""
        val from = args.string("fromCharacterId")?.let {
            bookKnowledgeGateway.getCharacterProfile(book.bookUrl, it)
        } ?: args.string("fromCharacterName")?.let {
            bookKnowledgeGateway.getCharacterProfile(book.bookUrl, it)
        } ?: return """{"error":"fromCharacterId or fromCharacterName is required"}"""
        val to = args.string("toCharacterId")?.let {
            bookKnowledgeGateway.getCharacterProfile(book.bookUrl, it)
        } ?: args.string("toCharacterName")?.let {
            bookKnowledgeGateway.getCharacterProfile(book.bookUrl, it)
        } ?: return """{"error":"toCharacterId or toCharacterName is required"}"""
        val relationType = args.string("relationType")?.trim().orEmpty()
        if (relationType.isBlank()) return """{"error":"relationType is required"}"""
        val now = System.currentTimeMillis()
        val relation = BookCharacterRelation(
            id = args.string("id")?.trim()?.takeIf { it.isNotBlank() }
                ?: "relation_${MD5Utils.md5Encode("${book.bookUrl}:${from.id}:${to.id}")}",
            bookUrl = book.bookUrl,
            fromCharacterId = from.id,
            toCharacterId = to.id,
            relationType = relationType,
            summary = args.string("summary").orEmpty(),
            attitude = args.string("attitude").orEmpty(),
            evidenceJson = args.string("evidenceJson") ?: "[]",
            chapterIndex = args.string("chapterIndex")?.toIntOrNull(),
            status = args.int("status", BookCharacterProfile.STATUS_ACTIVE),
            source = args.string("source") ?: BookCharacterProfile.SOURCE_AI,
            confidence = args.float("confidence", 0.8f),
            createdAt = now,
            updatedAt = now,
        )
        bookKnowledgeGateway.upsertCharacterRelation(relation)
        return GSON.toJson(
            mapOf(
                "saved" to true,
                "book" to book.toIdentityMap(),
                "relation" to relation.toToolMap()
            )
        )
    }

    private suspend fun saveBookKnowledgeEntry(args: JsonObject): String {
        val book = resolveBook(args) ?: return """{"error":"Book not found"}"""
        val type = args.string("type")?.trim().orEmpty()
        val title = args.string("title")?.trim().orEmpty()
        val content = args.string("content")?.trim().orEmpty()
        if (type.isBlank()) return """{"error":"type is required"}"""
        if (title.isBlank()) return """{"error":"title is required"}"""
        if (content.isBlank()) return """{"error":"content is required"}"""
        val now = System.currentTimeMillis()
        val entry = BookKnowledgeEntry(
            id = args.string("id")?.trim()?.takeIf { it.isNotBlank() } ?: Uuid.random()
                .toString(),
            bookUrl = book.bookUrl,
            type = type,
            title = title,
            keywordsJson = args.string("keywordsJson") ?: "[]",
            content = content,
            scopeStartChapter = args.string("scopeStartChapter")?.toIntOrNull(),
            scopeEndChapter = args.string("scopeEndChapter")?.toIntOrNull(),
            priority = args.int("priority", 0),
            source = args.string("source") ?: BookCharacterProfile.SOURCE_AI,
            confidence = args.float("confidence", 0.8f),
            evidenceJson = args.string("evidenceJson") ?: "[]",
            createdAt = now,
            updatedAt = now,
        )
        bookKnowledgeGateway.upsertKnowledgeEntry(entry)
        return GSON.toJson(
            mapOf(
                "saved" to true,
                "book" to book.toIdentityMap(),
                "entry" to entry.toToolMap()
            )
        )
    }

    private suspend fun saveBookOutlineNode(args: JsonObject): String {
        val book = resolveBook(args) ?: return """{"error":"Book not found"}"""
        val nodeType = args.string("nodeType")?.trim().orEmpty()
        val title = args.string("title")?.trim().orEmpty()
        val summary = args.string("summary")?.trim().orEmpty()
        if (nodeType.isBlank()) return """{"error":"nodeType is required"}"""
        if (title.isBlank()) return """{"error":"title is required"}"""
        if (summary.isBlank()) return """{"error":"summary is required"}"""
        val now = System.currentTimeMillis()
        val node = BookOutlineNode(
            id = args.string("id")?.trim()?.takeIf { it.isNotBlank() } ?: Uuid.random()
                .toString(),
            bookUrl = book.bookUrl,
            parentId = args.string("parentId")?.trim()?.takeIf { it.isNotBlank() },
            nodeType = nodeType,
            title = title,
            summary = summary,
            startChapterIndex = args.string("startChapterIndex")?.toIntOrNull(),
            endChapterIndex = args.string("endChapterIndex")?.toIntOrNull(),
            order = args.int("order", 0),
            source = args.string("source") ?: BookCharacterProfile.SOURCE_AI,
            confidence = args.float("confidence", 0.8f),
            createdAt = now,
            updatedAt = now,
        )
        bookKnowledgeGateway.upsertOutlineNode(node)
        return GSON.toJson(
            mapOf(
                "saved" to true,
                "book" to book.toIdentityMap(),
                "outlineNode" to node.toToolMap()
            )
        )
    }

    private suspend fun saveMemory(args: JsonObject): String {
        val key = args.string("key")?.trim().orEmpty()
        if (key.isBlank()) return """{"error":"key is required"}"""
        val value = args.string("value")?.trim().orEmpty()
        if (value.isBlank()) return """{"error":"value is required"}"""
        val conversationId = args.string("conversationId")?.trim().orEmpty()
        aiMemoryGateway.upsert(
            AiMemory(
                conversationId = conversationId,
                key = key,
                value = value
            )
        )
        return GSON.toJson(mapOf("saved" to true, "key" to key, "scope" to if (conversationId.isBlank()) "global" else "conversation"))
    }

    private suspend fun recallMemory(args: JsonObject): String {
        val conversationId = args.string("conversationId")?.trim().orEmpty()
        val memories = aiMemoryGateway.getForPrompt(conversationId)
        return GSON.toJson(
            mapOf(
                "memories" to memories.map { mapOf("key" to it.key, "value" to it.value, "scope" to if (it.conversationId.isBlank()) "global" else "conversation") }
            )
        )
    }

    private suspend fun deleteMemory(args: JsonObject): String {
        val key = args.string("key")?.trim().orEmpty()
        if (key.isBlank()) return """{"error":"key is required"}"""
        val conversationId = args.string("conversationId")?.trim().orEmpty()
        aiMemoryGateway.delete(conversationId, key)
        return GSON.toJson(mapOf("deleted" to true, "key" to key))
    }

    /**
     * 唯一能吐正文的入口：解析出来的书必须仍然可读，否则一律按"找不到"处理。
     *
     * 这道守卫必须在这里而不是各个工具里——工具是十来处，漏一个就漏一次正文。
     */
    // ---------------- 书源 ----------------

    /**
     * 书源索引。单条规则动辄几十 KB，全量返回会挤占正文预算，所以默认只给
     * url / 名称 / 分组 / 开关，需要规则细节时再调 [getBookSource]。
     */
    private suspend fun listBookSources(args: JsonObject): String {
        val query = args.string("query").orEmpty().trim()
        val group = args.string("group").orEmpty().trim()
        val enabledOnly = args.bool("enabledOnly", false)
        val limit = args.int("limit", 20).coerceIn(1, 100)
        val all = bookSourceRepository.getAll()
        val matched = all.asSequence()
            .filter { !enabledOnly || it.enabled }
            .filter { group.isBlank() || it.bookSourceGroup.orEmpty().contains(group, ignoreCase = true) }
            .filter {
                query.isBlank() ||
                        it.bookSourceName.contains(query, ignoreCase = true) ||
                        it.bookSourceUrl.contains(query, ignoreCase = true) ||
                        it.bookSourceGroup.orEmpty().contains(query, ignoreCase = true)
            }
            .take(limit)
            .map { it.toIndexMap() }
            .toList()
        return GSON.toJson(
            mapOf(
                "total" to all.size,
                "returned" to matched.size,
                "sources" to matched
            )
        )
    }

    /** 读单个书源。raw=false 只看索引，raw=true 给完整可导入 JSON。 */
    private suspend fun getBookSource(args: JsonObject): String {
        val source = resolveBookSource(args)
            ?: return toolError("Book source not found. Call list_book_sources first.")
        val json = if (args.bool("raw", true)) {
            GSON.toJson(source)
        } else {
            GSON.toJson(source.toIndexMap())
        }
        val maxChars = args.int("maxChars", 16000).coerceIn(500, 60000)
        val truncated = json.length > maxChars
        return GSON.toJson(
            mapOf(
                "ok" to true,
                "truncated" to truncated,
                "sourceJson" to if (truncated) json.take(maxChars) else json
            )
        )
    }

    /** 新建书源。url 已存在时拒绝，交给 [updateBookSource]，避免无意覆盖用户已有源。 */
    private suspend fun createBookSource(args: JsonObject): String {
        val text = args.string("sourceJson").orEmpty().trim()
        if (text.isBlank()) return toolError("sourceJson is required: pass one book source JSON object.")
        val source = runCatching { GSON.fromJson(text, BookSource::class.java) }.getOrNull()
            ?: return toolError("sourceJson is not a valid book source JSON object.")
        if (source.bookSourceUrl.isBlank()) return toolError("bookSourceUrl is required.")
        if (source.bookSourceName.isBlank()) return toolError("bookSourceName is required.")
        if (bookSourceRepository.has(source.bookSourceUrl)) {
            return toolError("A book source with this URL already exists. Use update_book_source instead.")
        }
        return runCatching { bookSourceDao.insert(source) }.fold(
            onSuccess = {
                GSON.toJson(
                    mapOf(
                        "ok" to true,
                        "url" to source.bookSourceUrl,
                        "name" to source.bookSourceName,
                        "group" to source.bookSourceGroup,
                        "hint" to "Saved. Call debug_book_source with target=search to verify the rules really work."
                    )
                )
            },
            onFailure = { toolError("Insert failed: ${it.message ?: it.toString()}") }
        )
    }

    /**
     * 局部改书源：只覆盖 patchJson 里出现的字段，嵌套的 rule* 对象按 key 深合并，
     * 所以模型改一条规则不必重发整份书源。
     */
    private suspend fun updateBookSource(args: JsonObject): String {
        val source = resolveBookSource(args)
            ?: return toolError("Book source not found. Call list_book_sources first.")
        val patchText = args.string("patchJson").orEmpty().trim()
        if (patchText.isBlank()) return toolError("patchJson is required: pass a JSON object with the fields to change.")
        val patch = runCatching { GSON.fromJson(patchText, JsonObject::class.java) }.getOrNull()
            ?: return toolError("patchJson is not a valid JSON object.")
        val current = GSON.toJsonTree(source).asJsonObject
        current.deepMerge(patch)
        val merged = runCatching { GSON.fromJson(current, BookSource::class.java) }.getOrNull()
            ?: return toolError("Merged result is not a valid book source.")
        if (merged.bookSourceUrl != source.bookSourceUrl) {
            return toolError("bookSourceUrl cannot be changed.")
        }
        return runCatching { bookSourceDao.update(merged) }.fold(
            onSuccess = {
                GSON.toJson(
                    mapOf(
                        "ok" to true,
                        "url" to merged.bookSourceUrl,
                        "name" to merged.bookSourceName,
                        "patched" to patch.keySet().toList()
                    )
                )
            },
            onFailure = { toolError("Update failed: ${it.message ?: it.toString()}") }
        )
    }

    /**
     * 抓网页源码。带上 sourceUrl 时会复用该源的 header / cookie / 限速，
     * 这正是"照着目标站写规则"时需要的请求环境。
     */
    private suspend fun fetchWebPage(args: JsonObject): String {
        val url = args.string("url").orEmpty().trim()
        if (url.isBlank()) return toolError("url is required.")
        val sourceKey = args.string("sourceUrl").orEmpty().trim()
        val source = if (sourceKey.isBlank()) null else bookSourceRepository.getBookSource(sourceKey)
        val maxChars = args.int("maxChars", 8000).coerceIn(500, 60000)
        val useWebView = args.bool("useWebView", false)
        val response = runCatching {
            AnalyzeUrl(
                mUrl = url,
                baseUrl = source?.bookSourceUrl ?: url,
                source = source,
                coroutineContext = coroutineContext
            ).getStrResponseAwait(useWebView = useWebView)
        }.getOrElse {
            return toolError("Request failed: ${it.message ?: it.toString()}")
        }
        val body = response.body.orEmpty()
        return GSON.toJson(
            mapOf(
                "ok" to response.isSuccessful(),
                "status" to response.code(),
                "url" to response.url,
                "length" to body.length,
                "truncated" to (body.length > maxChars),
                "body" to if (body.length > maxChars) body.take(maxChars) else body
            )
        )
    }

    // ---------------- 扩展记忆工具 ----------------

    private fun saveExtendedMemory(args: JsonObject): String {
        val content = args.string("content")?.trim().orEmpty()
        if (content.isBlank()) return """{"error":"content is required"}"""
        val id = args.string("id")?.trim()?.takeIf { it.isNotBlank() } ?: Uuid.random().toString()
        val tags = args.get("tags")?.takeIf { it.isJsonArray }?.asJsonArray
            ?.map { it.asString.trim() }?.filter { it.isNotBlank() }
            ?: args.string("tags")?.split(",", "，")?.map { it.trim() }
                ?.filter { it.isNotBlank() } ?: emptyList()
        AiMemoryExtended.upsert(
            AiExtendedMemory(
                id = id,
                content = content,
                tags = tags,
                importance = args.int("importance", 0).coerceIn(-10, 100),
                enabled = args.bool("enabled", true),
            )
        )
        return GSON.toJson(mapOf("ok" to true, "id" to id))
    }

    private fun searchExtendedMemory(args: JsonObject): String {
        val query = args.string("query")?.trim().orEmpty()
        val limit = args.int("limit", 10).coerceIn(1, 50)
        val hits = AiMemoryExtended.search(query, limit)
        return GSON.toJson(mapOf(
            "ok" to true,
            "query" to query,
            "count" to hits.size,
            "memories" to hits.map { mapOf("id" to it.id, "content" to it.content, "tags" to it.tags, "importance" to it.importance) }
        ))
    }

    // ---------------- 阅读网络工具 ----------------

    /** 用 AnalyzeUrl 发起真实 HTTP 请求（支持书源 header/cookie），返回状态码与正文。 */
    private suspend fun readingAjax(args: JsonObject): String {
        val url = args.string("url")?.trim().orEmpty()
        if (url.isBlank()) return """{"error":"url is required"}"""
        val method = args.string("method")?.trim()?.uppercase() ?: "GET"
        val body = args.string("body")
        val maxChars = args.int("maxChars", 8000).coerceIn(200, 50000)
        val headerMap = args.get("headers")?.takeIf { it.isJsonObject }?.asJsonObject
            ?.entrySet()?.associate { it.key to it.value.asString }
        return runCatching {
            val au = AnalyzeUrl(
                mUrl = url,
                headerMapF = headerMap,
                hasLoginHeader = args.bool("useSourceHeaders", false),
            )
            val resp = au.getResponseAwait()
            val text = resp.body?.string().orEmpty()
            GSON.toJson(mapOf(
                "ok" to true,
                "status" to resp.code,
                "url" to resp.request.url.toString(),
                "chars" to text.length,
                "body" to if (text.length > maxChars) text.take(maxChars) else text
            ))
        }.getOrElse {
            GSON.toJson(mapOf("ok" to false, "error" to ("Request failed: " + (it.message ?: it.toString()))))
        }
    }

    /** 用后台 WebView 渲染 JS 页面后取 HTML，适合需要 JS 才能看到内容的站点。 */
    private suspend fun readingWebview(args: JsonObject): String {
        val url = args.string("url")?.trim().orEmpty()
        if (url.isBlank()) return """{"error":"url is required"}"""
        val javaScript = args.string("javaScript")?.trim()?.takeIf { it.isNotBlank() }
        val maxChars = args.int("maxChars", 12000).coerceIn(200, 50000)
        return runCatching {
            val wv = BackstageWebView(
                url = url,
                javaScript = javaScript,
                delayTime = args.int("delayMs", 800).coerceIn(0, 10000).toLong(),
                timeout = args.int("timeoutMs", 30000).coerceIn(5000, 120000).toLong(),
            )
            val resp = wv.getStrResponse()
            val text = resp.body.orEmpty()
            GSON.toJson(mapOf(
                "ok" to true,
                "url" to url,
                "chars" to text.length,
                "html" to if (text.length > maxChars) text.take(maxChars) else text
            ))
        }.getOrElse {
            GSON.toJson(mapOf("ok" to false, "error" to ("WebView failed: " + (it.message ?: it.toString()))))
        }
    }

    // ---------------- 生图工具 ----------------

    private suspend fun generateImage(args: JsonObject): String {
        val prompt = args.string("prompt")?.trim().orEmpty()
        if (prompt.isBlank()) return """{"error":"prompt is required: describe the image to generate."}"""
        // 选模型优先级：显式 modelId（模型可能编造，取不到则回退）> 全局默认生图模型 > 第一个生图模型。
        val modelId = args.string("modelId")?.trim()?.takeIf { it.isNotBlank() }
        val fromExplicit = modelId?.let { aiProfileGateway.getModelConfig(it) }
        val defaultId = AiImageModelSettings.defaultImageModelId()
        val fromDefault = defaultId?.let { aiProfileGateway.getModelConfig(it) }
        // 兜底：找第一个启用的生图模型（协议是生图协议即可，能力检查已由 toConfig 补齐）。
        val imageProtocols = setOf(
            "openai_images", "gemini_images", "gemini_images_legacy",
            "seedream_images", "dashscope_images", "xai_images", "siliconflow_images"
        )
        val fromFirst = aiProfileGateway.observeModels().first()
            .firstOrNull { m ->
                m.enabled && (
                    m.capabilities.contains(AiCapability.IMAGE_GENERATION, ignoreCase = true) ||
                        runCatching { aiProfileGateway.getProvider(m.providerId)?.protocol }
                            .getOrNull() in imageProtocols
                    )
            }?.let { aiProfileGateway.getModelConfig(it.id) }
        val modelConfig = fromExplicit ?: fromDefault ?: fromFirst
            ?: return """{"error":"No image-generation model configured. Set one up in AI settings (default image model) or pass modelId."}"""

        val result = runCatching {
            aiImageGateway.generate(AiImageRequest(model = modelConfig, prompt = prompt))
        }.getOrElse {
            return GSON.toJson(mapOf("ok" to false, "error" to ("Image generation failed: " + (it.message ?: it.toString()))))
        }
        // 保存到工作区 images 目录
        val dir = java.io.File(io.legado.app.ui.ai.chat.AiWorkspaceFiles.exportDir, "images").apply { mkdirs() }
        val ts = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.getDefault()).format(java.util.Date())
        val file = java.io.File(dir, "img_${ts}_${kotlin.uuid.Uuid.random().toString().take(8)}.png")
        runCatching { file.writeBytes(result.bytes) }
            .getOrElse { return GSON.toJson(mapOf("ok" to false, "error" to ("Failed to save image: " + it.message))) }
        return GSON.toJson(mapOf(
            "ok" to true,
            "imagePath" to file.absolutePath,
            "model" to modelConfig.displayName,
            "prompt" to prompt,
            "bytes" to result.bytes.size
        ))
    }

    // ---------------- 世界书工具 ----------------

    private fun listWorldBooks(args: JsonObject): String {
        val books = AiWorldBookManager.all()
        return GSON.toJson(mapOf(
            "ok" to true,
            "count" to books.size,
            "books" to books.map { b ->
                mapOf(
                    "id" to b.id, "name" to b.name, "description" to b.description,
                    "enabled" to b.enabled, "scope" to b.scope, "bookKey" to b.bookKey,
                    "entries" to b.entries.map { e ->
                        mapOf("id" to e.id, "title" to e.title, "content" to e.content,
                            "keywords" to e.keywords, "constant" to e.constant, "enabled" to e.enabled)
                    }
                )
            }
        ))
    }

    private fun upsertWorldBook(args: JsonObject): String {
        val name = args.string("name")?.trim().orEmpty()
        if (name.isBlank()) return """{"error":"name is required"}"""
        val id = args.string("id")?.trim()?.takeIf { it.isNotBlank() } ?: Uuid.random().toString()
        val existing = AiWorldBookManager.get(id)
        val book = AiWorldBook(
            id = id,
            name = name,
            description = args.string("description")?.trim().orEmpty(),
            enabled = args.bool("enabled", true),
            scope = args.string("scope")?.trim()?.takeIf { it in setOf("global", "book") } ?: "global",
            bookKey = args.string("bookKey")?.trim().orEmpty(),
            maxEntries = args.int("maxEntries", 12).coerceIn(1, 40),
            entries = existing?.entries ?: mutableListOf()
        )
        AiWorldBookManager.upsert(book)
        return GSON.toJson(mapOf("ok" to true, "id" to id, "name" to name))
    }

    private fun deleteWorldBook(args: JsonObject): String {
        val id = args.string("id")?.trim().orEmpty()
        if (id.isBlank()) return """{"error":"id is required"}"""
        val ok = AiWorldBookManager.delete(id)
        return GSON.toJson(mapOf("ok" to ok, "id" to id))
    }

    private fun upsertWorldBookEntry(args: JsonObject): String {
        val bookId = args.string("bookId")?.trim().orEmpty()
        if (bookId.isBlank()) return """{"error":"bookId is required"}"""
        val book = AiWorldBookManager.get(bookId)
            ?: return """{"error":"World book not found. Call list_world_books first."}"""
        val content = args.string("content")?.trim().orEmpty()
        if (content.isBlank()) return """{"error":"content is required"}"""
        val entryId = args.string("id")?.trim()?.takeIf { it.isNotBlank() } ?: Uuid.random().toString()
        val keywords = args.get("keywords")?.takeIf { it.isJsonArray }?.asJsonArray
            ?.map { it.asString.trim() }?.filter { it.isNotBlank() }?.toMutableList()
            ?: args.string("keywords")?.split(",", "，")?.map { it.trim() }
                ?.filter { it.isNotBlank() }?.toMutableList() ?: mutableListOf()
        val entry = AiWorldBookEntry(
            id = entryId,
            title = args.string("title")?.trim().orEmpty(),
            content = content,
            keywords = keywords,
            enabled = args.bool("enabled", true),
            constant = args.bool("constant", false),
            priority = args.int("priority", 0),
            order = args.int("order", book.entries.size)
        )
        val idx = book.entries.indexOfFirst { it.id == entryId }
        if (idx >= 0) book.entries[idx] = entry else book.entries.add(entry)
        AiWorldBookManager.upsert(book)
        return GSON.toJson(mapOf("ok" to true, "bookId" to bookId, "entryId" to entryId))
    }

    private fun deleteWorldBookEntry(args: JsonObject): String {
        val bookId = args.string("bookId")?.trim().orEmpty()
        val entryId = args.string("entryId")?.trim().orEmpty()
        if (bookId.isBlank() || entryId.isBlank()) return """{"error":"bookId and entryId are required"}"""
        val book = AiWorldBookManager.get(bookId)
            ?: return """{"error":"World book not found."}"""
        val removed = book.entries.removeAll { it.id == entryId }
        if (removed) AiWorldBookManager.upsert(book)
        return GSON.toJson(mapOf("ok" to removed, "bookId" to bookId, "entryId" to entryId))
    }

    /**
     * 联网关键词搜索（无需第三方 API key）：抓取 Bing 搜索结果页并解析出标题/链接/摘要。
     * 失败时返回结构化错误，不影响其它工具。返回前按 maxResults 截断。
     */
    private suspend fun webSearch(args: JsonObject): String = withContext(Dispatchers.IO) {
        val query = args.string("query").orEmpty().trim()
        if (query.isBlank()) return@withContext toolError("query is required: the keyword to search on the web.")
        val limit = args.int("limit", 8).coerceIn(1, 10)
        val encoded = java.net.URLEncoder.encode(query, "UTF-8")
        val url = "https://www.bing.com/search?q=$encoded&setlang=zh-cn"
        val request = okhttp3.Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0 Safari/537.36")
            .build()
        val html = runCatching {
            io.legado.app.help.http.okHttpClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext toolError("Search request failed with HTTP ${resp.code}")
                resp.body?.string().orEmpty()
            }
        }.getOrElse {
            return@withContext toolError("Search request failed: ${it.message ?: it.toString()}")
        }
        if (html.isBlank()) return@withContext toolError("Search returned empty page.")
        val doc = runCatching { org.jsoup.Jsoup.parse(html) }.getOrNull()
            ?: return@withContext toolError("Failed to parse search results.")
        val results = mutableListOf<Map<String, Any?>>()
        for (li in doc.select("li.b_algo")) {
            if (results.size >= limit) break
            val a = li.selectFirst("h2 a") ?: continue
            val title = a.text().trim()
            val href = a.attr("abs:href").ifBlank { a.attr("href") }
            if (title.isBlank() || href.isBlank()) continue
            val snippet = li.selectFirst(".b_caption p, .b_snippet, p")?.text()?.trim().orEmpty()
            results += mapOf(
                "title" to title,
                "url" to href,
                "snippet" to snippet.take(600)
            )
        }
        GSON.toJson(
            mapOf(
                "ok" to results.isNotEmpty(),
                "query" to query,
                "engine" to "bing",
                "returned" to results.size,
                "results" to results
            )
        )
    }

    /** 用某个书源真跑一次搜索，返回结构化结果——这是验证 searchUrl / ruleSearch 最快的手段。 */
    private suspend fun searchWithBookSource(args: JsonObject): String {
        val source = resolveBookSource(args)
            ?: return toolError("Book source not found. Call list_book_sources first.")
        val key = args.string("key").orEmpty().trim()
        if (key.isBlank()) return toolError("key is required: the keyword to search with this source.")
        if (source.searchUrl.isNullOrBlank()) return toolError("This book source has no searchUrl.")
        val page = args.int("page", 1).coerceIn(1, 20)
        val limit = args.int("limit", 10).coerceIn(1, 30)
        val books = runCatching { WebBook.searchBookAwait(source, key, page) }.getOrElse {
            return toolError("Search failed: ${it.message ?: it.toString()}")
        }
        return GSON.toJson(
            mapOf(
                "ok" to true,
                "source" to source.bookSourceName,
                "key" to key,
                "returned" to books.size,
                "books" to books.take(limit).map { it.toSearchMap() }
            )
        )
    }

    /**
     * 跑完整调试流程并回收日志，定位"规则哪一步断了"。
     *
     * 注意 [Debug] 是全局单例，会抢占当前调试会话——如果用户此刻正在界面里调同一个源，
     * 那边的日志会被清掉。这是既有实现的限制，工具侧只做尽快结束（默认 45s 超时）。
     */
    private suspend fun debugBookSource(args: JsonObject): String {
        val source = resolveBookSource(args)
            ?: return toolError("Book source not found. Call list_book_sources first.")
        val target = args.string("target").orEmpty().trim().ifBlank { "search" }
        val key = args.string("key").orEmpty().trim()
        val debugKey = when (target) {
            "explore" -> {
                val url = key.ifBlank {
                    runCatching {
                        source.exploreKinds()
                            .firstOrNull { !it.url.isNullOrBlank() && !it.title.startsWith("ERROR") }
                            ?.url.orEmpty()
                    }.getOrElse { "" }
                }
                if (url.isBlank()) {
                    return toolError("This source has no exploreUrl; pass key as the explore page URL.")
                }
                "发现::$url"
            }
            "info" -> {
                if (key.isBlank()) return toolError("key must be the book detail URL when target=info.")
                key
            }
            "toc" -> "++${key.removePrefix("++")}"
            "content" -> "--${key.removePrefix("--")}"
            else -> {
                if (key.isBlank()) return toolError("key is required: the keyword to search.")
                key
            }
        }
        val timeoutMs = args.int("timeoutSeconds", 45).coerceIn(5, 120) * 1000L
        val logs = mutableListOf<String>()
        var failed = false
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val session = Debug.startDebug(scope, source, debugKey)
        val timedOut = withTimeoutOrNull(timeoutMs) {
            session.events.collect { event ->
                logs += event.message.take(1200)
                if (event.kind == Debug.EventKind.Error) failed = true
            }
        } == null
        runCatching { session.cancel() }
        scope.cancel()
        return GSON.toJson(
            mapOf(
                "ok" to (!failed && logs.isNotEmpty()),
                "source" to source.bookSourceName,
                "target" to target,
                "key" to debugKey,
                "timedOut" to timedOut,
                "log" to logs
            )
        )
    }

    /** 订阅源索引。单条规则动辄几十 KB，全量返回会挤占正文预算，默认只给 url/名称/分组/开关/规则存在性。 */
    private suspend fun listRssSources(args: JsonObject): String {
        val query = args.string("query").orEmpty().trim()
        val group = args.string("group").orEmpty().trim()
        val enabledOnly = args.bool("enabledOnly", false)
        val limit = args.int("limit", 20).coerceIn(1, 100)
        val all = rssSourceDao.all
        val matched = all.asSequence()
            .filter { !enabledOnly || it.enabled }
            .filter { group.isBlank() || it.sourceGroup.orEmpty().contains(group, ignoreCase = true) }
            .filter {
                query.isBlank() ||
                        it.sourceName.contains(query, ignoreCase = true) ||
                        it.sourceUrl.contains(query, ignoreCase = true) ||
                        it.sourceGroup.orEmpty().contains(query, ignoreCase = true)
            }
            .take(limit)
            .map { it.toIndexMap() }
            .toList()
        return GSON.toJson(
            mapOf(
                "total" to all.size,
                "returned" to matched.size,
                "sources" to matched
            )
        )
    }

    /** 读单个订阅源。raw=false 只看索引，raw=true 给完整可导入 JSON。 */
    private suspend fun getRssSource(args: JsonObject): String {
        val source = resolveRssSource(args)
            ?: return toolError("RSS source not found. Call list_rss_sources first.")
        val json = if (args.bool("raw", true)) {
            GSON.toJson(source)
        } else {
            GSON.toJson(source.toIndexMap())
        }
        val maxChars = args.int("maxChars", 16000).coerceIn(500, 60000)
        val truncated = json.length > maxChars
        return GSON.toJson(
            mapOf(
                "ok" to true,
                "truncated" to truncated,
                "sourceJson" to if (truncated) json.take(maxChars) else json
            )
        )
    }

    /** 新建订阅源。sourceUrl 已存在时拒绝，交给 [updateRssSource]，避免无意覆盖用户已有源。 */
    private suspend fun createRssSource(args: JsonObject): String {
        val text = args.string("sourceJson").orEmpty().trim()
        if (text.isBlank()) return toolError("sourceJson is required: pass one RSS source JSON object.")
        val source = runCatching { GSON.fromJson(text, RssSource::class.java) }.getOrNull()
            ?: return toolError("sourceJson is not a valid RSS source JSON object.")
        if (source.sourceUrl.isBlank()) return toolError("sourceUrl is required.")
        if (source.sourceName.isBlank()) return toolError("sourceName is required.")
        if (rssSourceDao.has(source.sourceUrl)) {
            return toolError("An RSS source with this URL already exists. Use update_rss_source instead.")
        }
        return runCatching { rssSourceDao.insert(source) }.fold(
            onSuccess = {
                GSON.toJson(
                    mapOf(
                        "ok" to true,
                        "url" to source.sourceUrl,
                        "name" to source.sourceName,
                        "group" to source.sourceGroup,
                        "hint" to "Saved. The source is enabled by default and will appear in the RSS tab."
                    )
                )
            },
            onFailure = { toolError("Insert failed: ${it.message ?: it.toString()}") }
        )
    }

    /** 局部改订阅源：只覆盖 patchJson 出现的字段，嵌套对象按 key 深合并。 */
    private suspend fun updateRssSource(args: JsonObject): String {
        val source = resolveRssSource(args)
            ?: return toolError("RSS source not found. Call list_rss_sources first.")
        val patchText = args.string("patchJson").orEmpty().trim()
        if (patchText.isBlank()) return toolError("patchJson is required: pass a JSON object with the fields to change.")
        val patch = runCatching { GSON.fromJson(patchText, JsonObject::class.java) }.getOrNull()
            ?: return toolError("patchJson is not a valid JSON object.")
        val current = GSON.toJsonTree(source).asJsonObject
        current.deepMerge(patch)
        val merged = runCatching { GSON.fromJson(current, RssSource::class.java) }.getOrNull()
            ?: return toolError("Merged result is not a valid RSS source.")
        if (merged.sourceUrl != source.sourceUrl) {
            return toolError("sourceUrl cannot be changed.")
        }
        return runCatching { rssSourceDao.update(merged) }.fold(
            onSuccess = {
                GSON.toJson(
                    mapOf(
                        "ok" to true,
                        "url" to merged.sourceUrl,
                        "name" to merged.sourceName,
                        "patched" to patch.keySet().toList()
                    )
                )
            },
            onFailure = { toolError("Update failed: ${it.message ?: it.toString()}") }
        )
    }

    private fun resolveRssSource(args: JsonObject): RssSource? {
        val url = args.string("sourceUrl").orEmpty().trim()
        if (url.isNotBlank()) return rssSourceDao.getByKey(url)
        val name = args.string("sourceName").orEmpty().trim()
        if (name.isBlank()) return null
        val all = rssSourceDao.all
        return all.firstOrNull { it.sourceName.equals(name, ignoreCase = true) }
            ?: all.firstOrNull { it.sourceName.contains(name, ignoreCase = true) }
    }

    private fun RssSource.toIndexMap(): Map<String, Any?> = mapOf(
        "url" to sourceUrl,
        "name" to sourceName,
        "group" to sourceGroup,
        "enabled" to enabled,
        "type" to type,
        "singleUrl" to singleUrl,
        "hasArticles" to !ruleArticles.isNullOrBlank(),
        "hasContent" to !ruleContent.isNullOrBlank(),
        "hasSearch" to !searchUrl.isNullOrBlank()
    )

    private suspend fun resolveBookSource(args: JsonObject): BookSource? {
        val url = args.string("sourceUrl").orEmpty().trim()
        if (url.isNotBlank()) return bookSourceRepository.getBookSource(url)
        val name = args.string("sourceName").orEmpty().trim()
        if (name.isBlank()) return null
        val all = bookSourceRepository.getAll()
        return all.firstOrNull { it.bookSourceName.equals(name, ignoreCase = true) }
            ?: all.firstOrNull { it.bookSourceName.contains(name, ignoreCase = true) }
    }

    private fun BookSource.toIndexMap(): Map<String, Any?> = mapOf(
        "url" to bookSourceUrl,
        "name" to bookSourceName,
        "group" to bookSourceGroup,
        "type" to bookSourceType,
        "enabled" to enabled,
        "exploreEnabled" to enabledExplore,
        "hasSearch" to !searchUrl.isNullOrBlank(),
        "hasExplore" to !exploreUrl.isNullOrBlank(),
        "respondTime" to respondTime
    )

    private fun SearchBook.toSearchMap(): Map<String, Any?> = mapOf(
        "name" to name,
        "author" to author,
        "kind" to kind,
        "bookUrl" to bookUrl,
        "intro" to intro?.take(200),
        "latestChapter" to latestChapterTitle,
        "wordCount" to wordCount,
        "source" to originName
    )

    private fun toolError(message: String): String {
        return GSON.toJson(mapOf("ok" to false, "error" to message))
    }

    private fun resolveBook(args: JsonObject): Book? = resolveBookIgnoringPrivacy(args)?.takeIf {
        it.isReadable()
    }

    private fun resolveBookIgnoringPrivacy(args: JsonObject): Book? {
        args.string("bookUrl")?.takeIf { it.isNotBlank() }?.let { url ->
            bookDao.getBook(url)?.let { return it }
        }
        val name = args.string("bookName")?.trim().orEmpty()
        val author = args.string("bookAuthor")?.trim().orEmpty()
        if (name.isNotBlank() && author.isNotBlank()) {
            bookDao.getBook(name, author)?.let { return it }
        }
        if (name.isNotBlank()) {
            return bookDao.findByName(name).firstOrNull()
        }
        return bookDao.lastReadBook
    }

    private fun Book.toIdentityMap(): Map<String, Any?> {
        return mapOf(
            "bookUrl" to bookUrl,
            "name" to name,
            "author" to author
        )
    }

    private fun Book.toSummaryMap(): Map<String, Any?> {
        return toIdentityMap() + mapOf(
            "originName" to originName,
            "currentChapterIndex" to durChapterIndex,
            "currentChapterTitle" to durChapterTitle,
            "totalChapterNum" to totalChapterNum,
            "wordCount" to wordCount,
            "lastReadTime" to durChapterTime
        )
    }

    private suspend fun resolveCharacterForKnowledgeTool(
        book: Book,
        args: JsonObject,
    ): BookCharacterProfile? {
        args.string("characterId")?.trim()?.takeIf { it.isNotBlank() }?.let {
            bookKnowledgeGateway.getCharacterProfile(book.bookUrl, it)
                ?.let { profile -> return profile }
        }
        args.string("characterName")?.trim()?.takeIf { it.isNotBlank() }?.let {
            bookKnowledgeGateway.getCharacterProfile(book.bookUrl, it)
                ?.let { profile -> return profile }
        }
        return null
    }

    private fun BookCharacterProfile.toToolMap(): Map<String, Any?> {
        return mapOf(
            "id" to id,
            "bookUrl" to bookUrl,
            "name" to name,
            "aliasesJson" to aliasesJson,
            "avatarUri" to avatarUri,
            "tagsJson" to tagsJson,
            "role" to role,
            "voiceGender" to voiceGender,
            "voiceAgeBand" to voiceAgeBand,
            "personality" to personality,
            "summary" to summary,
            "status" to status,
            "source" to source,
            "confidence" to confidence,
            "updatedAt" to updatedAt,
        )
    }

    private fun BookCharacterEvent.toToolMap(): Map<String, Any?> {
        return mapOf(
            "id" to id,
            "characterId" to characterId,
            "chapterIndex" to chapterIndex,
            "chapterTitle" to chapterTitle,
            "eventTimeText" to eventTimeText,
            "content" to content,
            "importance" to importance,
            "sourceTextHash" to sourceTextHash,
            "evidenceJson" to evidenceJson,
            "source" to source,
            "confidence" to confidence,
            "updatedAt" to updatedAt,
        )
    }

    private fun BookCharacterRelation.toToolMap(): Map<String, Any?> {
        return mapOf(
            "id" to id,
            "fromCharacterId" to fromCharacterId,
            "toCharacterId" to toCharacterId,
            "relationType" to relationType,
            "summary" to summary,
            "attitude" to attitude,
            "evidenceJson" to evidenceJson,
            "chapterIndex" to chapterIndex,
            "status" to status,
            "source" to source,
            "confidence" to confidence,
            "updatedAt" to updatedAt,
        )
    }

    private fun BookKnowledgeEntry.toToolMap(): Map<String, Any?> {
        return mapOf(
            "id" to id,
            "type" to type,
            "title" to title,
            "keywordsJson" to keywordsJson,
            "content" to content,
            "scopeStartChapter" to scopeStartChapter,
            "scopeEndChapter" to scopeEndChapter,
            "priority" to priority,
            "source" to source,
            "confidence" to confidence,
            "evidenceJson" to evidenceJson,
            "updatedAt" to updatedAt,
        )
    }

    private fun BookOutlineNode.toToolMap(): Map<String, Any?> {
        return mapOf(
            "id" to id,
            "parentId" to parentId,
            "nodeType" to nodeType,
            "title" to title,
            "summary" to summary,
            "startChapterIndex" to startChapterIndex,
            "endChapterIndex" to endChapterIndex,
            "order" to order,
            "source" to source,
            "confidence" to confidence,
            "updatedAt" to updatedAt,
        )
    }

    private fun JsonObject.string(name: String): String? {
        return get(name)?.takeIf { !it.isJsonNull }?.asString
    }

    private fun JsonObject.int(name: String, defaultValue: Int): Int {
        return runCatching { get(name)?.takeIf { !it.isJsonNull }?.asInt }.getOrNull() ?: defaultValue
    }

    private fun JsonObject.float(name: String, defaultValue: Float): Float {
        return runCatching { get(name)?.takeIf { !it.isJsonNull }?.asFloat }.getOrNull()
            ?: defaultValue
    }

    private fun JsonObject.bool(name: String, defaultValue: Boolean): Boolean {
        return runCatching { get(name)?.takeIf { !it.isJsonNull }?.asBoolean }.getOrNull()
            ?: defaultValue
    }

    private fun String.toJsonObject(): JsonObject {
        return runCatching { GSON.fromJson(this, JsonObject::class.java) }.getOrNull() ?: JsonObject()
    }

    companion object {
        const val TOOL_SEARCH_BOOKS = "search_books"
        const val TOOL_GET_BOOK_DETAIL = "get_book_detail"
        const val TOOL_LIST_BOOK_CHAPTERS = "list_book_chapters"
        const val TOOL_GET_CHAPTER_CONTENT = "get_chapter_content"
        const val TOOL_GET_CHAPTER_WINDOW = "get_chapter_window"
        const val TOOL_SEARCH_CHAPTER_CONTENT = "search_chapter_content"
        const val TOOL_SEARCH_BOOKMARKS = "search_bookmarks"
        const val TOOL_GET_READING_STATS = "get_reading_stats"
        const val TOOL_GET_AI_ARTIFACTS = "get_ai_artifacts"
        const val TOOL_SEARCH_BOOK_CHARACTERS = "search_book_characters"
        const val TOOL_GET_CHARACTER_PROFILE = "get_character_profile"
        const val TOOL_SEARCH_BOOK_KNOWLEDGE = "search_book_knowledge"
        const val TOOL_GET_BOOK_OUTLINE = "get_book_outline"
        const val TOOL_SAVE_AI_ARTIFACT = "save_ai_artifact"
        const val TOOL_SAVE_BOOK_CHARACTER_PROFILE = "save_book_character_profile"
        const val TOOL_SAVE_BOOK_CHARACTER_EVENT = "save_book_character_event"
        const val TOOL_SAVE_BOOK_CHARACTER_RELATION = "save_book_character_relation"
        const val TOOL_SAVE_BOOK_KNOWLEDGE_ENTRY = "save_book_knowledge_entry"
        const val TOOL_SAVE_BOOK_OUTLINE_NODE = "save_book_outline_node"
        const val TOOL_SAVE_MEMORY = "save_memory"
        const val TOOL_RECALL_MEMORY = "recall_memory"
        const val TOOL_DELETE_MEMORY = "delete_memory"
        const val TOOL_LOAD_SKILL = "load_skill"
        const val TOOL_LIST_BOOK_SOURCES = "list_book_sources"
        const val TOOL_GET_BOOK_SOURCE = "get_book_source"
        const val TOOL_CREATE_BOOK_SOURCE = "create_book_source"
        const val TOOL_UPDATE_BOOK_SOURCE = "update_book_source"
        const val TOOL_FETCH_WEB_PAGE = "fetch_web_page"
        const val TOOL_WEB_SEARCH = "web_search"
        const val TOOL_SEARCH_WITH_BOOK_SOURCE = "search_with_book_source"
        const val TOOL_DEBUG_BOOK_SOURCE = "debug_book_source"
        // 订阅源（RSS）工具
        const val TOOL_LIST_RSS_SOURCES = "list_rss_sources"
        const val TOOL_GET_RSS_SOURCE = "get_rss_source"
        const val TOOL_CREATE_RSS_SOURCE = "create_rss_source"
        const val TOOL_UPDATE_RSS_SOURCE = "update_rss_source"
        // Workspace 文件工具
        const val TOOL_WS_LIST_FILES = "workspace_list_files"
        const val TOOL_WS_READ_FILE = "workspace_read_file"
        const val TOOL_WS_SEARCH_FILES = "workspace_search_files"
        const val TOOL_WS_WRITE_FILE = "workspace_write_file"
        const val TOOL_WS_REPLACE_TEXT = "workspace_replace_text"
        const val TOOL_WS_REPLACE_REGEX = "workspace_replace_regex"
        const val TOOL_WS_INSERT_TEXT = "workspace_insert_text"
        const val TOOL_WS_DELETE_FILE = "workspace_delete_file"
        const val TOOL_WS_LIST_BACKUPS = "workspace_list_backups"
        const val TOOL_WS_RESTORE_BACKUP = "workspace_restore_backup"
        const val TOOL_WS_READ_LINES = "workspace_read_lines"
        const val TOOL_WS_READ_MATCHES = "workspace_read_matches"
        const val TOOL_WS_SAVE_INPUT_FILE = "workspace_save_input_file"
        const val TOOL_WS_EDIT_FILE = "workspace_edit_file"
        const val TOOL_WS_EDIT_LINES = "workspace_edit_lines"
        const val TOOL_WS_DIFF_FILE = "workspace_diff_file"
        const val TOOL_WS_CREATE_BACKUP = "workspace_create_backup"
        const val TOOL_WS_CREATE_BOOK_SOURCE_FILE = "workspace_create_book_source_file"
        const val TOOL_WS_IMPORT_BOOK_SOURCE = "workspace_import_book_source"
        const val TOOL_WS_APPLY_BOOK_SOURCE = "workspace_apply_book_source"
        const val TOOL_WS_DEBUG_BOOK_SOURCE = "workspace_debug_book_source"
        // 世界书工具
        const val TOOL_WB_LIST = "list_world_books"
        const val TOOL_WB_UPSERT = "upsert_world_book"
        const val TOOL_WB_DELETE = "delete_world_book"
        const val TOOL_WB_UPSERT_ENTRY = "upsert_world_book_entry"
        const val TOOL_WB_DELETE_ENTRY = "delete_world_book_entry"
        const val TOOL_GENERATE_IMAGE = "generate_image"
        // 阅读网络工具
        const val TOOL_READING_AJAX = "reading_ajax"
        const val TOOL_READING_WEBVIEW = "reading_webview"
        // 扩展记忆工具（全文检索）
        const val TOOL_SAVE_EXT_MEMORY = "save_extended_memory"
        const val TOOL_SEARCH_EXT_MEMORY = "search_extended_memory"
        // App 设置读写（安全白名单）
        const val TOOL_APP_SETTINGS_LIST = "app_settings_list"
        const val TOOL_APP_SETTING_GET = "app_setting_get"
        const val TOOL_APP_SETTING_SET = "app_setting_set"

        /** 每个工具归属的分组；分组开关按这个表过滤 tools，未登记的工具视为常开。 */
        private val toolGroups = mapOf(
            TOOL_SEARCH_BOOKS to AiToolGroup.Reading,
            TOOL_GET_BOOK_DETAIL to AiToolGroup.Reading,
            TOOL_LIST_BOOK_CHAPTERS to AiToolGroup.Reading,
            TOOL_GET_CHAPTER_CONTENT to AiToolGroup.Reading,
            TOOL_GET_CHAPTER_WINDOW to AiToolGroup.Reading,
            TOOL_SEARCH_CHAPTER_CONTENT to AiToolGroup.Reading,
            TOOL_SEARCH_BOOKMARKS to AiToolGroup.Reading,
            TOOL_GET_READING_STATS to AiToolGroup.Reading,
            TOOL_GET_AI_ARTIFACTS to AiToolGroup.Knowledge,
            TOOL_SEARCH_BOOK_CHARACTERS to AiToolGroup.Knowledge,
            TOOL_GET_CHARACTER_PROFILE to AiToolGroup.Knowledge,
            TOOL_SEARCH_BOOK_KNOWLEDGE to AiToolGroup.Knowledge,
            TOOL_GET_BOOK_OUTLINE to AiToolGroup.Knowledge,
            TOOL_SAVE_AI_ARTIFACT to AiToolGroup.Writeback,
            TOOL_SAVE_BOOK_CHARACTER_PROFILE to AiToolGroup.Writeback,
            TOOL_SAVE_BOOK_CHARACTER_EVENT to AiToolGroup.Writeback,
            TOOL_SAVE_BOOK_CHARACTER_RELATION to AiToolGroup.Writeback,
            TOOL_SAVE_BOOK_KNOWLEDGE_ENTRY to AiToolGroup.Writeback,
            TOOL_SAVE_BOOK_OUTLINE_NODE to AiToolGroup.Writeback,
            TOOL_SAVE_MEMORY to AiToolGroup.Memory,
            TOOL_RECALL_MEMORY to AiToolGroup.Memory,
            TOOL_DELETE_MEMORY to AiToolGroup.Memory,
            TOOL_LOAD_SKILL to AiToolGroup.Skill,
            TOOL_LIST_BOOK_SOURCES to AiToolGroup.BookSource,
            TOOL_GET_BOOK_SOURCE to AiToolGroup.BookSource,
            TOOL_CREATE_BOOK_SOURCE to AiToolGroup.BookSource,
            TOOL_UPDATE_BOOK_SOURCE to AiToolGroup.BookSource,
            TOOL_FETCH_WEB_PAGE to AiToolGroup.BookSource,
            TOOL_WEB_SEARCH to AiToolGroup.BookSource,
            TOOL_SEARCH_WITH_BOOK_SOURCE to AiToolGroup.BookSource,
            TOOL_DEBUG_BOOK_SOURCE to AiToolGroup.BookSource,
            TOOL_LIST_RSS_SOURCES to AiToolGroup.BookSource,
            TOOL_GET_RSS_SOURCE to AiToolGroup.BookSource,
            TOOL_CREATE_RSS_SOURCE to AiToolGroup.BookSource,
            TOOL_UPDATE_RSS_SOURCE to AiToolGroup.BookSource,
            TOOL_WS_LIST_FILES to AiToolGroup.Workspace,
            TOOL_WS_READ_FILE to AiToolGroup.Workspace,
            TOOL_WS_SEARCH_FILES to AiToolGroup.Workspace,
            TOOL_WS_WRITE_FILE to AiToolGroup.Workspace,
            TOOL_WS_REPLACE_TEXT to AiToolGroup.Workspace,
            TOOL_WS_REPLACE_REGEX to AiToolGroup.Workspace,
            TOOL_WS_INSERT_TEXT to AiToolGroup.Workspace,
            TOOL_WS_DELETE_FILE to AiToolGroup.Workspace,
            TOOL_WS_LIST_BACKUPS to AiToolGroup.Workspace,
            TOOL_WS_RESTORE_BACKUP to AiToolGroup.Workspace,
            TOOL_WS_READ_LINES to AiToolGroup.Workspace,
            TOOL_WS_READ_MATCHES to AiToolGroup.Workspace,
            TOOL_WS_SAVE_INPUT_FILE to AiToolGroup.Workspace,
            TOOL_WS_EDIT_FILE to AiToolGroup.Workspace,
            TOOL_WS_EDIT_LINES to AiToolGroup.Workspace,
            TOOL_WS_DIFF_FILE to AiToolGroup.Workspace,
            TOOL_WS_CREATE_BACKUP to AiToolGroup.Workspace,
            TOOL_WS_CREATE_BOOK_SOURCE_FILE to AiToolGroup.Workspace,
            TOOL_WS_IMPORT_BOOK_SOURCE to AiToolGroup.Workspace,
            TOOL_WS_APPLY_BOOK_SOURCE to AiToolGroup.Workspace,
            TOOL_WS_DEBUG_BOOK_SOURCE to AiToolGroup.Workspace,
            TOOL_WB_LIST to AiToolGroup.Knowledge,
            TOOL_WB_UPSERT to AiToolGroup.Writeback,
            TOOL_WB_DELETE to AiToolGroup.Writeback,
            TOOL_WB_UPSERT_ENTRY to AiToolGroup.Writeback,
            TOOL_WB_DELETE_ENTRY to AiToolGroup.Writeback,
            TOOL_GENERATE_IMAGE to AiToolGroup.Writeback,
            TOOL_READING_AJAX to AiToolGroup.BookSource,
            TOOL_READING_WEBVIEW to AiToolGroup.BookSource,
            TOOL_SAVE_EXT_MEMORY to AiToolGroup.Memory,
            TOOL_SEARCH_EXT_MEMORY to AiToolGroup.Memory,
            TOOL_APP_SETTINGS_LIST to AiToolGroup.Settings,
            TOOL_APP_SETTING_GET to AiToolGroup.Settings,
            TOOL_APP_SETTING_SET to AiToolGroup.Settings,
        )

        private fun toolGroupOf(toolName: String): AiToolGroup? = toolGroups[toolName]

        private val confirmationRequiredTools = setOf(
            TOOL_SAVE_AI_ARTIFACT,
            TOOL_SAVE_BOOK_CHARACTER_PROFILE,
            TOOL_SAVE_BOOK_CHARACTER_EVENT,
            TOOL_SAVE_BOOK_CHARACTER_RELATION,
            TOOL_SAVE_BOOK_KNOWLEDGE_ENTRY,
            TOOL_SAVE_BOOK_OUTLINE_NODE,
            TOOL_SAVE_MEMORY,
            TOOL_DELETE_MEMORY,
            TOOL_CREATE_BOOK_SOURCE,
            TOOL_UPDATE_BOOK_SOURCE,
            TOOL_CREATE_RSS_SOURCE,
            TOOL_UPDATE_RSS_SOURCE,
            TOOL_WS_WRITE_FILE,
            TOOL_WS_REPLACE_TEXT,
            TOOL_WS_REPLACE_REGEX,
            TOOL_WS_INSERT_TEXT,
            TOOL_WS_DELETE_FILE,
            TOOL_WS_RESTORE_BACKUP,
            TOOL_WS_SAVE_INPUT_FILE,
            TOOL_WS_EDIT_FILE,
            TOOL_WS_EDIT_LINES,
            TOOL_WS_CREATE_BACKUP,
            TOOL_WS_CREATE_BOOK_SOURCE_FILE,
            TOOL_WS_APPLY_BOOK_SOURCE,
            TOOL_WB_UPSERT,
            TOOL_WB_DELETE,
            TOOL_WB_UPSERT_ENTRY,
            TOOL_WB_DELETE_ENTRY,
            // v49: generate_image 不再需要确认，划词/对话生图可直接执行（工具分组开关仍生效）。
            TOOL_SAVE_EXT_MEMORY,
        )

        private val tools = listOf(
            AiToolDefinition(
                name = TOOL_LOAD_SKILL,
                description = "Load a user-installed AI Skill. Call without a name first to list enabled skills (name + short description), then call again with the exact name to load its full SKILL.md body and follow the instructions inside. Only enabled skills are returned.",
                inputSchema = objectSchema(
                    "name" to stringSchema("Exact skill name. Leave empty to list all enabled skills.")
                )
            ),
            AiToolDefinition(
                name = TOOL_SEARCH_BOOKS,
                description = "Search the local bookshelf by book title, author, or source name.",
                inputSchema = objectSchema(
                    "query" to stringSchema("Search keyword. Leave empty to list recently read books."),
                    "limit" to intSchema("Maximum number of books to return.")
                )
            ),
            AiToolDefinition(
                name = TOOL_GET_BOOK_DETAIL,
                description = "Get metadata and reading progress for one book. If no identifier is given, use the last read book.",
                inputSchema = objectSchema(
                    "bookUrl" to stringSchema("Exact book URL/id from search_books."),
                    "bookName" to stringSchema("Book title."),
                    "bookAuthor" to stringSchema("Book author.")
                )
            ),
            AiToolDefinition(
                name = TOOL_LIST_BOOK_CHAPTERS,
                description = "List chapter metadata for a local bookshelf book.",
                inputSchema = objectSchema(
                    "bookUrl" to stringSchema("Exact book URL/id from search_books."),
                    "bookName" to stringSchema("Book title, used when bookUrl is unavailable."),
                    "bookAuthor" to stringSchema("Book author."),
                    "query" to stringSchema("Optional chapter title keyword."),
                    "start" to intSchema("Zero-based offset for returned chapters."),
                    "limit" to intSchema("Maximum number of chapters to return.")
                )
            ),
            AiToolDefinition(
                name = TOOL_GET_CHAPTER_CONTENT,
                description = "Read cached text content for a chapter. This never downloads network content.",
                inputSchema = objectSchema(
                    "bookUrl" to stringSchema("Exact book URL/id from search_books."),
                    "bookName" to stringSchema("Book title, used when bookUrl is unavailable."),
                    "bookAuthor" to stringSchema("Book author."),
                    "chapterIndex" to intSchema("Zero-based chapter index. Defaults to current reading chapter."),
                    "maxChars" to intSchema("Maximum characters to return, capped by the app.")
                )
            ),
            AiToolDefinition(
                name = TOOL_GET_CHAPTER_WINDOW,
                description = "Read cached text for a chapter and its neighboring chapters in one call. Useful for continuity checks before rewriting or summarizing. This never downloads network content.",
                inputSchema = objectSchema(
                    "bookUrl" to stringSchema("Exact book URL/id from search_books."),
                    "bookName" to stringSchema("Book title, used when bookUrl is unavailable."),
                    "bookAuthor" to stringSchema("Book author."),
                    "chapterIndex" to intSchema("Zero-based center chapter index. Defaults to current reading chapter."),
                    "before" to intSchema("How many previous chapters to include, capped by the app."),
                    "after" to intSchema("How many following chapters to include, capped by the app."),
                    "maxCharsPerChapter" to intSchema("Maximum characters to return per chapter, capped by the app.")
                )
            ),
            AiToolDefinition(
                name = TOOL_SEARCH_CHAPTER_CONTENT,
                description = "Search cached chapter text in a local bookshelf book by character name, plot keyword, place, or phrase. This never downloads network content.",
                inputSchema = objectSchema(
                    "bookUrl" to stringSchema("Exact book URL/id from search_books."),
                    "bookName" to stringSchema("Book title, used when bookUrl is unavailable."),
                    "bookAuthor" to stringSchema("Book author."),
                    "query" to stringSchema("Character name, plot keyword, place, or phrase to search in cached chapter text."),
                    "aroundChapterIndex" to intSchema("Prefer matches closest to this zero-based chapter index. Defaults to current reading chapter."),
                    "limit" to intSchema("Maximum number of matching chapters to return."),
                    "maxChars" to intSchema("Maximum excerpt characters per match, capped by the app.")
                )
            ),
            AiToolDefinition(
                name = TOOL_SEARCH_BOOKMARKS,
                description = "Search local bookmarks and notes across the bookshelf or within one book.",
                inputSchema = objectSchema(
                    "query" to stringSchema("Keyword for bookmark text, note, book, or chapter."),
                    "bookName" to stringSchema("Optional book title filter."),
                    "bookAuthor" to stringSchema("Optional book author filter."),
                    "limit" to intSchema("Maximum number of bookmarks to return.")
                )
            ),
            AiToolDefinition(
                name = TOOL_GET_READING_STATS,
                description = "Get local reading statistics, recent read books, and daily read records.",
                inputSchema = objectSchema(
                    "query" to stringSchema("Optional book title or author filter."),
                    "date" to stringSchema("Optional date filter for daily records, format YYYY-MM-DD."),
                    "limit" to intSchema("Maximum number of records to return.")
                )
            ),
            AiToolDefinition(
                name = TOOL_GET_AI_ARTIFACTS,
                description = "Read existing AI artifacts such as chapter summaries for a book or chapter.",
                inputSchema = objectSchema(
                    "bookUrl" to stringSchema("Exact book URL/id from search_books."),
                    "bookName" to stringSchema("Book title, used when bookUrl is unavailable."),
                    "bookAuthor" to stringSchema("Book author."),
                    "chapterIndex" to intSchema("Optional zero-based chapter index."),
                    "taskType" to stringSchema("Optional artifact task type, such as summarize_chapter."),
                    "limit" to intSchema("Maximum number of artifacts to return.")
                )
            ),
            AiToolDefinition(
                name = TOOL_SEARCH_BOOK_CHARACTERS,
                description = "Search saved character profiles for a local book. Use this to find character names, aliases, personality, and profile ids.",
                inputSchema = objectSchema(
                    "bookUrl" to stringSchema("Exact book URL/id from search_books."),
                    "bookName" to stringSchema("Book title, used when bookUrl is unavailable."),
                    "bookAuthor" to stringSchema("Book author."),
                    "query" to stringSchema("Character name, alias, or profile keyword. Leave empty to list recently updated profiles."),
                    "limit" to intSchema("Maximum number of character profiles to return.")
                )
            ),
            AiToolDefinition(
                name = TOOL_GET_CHARACTER_PROFILE,
                description = "Get one saved character profile with events and relationship notes. Events can be limited to chapters up to a specified index to avoid future spoilers.",
                inputSchema = objectSchema(
                    "bookUrl" to stringSchema("Exact book URL/id from search_books."),
                    "bookName" to stringSchema("Book title, used when bookUrl is unavailable."),
                    "bookAuthor" to stringSchema("Book author."),
                    "characterId" to stringSchema("Character profile id."),
                    "characterName" to stringSchema("Character name or alias when id is unavailable."),
                    "maxChapterIndex" to intSchema("Only include events at or before this zero-based chapter index."),
                    "chapterIndex" to intSchema("Alias for maxChapterIndex."),
                    "limit" to intSchema("Maximum number of events and relations to return.")
                )
            ),
            AiToolDefinition(
                name = TOOL_SEARCH_BOOK_KNOWLEDGE,
                description = "Search saved world-book knowledge entries such as world rules, locations, factions, objects, terminology, timeline, style, or theme.",
                inputSchema = objectSchema(
                    "bookUrl" to stringSchema("Exact book URL/id from search_books."),
                    "bookName" to stringSchema("Book title, used when bookUrl is unavailable."),
                    "bookAuthor" to stringSchema("Book author."),
                    "query" to stringSchema("Keyword for title, keywords, or content. Leave empty to list high-priority entries."),
                    "type" to stringSchema("Optional entry type, e.g. world_rule, location, faction, object, terminology, timeline, style, theme."),
                    "chapterIndex" to intSchema("Only include entries whose chapter scope contains this zero-based chapter index."),
                    "limit" to intSchema("Maximum number of entries to return.")
                )
            ),
            AiToolDefinition(
                name = TOOL_GET_BOOK_OUTLINE,
                description = "Read saved outline nodes for a book, volume, arc, chapter, or scene. Can be scoped to the current chapter.",
                inputSchema = objectSchema(
                    "bookUrl" to stringSchema("Exact book URL/id from search_books."),
                    "bookName" to stringSchema("Book title, used when bookUrl is unavailable."),
                    "bookAuthor" to stringSchema("Book author."),
                    "chapterIndex" to intSchema("Optional zero-based chapter index; returns outline nodes covering this chapter."),
                    "nodeType" to stringSchema("Optional node type, e.g. book, volume, arc, chapter, scene."),
                    "limit" to intSchema("Maximum number of outline nodes to return.")
                )
            ),
            AiToolDefinition(
                name = TOOL_SAVE_AI_ARTIFACT,
                description = "Save a user-approved AI note or summary into local AI artifacts. Use only when the user explicitly asks to save content.",
                inputSchema = objectSchema(
                    "bookUrl" to stringSchema("Exact book URL/id from search_books."),
                    "bookName" to stringSchema("Book title, used when bookUrl is unavailable."),
                    "bookAuthor" to stringSchema("Book author."),
                    "chapterIndex" to intSchema("Optional zero-based chapter index."),
                    "taskType" to stringSchema("Artifact task type, such as ai_note or summarize_chapter."),
                    "output" to stringSchema("The note or summary content to save.")
                )
            ),
            AiToolDefinition(
                name = TOOL_SAVE_BOOK_CHARACTER_PROFILE,
                description = "Save or update a user-approved character profile for a local book. Requires user confirmation.",
                inputSchema = objectSchema(
                    "bookUrl" to stringSchema("Exact book URL/id from search_books."),
                    "bookName" to stringSchema("Book title, used when bookUrl is unavailable."),
                    "bookAuthor" to stringSchema("Book author."),
                    "id" to stringSchema("Optional existing character id."),
                    "name" to stringSchema("Character name."),
                    "aliasesJson" to stringSchema("JSON string representing an array of aliases, e.g. \"[\\\"别名1\\\",\\\"别名2\\\"]\". Must be a string, not an array."),
                    "avatarUri" to stringSchema("Optional avatar uri or local path."),
                    "tagsJson" to stringSchema("JSON string representing an array of simple tags, e.g. \"[\\\"修仙者\\\",\\\"白衣\\\",\\\"年轻\\\"]\". Must be a string, not an array."),
                    "role" to stringSchema("Character role: one of \"male_lead\", \"female_lead\", \"male_supporting\", \"female_supporting\", or empty."),
                    "personality" to stringSchema("Personality description."),
                    "summary" to stringSchema("Concise character summary."),
                    "confidence" to floatSchema("Confidence from 0 to 1.")
                )
            ),
            AiToolDefinition(
                name = TOOL_SAVE_BOOK_CHARACTER_EVENT,
                description = "Save a user-approved character event or timeline item for a local book. Requires user confirmation.",
                inputSchema = objectSchema(
                    "bookUrl" to stringSchema("Exact book URL/id from search_books."),
                    "bookName" to stringSchema("Book title, used when bookUrl is unavailable."),
                    "bookAuthor" to stringSchema("Book author."),
                    "characterId" to stringSchema("Character profile id."),
                    "characterName" to stringSchema("Character name when id is unavailable."),
                    "chapterIndex" to intSchema("Zero-based chapter index where the event appears."),
                    "chapterTitle" to stringSchema("Chapter title."),
                    "eventTimeText" to stringSchema("In-story time label if known."),
                    "content" to stringSchema("Event content."),
                    "importance" to intSchema("Importance score."),
                    "sourceTextHash" to stringSchema("Optional hash of source excerpt."),
                    "evidenceJson" to stringSchema("JSON array of evidence excerpts or references."),
                    "confidence" to floatSchema("Confidence from 0 to 1.")
                )
            ),
            AiToolDefinition(
                name = TOOL_SAVE_BOOK_CHARACTER_RELATION,
                description = "Save a user-approved directed relation between two character profiles. Requires user confirmation.",
                inputSchema = objectSchema(
                    "bookUrl" to stringSchema("Exact book URL/id from search_books."),
                    "bookName" to stringSchema("Book title, used when bookUrl is unavailable."),
                    "bookAuthor" to stringSchema("Book author."),
                    "fromCharacterId" to stringSchema("Source character id."),
                    "fromCharacterName" to stringSchema("Source character name when id is unavailable."),
                    "toCharacterId" to stringSchema("Target character id."),
                    "toCharacterName" to stringSchema("Target character name when id is unavailable."),
                    "relationType" to stringSchema("Relation type. Use a concise Chinese label describing the relationship, e.g. 恋人, 夫妻, 师徒, 同门, 兄弟, 姐妹, 主仆, 盟友, 敌对, 上下级, 知己, 情敌, 仇人, 亲属, 朋友."),
                    "summary" to stringSchema("Relation summary."),
                    "attitude" to stringSchema("Source character's attitude toward target, e.g. 信任, 敌视, 尊敬, 嫉妒, 爱慕, 怀戒备, 利用."),
                    "chapterIndex" to intSchema("Chapter index where the relation is established or updated."),
                    "evidenceJson" to stringSchema("JSON array of evidence excerpts or references."),
                    "confidence" to floatSchema("Confidence from 0 to 1.")
                )
            ),
            AiToolDefinition(
                name = TOOL_SAVE_BOOK_KNOWLEDGE_ENTRY,
                description = "Save a user-approved world-book knowledge entry for a local book. Requires user confirmation.",
                inputSchema = objectSchema(
                    "bookUrl" to stringSchema("Exact book URL/id from search_books."),
                    "bookName" to stringSchema("Book title, used when bookUrl is unavailable."),
                    "bookAuthor" to stringSchema("Book author."),
                    "type" to stringSchema("Entry type, e.g. world_rule, location, faction, object, terminology, timeline, style, theme."),
                    "title" to stringSchema("Entry title."),
                    "keywordsJson" to stringSchema("JSON array of trigger keywords."),
                    "content" to stringSchema("Entry content."),
                    "scopeStartChapter" to intSchema("Optional first chapter index where this entry applies."),
                    "scopeEndChapter" to intSchema("Optional last chapter index where this entry applies."),
                    "priority" to intSchema("Higher priority entries are returned first."),
                    "evidenceJson" to stringSchema("JSON array of evidence excerpts or references."),
                    "confidence" to floatSchema("Confidence from 0 to 1.")
                )
            ),
            AiToolDefinition(
                name = TOOL_SAVE_BOOK_OUTLINE_NODE,
                description = "Save a user-approved outline node for a book, volume, arc, chapter, or scene. Requires user confirmation.",
                inputSchema = objectSchema(
                    "bookUrl" to stringSchema("Exact book URL/id from search_books."),
                    "bookName" to stringSchema("Book title, used when bookUrl is unavailable."),
                    "bookAuthor" to stringSchema("Book author."),
                    "id" to stringSchema("Optional existing outline node id."),
                    "parentId" to stringSchema("Optional parent outline node id."),
                    "nodeType" to stringSchema("Node type, e.g. book, volume, arc, chapter, scene."),
                    "title" to stringSchema("Outline node title."),
                    "summary" to stringSchema("Outline node summary."),
                    "startChapterIndex" to intSchema("Optional first chapter index covered by this node."),
                    "endChapterIndex" to intSchema("Optional last chapter index covered by this node."),
                    "order" to intSchema("Sort order among siblings."),
                    "confidence" to floatSchema("Confidence from 0 to 1.")
                )
            ),
            AiToolDefinition(
                name = TOOL_SAVE_MEMORY,
                description = "Save a fact or preference about the user to long-term memory. Use when the user shares a preference, fact, or instruction you should remember for future conversations.",
                inputSchema = objectSchema(
                    "key" to stringSchema("Short label for the memory, e.g. 'favorite_genre', 'reading_goal'."),
                    "value" to stringSchema("The fact or preference to remember."),
                    "conversationId" to stringSchema("Leave empty for global memory across all conversations, or pass current conversation id for scoped memory.")
                )
            ),
            AiToolDefinition(
                name = TOOL_RECALL_MEMORY,
                description = "Recall saved memories about the user.",
                inputSchema = objectSchema(
                    "conversationId" to stringSchema("Leave empty to recall global memories, or pass current conversation id for scoped memories.")
                )
            ),
            AiToolDefinition(
                name = TOOL_DELETE_MEMORY,
                description = "Delete a saved memory entry.",
                inputSchema = objectSchema(
                    "key" to stringSchema("The memory key to delete."),
                    "conversationId" to stringSchema("Leave empty for global scope, or pass conversation id for scoped memory.")
                )
            ),
            AiToolDefinition(
                name = TOOL_LIST_BOOK_SOURCES,
                description = "List installed book sources (书源) with url, name, group, type and whether search/explore rules exist. Call this first to find a source before reading, editing or debugging it.",
                inputSchema = objectSchema(
                    "query" to stringSchema("Keyword matching source name, url or group."),
                    "group" to stringSchema("Only sources whose group contains this text."),
                    "enabledOnly" to boolSchema("Only return enabled sources."),
                    "limit" to intSchema("Maximum number of sources to return, default 20.")
                )
            ),
            AiToolDefinition(
                name = TOOL_GET_BOOK_SOURCE,
                description = "Read one book source. Returns the full importable JSON by default, so you can inspect or rewrite its rules; set raw=false for index fields only.",
                inputSchema = objectSchema(
                    "sourceUrl" to stringSchema("Exact book source url from list_book_sources."),
                    "sourceName" to stringSchema("Book source name, used when sourceUrl is unavailable."),
                    "raw" to boolSchema("Return the full book source JSON. Default true."),
                    "maxChars" to intSchema("Maximum characters of JSON to return, default 16000.")
                )
            ),
            AiToolDefinition(
                name = TOOL_CREATE_BOOK_SOURCE,
                description = "Create a new book source from a complete JSON object and save it locally. Requires user confirmation. Fails if a source with the same bookSourceUrl already exists. Always verify with debug_book_source afterwards.",
                inputSchema = objectSchema(
                    "sourceJson" to stringSchema("One complete book source JSON object as a string. Must include bookSourceUrl, bookSourceName, searchUrl and ruleSearch at minimum; add ruleExplore / ruleBookInfo / ruleToc / ruleContent as needed.")
                )
            ),
            AiToolDefinition(
                name = TOOL_UPDATE_BOOK_SOURCE,
                description = "Patch an existing book source. Only the fields present in patchJson are changed; nested rule objects (ruleSearch, ruleToc, ...) are deep-merged key by key. Requires user confirmation.",
                inputSchema = objectSchema(
                    "sourceUrl" to stringSchema("Exact book source url from list_book_sources."),
                    "sourceName" to stringSchema("Book source name, used when sourceUrl is unavailable."),
                    "patchJson" to stringSchema("JSON object containing only the fields to change, e.g. {\"searchUrl\":\"...\",\"ruleSearch\":{\"bookList\":\".result li\"}}.")
                )
            ),
            AiToolDefinition(
                name = TOOL_LIST_RSS_SOURCES,
                description = "List installed RSS subscription sources (订阅源) with url, name, group, enabled state and which rules exist. Call this first to find a source before reading, creating or editing it.",
                inputSchema = objectSchema(
                    "query" to stringSchema("Keyword matching source name, url or group."),
                    "group" to stringSchema("Only sources whose group contains this text."),
                    "enabledOnly" to boolSchema("Only return enabled sources."),
                    "limit" to intSchema("Maximum number of sources to return, default 20.")
                )
            ),
            AiToolDefinition(
                name = TOOL_GET_RSS_SOURCE,
                description = "Read one RSS source. Returns the full importable JSON by default, so you can inspect or rewrite its rules; set raw=false for index fields only.",
                inputSchema = objectSchema(
                    "sourceUrl" to stringSchema("Exact source url from list_rss_sources."),
                    "sourceName" to stringSchema("Source name, used when sourceUrl is unavailable."),
                    "raw" to boolSchema("Return the full RSS source JSON. Default true."),
                    "maxChars" to intSchema("Maximum characters of JSON to return, default 16000.")
                )
            ),
            AiToolDefinition(
                name = TOOL_CREATE_RSS_SOURCE,
                description = "Create a new RSS subscription source (订阅源) from a complete JSON object and save it locally. Fails if a source with the same sourceUrl already exists. Requires confirmation.",
                inputSchema = objectSchema(
                    "sourceJson" to stringSchema("One complete RSS source JSON object as a string. Must include sourceUrl and sourceName; add sortUrl, ruleArticles, ruleTitle, ruleLink, rulePubDate, ruleDescription, ruleContent, ruleNextPage, searchUrl as needed. Example: {\"sourceUrl\":\"https://example.com/rss\",\"sourceName\":\"Example\",\"sortUrl\":\"https://example.com/rss\",\"ruleArticles\":\".item\",\"ruleTitle\":\"title\",\"ruleLink\":\"link\"}.")
                )
            ),
            AiToolDefinition(
                name = TOOL_UPDATE_RSS_SOURCE,
                description = "Patch an existing RSS source. Only fields present in patchJson are changed; nested objects are deep-merged key by key, so you can fix one rule without resending the whole source. Requires confirmation.",
                inputSchema = objectSchema(
                    "sourceUrl" to stringSchema("Exact source url from list_rss_sources."),
                    "sourceName" to stringSchema("Source name, used when sourceUrl is unavailable."),
                    "patchJson" to stringSchema("JSON object containing only the fields to change, e.g. {\"ruleTitle\":\"h2 a\",\"enabled\":false}.")
                )
            ),
            AiToolDefinition(
                name = TOOL_FETCH_WEB_PAGE,
                description = "Fetch raw HTML/text from a URL. Pass sourceUrl to reuse that source's headers, cookies and rate limit, which is how you inspect a target site before writing rules for it.",
                inputSchema = objectSchema(
                    "url" to stringSchema("Absolute URL to fetch."),
                    "sourceUrl" to stringSchema("Optional book source url whose headers and cookies should be applied."),
                    "maxChars" to intSchema("Maximum characters of body to return, default 8000."),
                    "useWebView" to boolSchema("Render with WebView instead of a plain HTTP request. Slower, needed for JS-rendered pages.")
                )
            ),
            AiToolDefinition(
                name = TOOL_WEB_SEARCH,
                description = "Search the public web by keyword (via Bing, no API key needed). Use for real-world facts, news, or anything outside the local bookshelf. Returns title/url/snippet for each hit.",
                inputSchema = objectSchema(
                    "query" to stringSchema("Required keyword or question to search on the web."),
                    "limit" to intSchema("Maximum number of results to return, 1-10, default 8.")
                )
            ),
            AiToolDefinition(
                name = TOOL_SEARCH_WITH_BOOK_SOURCE,
                description = "Run a real search through one book source and return structured results. The fastest way to check whether searchUrl and ruleSearch actually work.",
                inputSchema = objectSchema(
                    "sourceUrl" to stringSchema("Exact book source url from list_book_sources."),
                    "sourceName" to stringSchema("Book source name, used when sourceUrl is unavailable."),
                    "key" to stringSchema("Keyword to search."),
                    "page" to intSchema("Page number, default 1."),
                    "limit" to intSchema("Maximum number of results to return, default 10.")
                )
            ),
            AiToolDefinition(
                name = TOOL_DEBUG_BOOK_SOURCE,
                description = "Run the source debugger and return its step-by-step log, to locate which rule breaks. target=search uses the keyword directly, info needs the book detail URL, toc needs the toc URL, content needs the chapter URL, explore needs the explore page URL.",
                inputSchema = objectSchema(
                    "sourceUrl" to stringSchema("Exact book source url from list_book_sources."),
                    "sourceName" to stringSchema("Book source name, used when sourceUrl is unavailable."),
                    "target" to stringSchema("One of search, explore, info, toc, content. Default search."),
                    "key" to stringSchema("Keyword for search; URL for info/toc/content/explore."),
                    "timeoutSeconds" to intSchema("Maximum seconds to wait for the session, default 45.")
                )
            ),
            AiToolDefinition(
                name = TOOL_WS_LIST_FILES,
                description = "List files and folders in the AI workspace. Pass path to browse a subfolder; leave empty for root. Use this to see what files are available before reading or writing.",
                inputSchema = objectSchema(
                    "path" to stringSchema("Relative folder path in workspace. Empty = root.")
                )
            ),
            AiToolDefinition(
                name = TOOL_WS_READ_FILE,
                description = "Read the UTF-8 text content of a workspace file. Use workspace_list_files first to discover paths.",
                inputSchema = objectSchema(
                    "path" to stringSchema("Relative file path in workspace."),
                    "maxChars" to intSchema("Maximum characters to return, default 20000.")
                )
            ),
            AiToolDefinition(
                name = TOOL_WS_SEARCH_FILES,
                description = "Search for a keyword across workspace files and return matching snippets.",
                inputSchema = objectSchema(
                    "query" to stringSchema("Keyword to search (case-insensitive)."),
                    "path" to stringSchema("Optional folder to search in. Empty = whole workspace."),
                    "extension" to stringSchema("Optional file extension filter, e.g. md or json."),
                    "maxResults" to intSchema("Maximum matches to return, default 20.")
                )
            ),
            AiToolDefinition(
                name = TOOL_WS_WRITE_FILE,
                description = "Write text content to a workspace file (creates parent folders). An automatic backup of the old file is made if it exists.",
                inputSchema = objectSchema(
                    "path" to stringSchema("Relative file path to write."),
                    "content" to stringSchema("Full UTF-8 text content to write.")
                )
            ),
            AiToolDefinition(
                name = TOOL_WS_REPLACE_TEXT,
                description = "Replace all occurrences of a text string in a workspace file. Backs up the file first.",
                inputSchema = objectSchema(
                    "path" to stringSchema("Relative file path."),
                    "oldText" to stringSchema("Exact text to find and replace."),
                    "newText" to stringSchema("Replacement text.")
                )
            ),
            AiToolDefinition(
                name = TOOL_WS_REPLACE_REGEX,
                description = "Replace text in a workspace file using a regular expression. Backs up the file first.",
                inputSchema = objectSchema(
                    "path" to stringSchema("Relative file path."),
                    "pattern" to stringSchema("Regex pattern (Kotlin/Java syntax)."),
                    "replacement" to stringSchema("Replacement text; supports $1 group references.")
                )
            ),
            AiToolDefinition(
                name = TOOL_WS_INSERT_TEXT,
                description = "Insert text into a workspace file, either appended at the end or at a specific line number. Backs up the file first.",
                inputSchema = objectSchema(
                    "path" to stringSchema("Relative file path."),
                    "text" to stringSchema("Text to insert."),
                    "line" to intSchema("Insert before this 0-based line number; omit or -1 to append at end.")
                )
            ),
            AiToolDefinition(
                name = TOOL_WS_DELETE_FILE,
                description = "Delete a workspace file or folder. A backup of the file is made first when possible.",
                inputSchema = objectSchema(
                    "path" to stringSchema("Relative path of the file or folder to delete.")
                )
            ),
            AiToolDefinition(
                name = TOOL_WS_LIST_BACKUPS,
                description = "List automatic backups created by workspace write/edit/delete operations.",
                inputSchema = objectSchema()
            ),
            AiToolDefinition(
                name = TOOL_WS_RESTORE_BACKUP,
                description = "Restore a backup to a workspace path.",
                inputSchema = objectSchema(
                    "name" to stringSchema("Exact backup name from workspace_list_backups."),
                    "target" to stringSchema("Relative destination path to restore the backup to.")
                )
            ),
            AiToolDefinition(
                name = TOOL_WS_READ_LINES,
                description = "Read a numbered line range from one workspace file. Prefer this over workspace_read_file for files longer than 20000 characters, and always read before workspace_edit_lines so line numbers are current.",
                inputSchema = objectSchema(
                    "path" to stringSchema("Relative file path."),
                    "startLine" to intSchema("1-based first line. Defaults to 1."),
                    "endLine" to intSchema("1-based last line, inclusive. Omit to use startLine + maxLines - 1."),
                    "maxLines" to intSchema("Lines returned when endLine is omitted. Defaults to 120, max 500.")
                )
            ),
            AiToolDefinition(
                name = TOOL_WS_READ_MATCHES,
                description = "Read regex matches from one workspace file, with 1-based line/column, capture groups and surrounding context. Use this to verify exact targets before a regex edit.",
                inputSchema = objectSchema(
                    "path" to stringSchema("Relative file path."),
                    "pattern" to stringSchema("Regex pattern (Kotlin/Java syntax)."),
                    "flags" to stringSchema("Regex flags: i=ignore case, m=multiline, s=dot matches newline."),
                    "contextLines" to intSchema("Context lines around each match. Defaults to 2, max 10."),
                    "maxMatches" to intSchema("Maximum matches returned. Defaults to 50, max 200.")
                )
            ),
            AiToolDefinition(
                name = TOOL_WS_SAVE_INPUT_FILE,
                description = "Save text you were given into the workspace as a file, so it can be read by line, regex-searched and edited in later steps. If path is omitted, a timestamped name under inputs/ is generated.",
                inputSchema = objectSchema(
                    "content" to stringSchema("The text to save."),
                    "path" to stringSchema("Optional target relative path. Omit to auto-generate under inputs/."),
                    "name" to stringSchema("Friendly name used when path is omitted. Defaults to input."),
                    "extension" to stringSchema("File extension used when path is omitted. Defaults to txt.")
                )
            ),
            AiToolDefinition(
                name = TOOL_WS_EDIT_FILE,
                description = "Apply several literal or regex replacements to one workspace file in a single call. Every operation is validated first; if any of them fails the file is NOT written. Prefer workspace_replace_text for a single exact change and workspace_edit_lines when line numbers are known.",
                inputSchema = objectSchema(
                    "path" to stringSchema("Relative file path."),
                    "replacements" to mapOf(
                        "type" to "array",
                        "description" to "Ordered edit operations. Each item is applied to the result of the previous one.",
                        "items" to mapOf(
                            "type" to "object",
                            "properties" to mapOf(
                                "type" to stringSchema("literal replaces an exact string; regex uses pattern/replacement. Defaults to literal."),
                                "oldText" to stringSchema("Exact text to replace when type=literal."),
                                "newText" to stringSchema("Replacement text when type=literal."),
                                "pattern" to stringSchema("Regex pattern when type=regex."),
                                "replacement" to stringSchema("Regex replacement when type=regex. Python-style \\1 and \\g<name> are converted automatically."),
                                "flags" to stringSchema("Regex flags: i, m, s."),
                                "expectMatches" to intSchema("Expected match count; the whole edit is rejected if it differs. Defaults to 1, pass 0 to skip the check.")
                            ),
                            "additionalProperties" to false
                        )
                    )
                )
            ),
            AiToolDefinition(
                name = TOOL_WS_EDIT_LINES,
                description = "Replace a 1-based inclusive line range in one workspace file. Only use after workspace_read_lines or workspace_read_matches returned stable line numbers. Pass expectedText to prevent stale-line edits. startLine = line count + 1 appends at the end; an empty replacement deletes the range.",
                inputSchema = objectSchema(
                    "path" to stringSchema("Relative file path."),
                    "startLine" to intSchema("1-based first line to replace. Use line count + 1 to append at the end."),
                    "endLine" to intSchema("1-based last line to replace, inclusive. Defaults to startLine."),
                    "expectedText" to stringSchema("Optional exact current text of the selected lines; the edit is rejected if it does not match."),
                    "replacement" to stringSchema("Replacement text for the whole range. Empty string deletes the range.")
                )
            ),
            AiToolDefinition(
                name = TOOL_WS_DIFF_FILE,
                description = "Show a unified diff of one workspace file against a backup. Omit backupId to compare with the most recent backup of that path. Use expectedContains / expectedNotContains / expectedRegex to check that an edit actually took effect instead of re-reading the file.",
                inputSchema = objectSchema(
                    "path" to stringSchema("Relative file path."),
                    "backupId" to stringSchema("Backup name returned by a write/edit/restore tool. Omit to use the latest backup of this path."),
                    "beforeContent" to stringSchema("Optional explicit before text, used when no backup exists."),
                    "contextLines" to intSchema("Context lines around the changed block. Defaults to 3, max 20."),
                    "maxChars" to intSchema("Maximum diff characters. Defaults to 12000."),
                    "expectedContains" to stringSchema("Optional text that must exist in the current file."),
                    "expectedNotContains" to stringSchema("Optional text that must not exist in the current file."),
                    "expectedRegex" to stringSchema("Optional regex that must match the current file."),
                    "expectedRegexFlags" to stringSchema("Regex flags for expectedRegex: i, m, s.")
                )
            ),
            AiToolDefinition(
                name = TOOL_WS_CREATE_BACKUP,
                description = "Explicitly snapshot an existing workspace file before a risky edit or before applying a book source. Returns the backupId accepted by workspace_restore_backup and workspace_diff_file.",
                inputSchema = objectSchema(
                    "path" to stringSchema("Relative file path to back up.")
                )
            ),
            AiToolDefinition(
                name = TOOL_WS_CREATE_BOOK_SOURCE_FILE,
                description = "Create a Legado book source JSON file inside the workspace without saving it to the book source database. Pass sourceJson for a full source, or bookSourceUrl plus optional metadata for a minimal one. This is the first step of the workspace book-source workflow: create file -> edit -> debug -> apply.",
                inputSchema = objectSchema(
                    "sourceJson" to stringSchema("Full BookSource JSON text. Takes precedence over the single-field parameters."),
                    "path" to stringSchema("Optional target file path. Defaults to book_sources/<name>.json."),
                    "bookSourceUrl" to stringSchema("Book source URL, used when sourceJson is omitted."),
                    "bookSourceName" to stringSchema("Book source name, used when sourceJson is omitted."),
                    "bookSourceGroup" to stringSchema("Book source group."),
                    "searchUrl" to stringSchema("Search URL rule, used when sourceJson is omitted.")
                )
            ),
            AiToolDefinition(
                name = TOOL_WS_IMPORT_BOOK_SOURCE,
                description = "Export an existing book source from the local database into the workspace as JSON (database -> file). Use this to inspect or rewrite a source that is already installed.",
                inputSchema = objectSchema(
                    "bookSourceUrl" to stringSchema("Exact book source URL to export."),
                    "searchKey" to stringSchema("Fallback: search installed sources by name or URL and take the first hit."),
                    "path" to stringSchema("Optional target file path. Defaults to book_sources/<name>.json.")
                )
            ),
            AiToolDefinition(
                name = TOOL_WS_APPLY_BOOK_SOURCE,
                description = "Parse a book source JSON file from the workspace and save it into the local book source database (file -> database). The previous database version, if any, is exported to book_sources/db_backups/ first. Only call this after workspace_debug_book_source succeeded.",
                inputSchema = objectSchema(
                    "path" to stringSchema("Workspace path of the source JSON file.")
                )
            ),
            AiToolDefinition(
                name = TOOL_WS_DEBUG_BOOK_SOURCE,
                description = "Run the native book source debug flow against a workspace source JSON file and return the collected logs. Fails immediately if another debug session (including the one in the UI) is already running.",
                inputSchema = objectSchema(
                    "path" to stringSchema("Workspace path of the source JSON file."),
                    "key" to stringSchema("Search keyword to debug with. Defaults to the source's checkKeyWord, then '我的'."),
                    "timeoutMs" to intSchema("Debug timeout in milliseconds. Defaults to 45000, range 10000-90000.")
                )
            ),
            AiToolDefinition(
                name = TOOL_WB_LIST,
                description = "List all world books and their entries. World books inject setting/character facts into the conversation when their keywords are mentioned. Call this first to find a world book id.",
                inputSchema = objectSchema()
            ),
            AiToolDefinition(
                name = TOOL_WB_UPSERT,
                description = "Create or update a world book (a collection of setting entries). To add entries use upsert_world_book_entry.",
                inputSchema = objectSchema(
                    "id" to stringSchema("World book id. Omit to create a new one."),
                    "name" to stringSchema("World book name."),
                    "description" to stringSchema("What this world book is about."),
                    "scope" to stringSchema("global = all conversations; book = only the book whose url equals bookKey."),
                    "bookKey" to stringSchema("Book URL to bind when scope=book."),
                    "enabled" to boolSchema("Whether this world book is active."),
                    "maxEntries" to intSchema("Max entries to inject, 1-40, default 12.")
                )
            ),
            AiToolDefinition(
                name = TOOL_WB_DELETE,
                description = "Delete a world book and all its entries.",
                inputSchema = objectSchema(
                    "id" to stringSchema("World book id from list_world_books.")
                )
            ),
            AiToolDefinition(
                name = TOOL_WB_UPSERT_ENTRY,
                description = "Create or update one entry inside a world book. Entries are injected when their keywords appear in conversation; constant entries always inject. Use content for the actual lore text.",
                inputSchema = objectSchema(
                    "bookId" to stringSchema("World book id."),
                    "id" to stringSchema("Entry id. Omit to create a new entry."),
                    "title" to stringSchema("Short title for this entry."),
                    "content" to stringSchema("The lore/setting text to inject."),
                    "keywords" to stringSchema("Comma-separated keywords that trigger this entry."),
                    "constant" to boolSchema("If true, always inject regardless of keywords."),
                    "enabled" to boolSchema("Whether this entry is active."),
                    "priority" to intSchema("Higher priority entries are preferred when limits apply.")
                )
            ),
            AiToolDefinition(
                name = TOOL_WB_DELETE_ENTRY,
                description = "Delete one entry from a world book.",
                inputSchema = objectSchema(
                    "bookId" to stringSchema("World book id."),
                    "entryId" to stringSchema("Entry id to delete.")
                )
            ),
            AiToolDefinition(
                name = TOOL_GENERATE_IMAGE,
                description = "Generate an image from a text prompt using a configured image-generation model, and save it to the workspace images folder. Costs money on paid providers. Requires an image model configured in AI settings, or pass modelId explicitly.",
                inputSchema = objectSchema(
                    "prompt" to stringSchema("Detailed description of the image to generate."),
                    "modelId" to stringSchema("Optional image model id. If omitted, the configured image model is used.")
                )
            ),
            AiToolDefinition(
                name = TOOL_READING_AJAX,
                description = "Make a real HTTP request like the app's book-source engine does (supports custom headers and the source's saved login headers). Use for inspecting a target site when writing/debugging book sources. Returns status, final URL and body.",
                inputSchema = objectSchema(
                    "url" to stringSchema("Absolute URL to request."),
                    "method" to stringSchema("HTTP method, default GET."),
                    "body" to stringSchema("Optional request body for POST."),
                    "headers" to stringSchema("Optional JSON object of extra request headers."),
                    "useSourceHeaders" to boolSchema("If true, apply the matching book source's saved headers/cookies."),
                    "maxChars" to intSchema("Max body characters to return, default 8000.")
                )
            ),
            AiToolDefinition(
                name = TOOL_READING_WEBVIEW,
                description = "Load a URL in a background WebView (JS enabled) and return the rendered HTML. Use for pages whose content requires JavaScript. Optional javaScript runs after load to extract or reveal content.",
                inputSchema = objectSchema(
                    "url" to stringSchema("Absolute URL to render."),
                    "javaScript" to stringSchema("Optional JS to run after load, e.g. document.body.innerText."),
                    "delayMs" to intSchema("Milliseconds to wait after load, default 800."),
                    "timeoutMs" to intSchema("Overall timeout, default 30000."),
                    "maxChars" to intSchema("Max HTML characters to return, default 12000.")
                )
            ),
            AiToolDefinition(
                name = TOOL_SAVE_EXT_MEMORY,
                description = "Save a long-term memory with full-text search support. Use for durable facts worth remembering across conversations (characters, plot, user preferences). Higher importance memories are injected more reliably.",
                inputSchema = objectSchema(
                    "content" to stringSchema("The fact or memory text to save."),
                    "tags" to stringSchema("Comma-separated tags for search."),
                    "importance" to intSchema("Importance 0-100; higher memories are injected first and ranked higher."),
                    "id" to stringSchema("Existing memory id to update; omit to create new.")
                )
            ),
            AiToolDefinition(
                name = TOOL_SEARCH_EXT_MEMORY,
                description = "Full-text search long-term memories by keyword. Returns the most relevant memories ranked by matches and importance.",
                inputSchema = objectSchema(
                    "query" to stringSchema("Keywords to search (space or comma separated)."),
                    "limit" to intSchema("Maximum results, default 10.")
                )
            ),
            AiToolDefinition(
                name = TOOL_APP_SETTINGS_LIST,
                description = "List all App settings that can be read/changed by AI (safe whitelist), with their current values and value types. Call this first to discover setting keys before app_setting_get/set.",
                inputSchema = objectSchema(
                    "query" to stringSchema("Optional keyword to filter setting keys or names (Chinese/English). Omit to list all.")
                )
            ),
            AiToolDefinition(
                name = TOOL_APP_SETTING_GET,
                description = "Read the current value of one allowed App setting. Use app_settings_list first to find valid keys.",
                inputSchema = objectSchema(
                    "key" to stringSchema("Exact setting key from app_settings_list.")
                )
            ),
            AiToolDefinition(
                name = TOOL_APP_SETTING_SET,
                description = "Change one allowed App setting. Only keys from app_settings_list can be changed; dangerous settings are rejected. Value type must match the setting (boolean/int/string/etc). Changes take effect immediately.",
                inputSchema = objectSchema(
                    "key" to stringSchema("Exact setting key from app_settings_list."),
                    "value" to stringSchema("New value as a string. Booleans: true/false. Integers/floats: numeric text. Strings: the text itself.")
                )
            )
        )

        private fun objectSchema(vararg properties: Pair<String, Map<String, Any?>>): Map<String, Any?> {
            return mapOf(
                "type" to "object",
                "properties" to properties.toMap(),
                "additionalProperties" to false
            )
        }

        private fun stringSchema(description: String): Map<String, Any?> {
            return mapOf("type" to "string", "description" to description)
        }

        private fun intSchema(description: String): Map<String, Any?> {
            return mapOf("type" to "integer", "description" to description)
        }

        private fun floatSchema(description: String): Map<String, Any?> {
            return mapOf("type" to "number", "description" to description)
        }

        private fun boolSchema(description: String): Map<String, Any?> {
            return mapOf("type" to "boolean", "description" to description)
        }
    }
}

private fun String.excerptAround(index: Int, maxChars: Int): String {
    if (length <= maxChars) return trim()
    val start = (index - maxChars / 2).coerceAtLeast(0)
    val end = (start + maxChars).coerceAtMost(length)
    return substring(start, end).trim()
}

/** 把 patch 合并进 receiver：两边同为 JSON 对象时逐字段递归，否则整体覆盖。 */
private fun JsonObject.deepMerge(patch: JsonObject) {
    for ((key, value) in patch.entrySet()) {
        val existing = get(key)
        if (existing != null && existing.isJsonObject && value.isJsonObject) {
            existing.asJsonObject.deepMerge(value.asJsonObject)
        } else {
            add(key, value)
        }
    }
}
