package io.legado.app.help.readaloud

import android.content.Context
import io.legado.app.constant.BookType
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.model.readaloud.ReadAloudEngineSelection
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.feature.reader.core.navigation.ReaderChapterPaginationSnapshot
import io.legado.app.feature.reader.core.source.ReaderChapterSourceParser
import io.legado.app.help.book.BookContent
import io.legado.app.model.ReadAloud
import io.legado.app.model.reader.ReaderChapterInput
import io.legado.app.service.readaloud.ReadAloudBookSession
import io.legado.app.constant.AppLog
import io.legado.app.utils.GSON
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.koin.core.context.GlobalContext

/**
 * 内置浏览器「朗读本页」用的桥接层。
 *
 * 听书系统本身强绑定「书/章节」，但 [ReadAloudBookSession.prepareChapter] 在
 * Snapshot 已带 input + pagination 时会短路，直接复用调用方给的正文（见
 * `prepareChapter(request, cachedContent)` 首行）。这里就借这个接缝，把网页纯文本
 * 包装成一个内存里的伪章节快照，喂给现有播放队列——于是后台播放、通知栏、暂停/
 * 跳转、音色切换全套能力都原样复用，不必另起一套合成播放。
 *
 * 音色用 [ReadAloudEngineSelection] 序列化串写到伪书的 ttsEngine 上；
 * [ReadAloud.getReadAloudClass] 识别到 `engineType == cloud_tts` 即走云 TTS 服务。
 */
object WebReadAloudHelper {

    private val voiceGateway: ReadAloudVoiceGateway
        get() = GlobalContext.get().get()

    /** 只取可用的云 TTS 音色，供「朗读本页」的选音色面板展示。 */
    suspend fun loadCloudVoices(): List<ReadAloudVoice> = withContext(Dispatchers.IO) {
        voiceGateway.getVoices().filter {
            it.engineType == ReadAloudVoice.ENGINE_CLOUD && it.enabled && it.available && !it.excluded
        }
    }

    /**
     * 用指定云音色朗读一段纯文本。
     *
     * @param text    网页正文纯文本（Jsoup 提取后）
     * @param pageTitle 网页标题，作为伪章节标题朗读取名
     * @param voice   用户选中的云音色
     * @param pageUrl 网页地址，仅用来生成稳定的伪 bookUrl
     */
    fun startReadAloud(
        context: Context,
        text: String,
        pageTitle: String,
        voice: ReadAloudVoice,
        pageUrl: String,
    ) {
        val body = text.trim()
        if (body.isEmpty()) return

        // 段间用换行分隔：ReaderChapterSourceParser 以 '\n'(PARAGRAPH_BREAK) 切段，
        // 网页提取若是一整行会导致 single-paragraph，某些引擎只播第一段就停。
        val paragraphs = body.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .ifEmpty { listOf(body) }
        AppLog.put("网页朗读: text=${text.length} 正文段=${paragraphs.size} 首段=${paragraphs.firstOrNull()?.take(40)}")

        // 音色选择序列化成听书引擎认识的格式（与朗读播放器选中音色时完全一致）
        val engineValue = GSON.toJson(
            ReadAloudEngineSelection(
                engineType = voice.engineType,
                engineId = voice.engineId,
                speakerId = voice.speakerId,
                displayName = voice.displayName,
            )
        )

        val pseudoBookUrl = "webpage:$pageUrl"
        val pseudoBook = Book(
            bookUrl = pseudoBookUrl,
            name = pageTitle.ifBlank { "网页朗读" },
            origin = BookType.localTag,
            originName = "网页",
        ).also { it.setTtsEngine(engineValue) }
        // 章节标题留空：服务侧 shouldReadChapterTitle 会在正文前插一条"章节标题"cue，
        // 且从它开始播。网页朗读不想要这条，故 displayTitle/title 都置空，
        // 让正文成为 contentList 第一句；通知栏标题走伪书 name(网页标题)，不受影响。
        val chapter = BookChapter(
            url = pseudoBookUrl,
            title = "",
            bookUrl = pseudoBookUrl,
            index = 0,
        )
        val content = BookContent(
            sameTitleRemoved = false,
            textList = paragraphs,
            effectiveReplaceRules = null,
        )
        val source = ReaderChapterSourceParser.parse(
            chapterIndex = 0,
            title = "",
            paragraphs = paragraphs,
            includeTitle = false,
            adaptSpecialStyle = false,
        )
        val input = ReaderChapterInput(
            pseudoBook, null, chapter, "", content, source,
            content.hashCode(), 0, source.hashCode(), 0, 0,
        )
        val pagination = ReaderChapterPaginationSnapshot(
            0, listOf(0), source.semanticContent.length, 0,
        )
        val snapshot = ReadAloudBookSession.Snapshot(
            book = pseudoBook,
            chapterIndex = 0,
            input = input,
            pagination = pagination,
        )
        // 纯网页朗读不写阅读进度：伪书不该在书架/进度库里留下记录。
        ReadAloud.playRequest(context, snapshot, play = true)
    }
}
