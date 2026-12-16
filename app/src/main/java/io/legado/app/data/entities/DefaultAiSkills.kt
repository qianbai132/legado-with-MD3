package io.legado.app.data.entities

import splitties.init.appCtx

/**
 * 首次启动写入的内置 AI Skill。
 *
 * id 固定，重复写入由 AiProfileDao.insertSkill 的 REPLACE 策略保证幂等；
 * 是否导入由 PreferKey.aiSkillsSeeded 控制，用户删除后不会再被塞回来。
 *
 * 结构约定：按需精简为只有一个重型技能「书源驯兽师」（正文在 assets 里）。
 * 三个阅读类内置技能已在 VERSION 7 移除（加入 removedIds），升级时清除老用户数据。
 */
object DefaultAiSkills {

    /**
     * 书源驯兽师（完整版 SKILL.md，约 155KB）。
     * 体积远超 JVM 单字符串常量 64KB 上限，放 assets 运行时读取。
     */
    private val BOOK_SOURCE_TAMER: String by lazy {
        runCatching {
            appCtx.assets.open("ai/skills/book_source_tamer.md").use { input ->
                input.readBytes().toString(Charsets.UTF_8)
            }
        }.getOrDefault("# 书源驯兽师\n\n技能内容加载失败，请检查安装资源。")
    }

    /** 内置技能版本。新增技能或升级内置技能正文时 +1，App 启动按版本补齐。 */
    const val VERSION = 7

    /**
     * 需要强制刷新正文的内置技能 id（版本升级时）。
     * 只对「当前确实存在」的技能刷新，绝不重新插入用户已删除的，避免复活。
     */
    val contentUpgradeIds: Set<String> = emptySet()

    /**
     * 升级时需要移除的旧内置技能 id：已被合并 / 替换，避免新旧重复。
     * 只在 seed 版本升级时清理一次。
     */
    val removedIds: Set<String> = setOf(
        "builtin.reading_assistant",
        "builtin.world_and_cast",
        "builtin.chat_and_quotes",
        "builtin.book_source",
        "builtin.chapter_brief",
        "builtin.recap",
        "builtin.character_map",
        "builtin.foreshadow",
        "builtin.quotes",
        "builtin.lore_codex",
        "builtin.timeline",
        "builtin.reading_notes",
        "builtin.book_discussion",
        "builtin.reading_report",
    )

    /** VERSION 1 发布的技能 id：迁移时视为已处理，避免把用户删掉的又塞回去。 */
    val legacyIds: Set<String> = setOf(
        "builtin.chapter_brief",
        "builtin.recap",
        "builtin.character_map",
        "builtin.foreshadow",
        "builtin.quotes",
    )

    fun all(): List<AiSkillProfile> = listOf(
        AiSkillProfile(
            id = "builtin.book_source_tamer",
            name = "书源驯兽师",
            description = "分析站点结构生成或改造书源，自带知识库、规则校验、真实调试与迭代优化",
            content = BOOK_SOURCE_TAMER,
            sortNumber = 0,
        ),
    )
}
