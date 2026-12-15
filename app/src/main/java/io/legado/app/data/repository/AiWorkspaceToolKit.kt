package io.legado.app.data.repository

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookSource
import io.legado.app.model.Debug
import io.legado.app.ui.ai.chat.AiWorkspaceFiles
import io.legado.app.utils.GSON
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * AI Workspace 文件工具实现层。
 *
 * 让 AI 能真正读写"工作区"文件：根目录为 [AiWorkspaceFiles.exportDir] 下的 `ai_files`，
 * 与产物导出的 .md 隔离。所有路径限制在根目录内（防穿越），写操作自动备份到 `.backups`。
 * 每个方法返回 JSON 字符串，由 [AiToolRepository] 统一包装成工具结果。
 */
object AiWorkspaceToolKit {

    private val root: File
        get() = File(AiWorkspaceFiles.exportDir, "ai_files").apply { mkdirs() }

    private val backupRoot: File
        get() = File(root, ".backups").apply { mkdirs() }

    private const val MAX_READ_CHARS = 20000
    private const val MAX_FILE_BYTES = 2_000_000L
    private const val MAX_WRITE_BYTES = 1_048_576L
    private const val MAX_DIFF_CHARS = 12_000

    /** 同一文件保留的自动备份份数，超出按时间淘汰，避免 .backups 无限增长。 */
    private const val MAX_BACKUPS_PER_FILE = 20

    private fun ok(vararg pairs: Pair<String, Any?>): String = GSON.toJson(
        JsonObject().apply {
            addProperty("ok", true)
            pairs.forEach { (k, v) -> add(k, GSON.toJsonTree(v)) }
        }
    )

    private fun err(message: String): String = GSON.toJson(
        JsonObject().apply {
            addProperty("ok", false)
            addProperty("error", message)
        }
    )

    /** 路径沙箱：相对根目录解析，拒绝任何指向根目录之外的路径。 */
    private fun resolve(relPath: String): File {
        val clean = relPath.trim().trimStart('/').replace('\\', '/')
        val rootCanon = root.canonicalFile
        val target = if (clean.isBlank()) rootCanon else File(rootCanon, clean).canonicalFile
        require(target.toPath().startsWith(rootCanon.toPath())) { "Path escapes workspace root: $relPath" }
        return target
    }

    /**
     * 备份名沙箱：备份目录里的文件名来自模型，同样必须限制在 `.backups` 之内。
     *
     * 只校验目标文件不够——`restore_backup` 的源路径若不校验，传
     * `../../../../databases/app.db` 就能把应用数据库复制进工作区再读出来。
     */
    private fun resolveBackup(name: String): File {
        val clean = name.trim().replace('\\', '/').trimStart('/')
        require(clean.isNotBlank()) { "Backup name is required." }
        val backupCanon = backupRoot.canonicalFile
        val target = File(backupCanon, clean).canonicalFile
        require(target.toPath().startsWith(backupCanon.toPath())) {
            "Backup path escapes the backup directory: $name"
        }
        return target
    }

    private fun rel(file: File): String = runCatching {
        root.canonicalFile.toPath().relativize(file.canonicalFile.toPath()).toString().replace('\\', '/')
    }.getOrElse { file.name }

    private fun JsonObject.str(name: String): String =
        get(name)?.takeIf { !it.isJsonNull }?.asString.orEmpty()

    private fun JsonObject.int(name: String, def: Int): Int =
        runCatching { get(name)?.takeIf { !it.isJsonNull }?.asInt }.getOrNull() ?: def

    /** 写操作统一的大小闸门：模型偶尔会把整本书塞进 content。 */
    private fun checkWritable(content: String): String? {
        val bytes = content.toByteArray(Charsets.UTF_8).size
        return if (bytes > MAX_WRITE_BYTES) {
            "Content too large to write (${bytes / 1024} KB > ${MAX_WRITE_BYTES / 1024} KB). Split it into several calls."
        } else {
            null
        }
    }

    /** 文件名清洗，用于 save_input_file 自动生成路径。 */
    private fun safeName(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_").trim('_').ifBlank { "input" }.take(80)

    /** 解析 i/m/s/x 正则标志，供 [readMatches] 与 [editFile] 复用。 */
    private fun flagsOf(raw: String): Set<RegexOption> {
        val flags = LinkedHashSet<RegexOption>()
        raw.forEach { c ->
            when (c) {
                'i', 'I' -> flags += RegexOption.IGNORE_CASE
                'm', 'M' -> flags += RegexOption.MULTILINE
                's', 'S' -> flags += RegexOption.DOT_MATCHES_ALL
                // 不映射 x：Android 的 RegexOption 没有 COMMENTS，强行支持会让 URL 里的 # 被当注释
            }
        }
        return flags
    }

    /** 把字符偏移换算成 0-based 行号；[lineStarts] 是每行首字符的偏移表。 */
    private fun lineIndexOf(lineStarts: IntArray, offset: Int): Int {
        var lo = 0
        var hi = lineStarts.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (lineStarts[mid] <= offset) lo = mid else hi = mid - 1
        }
        return lo
    }

    /** 统计字面量出现次数，用于 edit_file 的 expectMatches 校验。 */
    private fun countOccurrences(text: String, needle: String): Int {
        if (needle.isEmpty()) return 0
        var count = 0
        var index = text.indexOf(needle)
        while (index >= 0) {
            count++
            index = text.indexOf(needle, index + needle.length)
        }
        return count
    }

    /**
     * 模型习惯写 Python 风格的 `\1`、`\g<name>`，而 Kotlin 的 `Regex` 只认 `$1`、`${name}`。
     * 不转换的话替换结果会把 `\1` 原样写进文件，且不会报错。
     */
    private fun toKotlinReplacement(raw: String, syntax: String): String {
        if (syntax.equals("kotlin", true) || syntax.equals("java", true)) return raw
        val sb = StringBuilder()
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            // 字面 $ 在 Kotlin replacement 里是组引用前缀：模型若写 Python 风格的 $100
            // 这类普通文本，必须转义成 \$，否则 Regex.replace 会当成组引用导致错乱或异常。
            // 由 \1 / \g<name> 转换出来的 $ 走下面分支，不受这里影响。
            if (c == '$') {
                sb.append('\\').append('$')
                i++
                continue
            }
            if (c == '\\' && i + 1 < raw.length) {
                val n = raw[i + 1]
                when {
                    n.isDigit() -> {
                        sb.append('$').append(n)
                        i += 2
                    }
                    n == 'g' && i + 2 < raw.length && raw[i + 2] == '<' -> {
                        val close = raw.indexOf('>', i + 3)
                        if (close > 0) {
                            sb.append("\${").append(raw, i + 3, close).append('}')
                            i = close + 1
                        } else {
                            sb.append('\\').append(n)
                            i += 2
                        }
                    }
                    n == '\\' -> {
                        sb.append('\\')
                        i += 2
                    }
                    // 未知转义保留原样（Archive 版会丢掉反斜杠，这里不丢）
                    else -> {
                        sb.append('\\').append(n)
                        i += 2
                    }
                }
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    // ---------------- 读操作 ----------------

    fun listFiles(args: JsonObject): String = try {
        val dir = resolve(args.str("path"))
        if (!dir.exists() || !dir.isDirectory) {
            ok("path" to rel(dir), "files" to emptyList<String>())
        } else {
            val files = dir.listFiles()
                ?.filter { !it.name.startsWith(".") }
                ?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase(Locale.ROOT) }))
                ?.map { f ->
                    mapOf(
                        "path" to rel(f), "name" to f.name,
                        "isDir" to f.isDirectory,
                        "size" to if (f.isFile) f.length() else 0L
                    )
                }.orEmpty()
            ok("path" to rel(dir), "count" to files.size, "files" to files)
        }
    } catch (e: Exception) {
        err(e.message ?: "list_files failed")
    }

    fun readFile(args: JsonObject): String = try {
        val file = resolve(args.str("path"))
        if (!file.exists() || !file.isFile) return err("File not found: ${args.str("path")}")
        if (file.length() > MAX_FILE_BYTES) return err("File too large to read (>2MB): ${rel(file)}")
        val max = args.int("maxChars", MAX_READ_CHARS).coerceIn(200, 100_000)
        val text = file.readText(Charsets.UTF_8)
        ok(
            "path" to rel(file), "chars" to text.length,
            "truncated" to (text.length > max),
            "content" to if (text.length > max) text.substring(0, max) else text
        )
    } catch (e: Exception) {
        err(e.message ?: "read_file failed")
    }

    /** 按行读：大文件分段读完的唯一手段，行号 1 起。 */
    fun readLines(args: JsonObject): String = try {
        val file = resolve(args.str("path"))
        if (!file.exists() || !file.isFile) return err("File not found: ${args.str("path")}")
        if (file.length() > MAX_FILE_BYTES) return err("File too large to read (>2MB): ${rel(file)}")
        val all = file.readText(Charsets.UTF_8).lines()
        val start = args.int("startLine", 1).coerceAtLeast(1)
        val maxLines = args.int("maxLines", 120).coerceIn(1, 500)
        val endArg = args.int("endLine", -1)
        val end = if (endArg > 0) endArg.coerceAtMost(all.size) else (start + maxLines - 1).coerceAtMost(all.size)
        if (start > all.size) {
            return err("startLine $start is beyond the end of file (${all.size} lines).")
        }
        if (end < start) return err("endLine must be >= startLine.")
        val slice = all.subList(start - 1, end)
        val numbered = slice.mapIndexed { i, line -> "${start + i}: $line" }
        ok(
            "path" to rel(file),
            "lineCount" to all.size,
            "startLine" to start,
            "endLine" to end,
            "truncated" to (end < all.size),
            "lines" to slice,
            "content" to numbered.joinToString("\n")
        )
    } catch (e: Exception) {
        err(e.message ?: "read_lines failed")
    }

    /** 正则读取：返回行号、列号、捕获组和上下文，改之前先用它确认目标。 */
    fun readMatches(args: JsonObject): String = try {
        val file = resolve(args.str("path"))
        if (!file.exists() || !file.isFile) return err("File not found: ${args.str("path")}")
        if (file.length() > MAX_FILE_BYTES) return err("File too large to read (>2MB): ${rel(file)}")
        val pattern = args.str("pattern")
        if (pattern.isBlank()) return err("pattern is required.")
        val regex = Regex(pattern, flagsOf(args.str("flags")))
        val maxMatches = args.int("maxMatches", 50).coerceIn(1, 200)
        val contextLines = args.int("contextLines", 2).coerceIn(0, 10)
        val text = file.readText(Charsets.UTF_8)
        val lines = text.lines()
        val lineStarts = IntArray(lines.size)
        var offset = 0
        for (i in lines.indices) {
            lineStarts[i] = offset
            offset += lines[i].length + 1
        }
        val matches = ArrayList<Map<String, Any?>>()
        var truncated = false
        for (m in regex.findAll(text)) {
            if (matches.size >= maxMatches) {
                truncated = true
                break
            }
            val idx = lineIndexOf(lineStarts, m.range.first)
            val col = m.range.first - lineStarts[idx] + 1
            val from = (idx - contextLines).coerceAtLeast(0)
            val to = (idx + contextLines).coerceAtMost(lines.lastIndex)
            matches += mapOf(
                "line" to idx + 1,
                "column" to col,
                "match" to m.value,
                "groups" to (1 until m.groupValues.size).map { m.groupValues[it] },
                "contextStartLine" to from + 1,
                "context" to lines.subList(from, to + 1).joinToString("\n")
            )
        }
        ok(
            "path" to rel(file),
            "count" to matches.size,
            "truncated" to truncated,
            "matches" to matches
        )
    } catch (e: Exception) {
        err(e.message ?: "read_matches failed")
    }

    fun searchFiles(args: JsonObject): String = try {
        val keyword = args.str("query").ifBlank { args.str("pattern") }
        if (keyword.isBlank()) return err("query is required: keyword to search inside files.")
        val dir = resolve(args.str("path"))
        if (!dir.exists() || !dir.isDirectory) return err("Directory not found: ${args.str("path")}")
        val maxResults = args.int("maxResults", 20).coerceIn(1, 100)
        val ext = args.str("extension").removePrefix(".").ifBlank { null }
        val hits = mutableListOf<Map<String, Any?>>()
        dir.walkTopDown().filter { it.isFile && !it.name.startsWith(".") }
            .filter { ext == null || it.extension.equals(ext, ignoreCase = true) }
            .forEach { file ->
                if (hits.size >= maxResults) return@forEach
                val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return@forEach
                val idx = text.indexOf(keyword, ignoreCase = true)
                if (idx >= 0) {
                    val start = (idx - 100).coerceAtLeast(0)
                    val end = (idx + keyword.length + 200).coerceAtMost(text.length)
                    hits += mapOf("path" to rel(file), "snippet" to text.substring(start, end).trim())
                }
            }
        ok("query" to keyword, "count" to hits.size, "hits" to hits)
    } catch (e: Exception) {
        err(e.message ?: "search_files failed")
    }

    // ---------------- 写操作 ----------------

    fun writeFile(args: JsonObject): String = try {
        val path = args.str("path")
        if (path.isBlank()) return err("path is required.")
        val file = resolve(path)
        val content = args.str("content")
        checkWritable(content)?.let { return err(it) }
        if (file.exists()) backupFile(file)
        file.parentFile?.mkdirs()
        file.writeText(content, Charsets.UTF_8)
        ok("path" to rel(file), "bytes" to content.toByteArray(Charsets.UTF_8).size)
    } catch (e: Exception) {
        err(e.message ?: "write_file failed")
    }

    /** 保存输入为文件：把模型看到的原始文本落盘，方便后续按行/正则反复处理。 */
    fun saveInputFile(args: JsonObject): String = try {
        val content = args.str("content")
        if (content.isEmpty()) return err("content is required: the text to keep.")
        checkWritable(content)?.let { return err(it) }
        val rawPath = args.str("path").ifBlank {
            val name = args.str("name").ifBlank { "input" }
            val ext = args.str("extension").trim('.').ifBlank { "txt" }
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
            "inputs/${stamp}_${safeName(name)}.$ext"
        }
        val file = resolve(rawPath)
        val existed = file.exists()
        backupFile(file)
        file.parentFile?.mkdirs()
        file.writeText(content, Charsets.UTF_8)
        ok(
            "path" to rel(file),
            "bytes" to content.toByteArray(Charsets.UTF_8).size,
            "created" to !existed
        )
    } catch (e: Exception) {
        err(e.message ?: "save_input_file failed")
    }

    /**
     * 批量编辑：多条字面量/正则替换一次做完。
     *
     * 全部替换在内存里依次应用，任何一条校验失败都直接返回错误且**不落盘**，
     * 避免出现"改了一半"的文件。
     */
    fun editFile(args: JsonObject): String = try {
        val file = resolve(args.str("path"))
        if (!file.exists() || !file.isFile) return err("File not found: ${args.str("path")}")
        val arr = args.getAsJsonArray("replacements")
            ?: return err("replacements is required: a JSON array of edit operations.")
        if (arr.size() == 0) return err("replacements must not be empty.")
        val original = file.readText(Charsets.UTF_8)
        var text = original
        val applied = ArrayList<Map<String, Any?>>()
        for ((index, element) in arr.withIndex()) {
            if (!element.isJsonObject) return err("replacements[$index] must be an object.")
            val item = element.asJsonObject
            val type = item.str("type").ifBlank { "literal" }
            val expect = item.int("expectMatches", 1)
            when (type) {
                "literal" -> {
                    val oldText = item.str("oldText")
                    if (oldText.isEmpty()) {
                        return err("replacements[$index].oldText is required when type=literal.")
                    }
                    val hits = countOccurrences(text, oldText)
                    if (hits == 0) return err("replacements[$index]: text not found in file.")
                    if (expect > 0 && hits != expect) {
                        return err("replacements[$index]: expected $expect match(es) but found $hits; nothing was written.")
                    }
                    text = text.replace(oldText, item.str("newText"))
                    applied += mapOf("index" to index, "type" to type, "matches" to hits)
                }
                "regex" -> {
                    val pattern = item.str("pattern")
                    if (pattern.isBlank()) {
                        return err("replacements[$index].pattern is required when type=regex.")
                    }
                    val regex = Regex(pattern, flagsOf(item.str("flags")))
                    val hits = regex.findAll(text).count()
                    if (hits == 0) return err("replacements[$index]: regex matched nothing.")
                    if (expect > 0 && hits != expect) {
                        return err("replacements[$index]: expected $expect match(es) but found $hits; nothing was written.")
                    }
                    val replacement = toKotlinReplacement(
                        item.str("replacement"),
                        item.str("replacementSyntax")
                    )
                    text = regex.replace(text, replacement)
                    applied += mapOf("index" to index, "type" to type, "matches" to hits)
                }
                else -> return err("replacements[$index].type must be literal or regex, got '$type'.")
            }
        }
        if (text == original) return err("Nothing changed: the replacements produced identical content.")
        checkWritable(text)?.let { return err(it) }
        backupFile(file)
        file.writeText(text, Charsets.UTF_8)
        ok("path" to rel(file), "changed" to true, "applied" to applied)
    } catch (e: Exception) {
        err(e.message ?: "edit_file failed")
    }

    /**
     * 行号编辑：替换 1 起、含末行的一段。
     *
     * `startLine = 行数 + 1` 表示在文件末尾追加（Archive 版这里会报错），
     * `replacement` 传空字符串表示删除该段。传 `expectedText` 可防止行号过期误改。
     */
    fun editLines(args: JsonObject): String = try {
        val file = resolve(args.str("path"))
        if (!file.exists() || !file.isFile) return err("File not found: ${args.str("path")}")
        val start = args.int("startLine", -1)
        if (start < 1) return err("startLine is required (1-based).")
        val lines = file.readText(Charsets.UTF_8).lines().toMutableList()
        if (start > lines.size + 1) {
            return err("startLine $start is beyond the end of file (${lines.size} lines).")
        }
        // startLine == lineCount + 1 表示在文末追加：此时 endLine 无意义，
        // 不能让它触发越界校验（原实现里 end 默认等于 start，追加会被直接判为越界而报错）。
        val appendMode = start > lines.size
        val end = if (appendMode) start else args.int("endLine", start).coerceAtLeast(start)
        if (!appendMode && end > lines.size) {
            return err("endLine $end is beyond the end of file (${lines.size} lines).")
        }
        val expected = args.str("expectedText")
        if (expected.isNotEmpty()) {
            val actual = if (start > lines.size) "" else lines.subList(start - 1, end).joinToString("\n")
            if (actual != expected) {
                return err("expectedText does not match lines $start-$end; the file changed since you read it.")
            }
        }
        val replacement = args.str("replacement")
        val insertAt = (start - 1).coerceAtMost(lines.size)
        if (start <= lines.size) lines.subList(start - 1, end).clear()
        if (replacement.isNotEmpty()) lines.addAll(insertAt, replacement.lines())
        backupFile(file)
        file.writeText(lines.joinToString("\n"), Charsets.UTF_8)
        ok("path" to rel(file), "changed" to true, "startLine" to start, "endLine" to end)
    } catch (e: Exception) {
        err(e.message ?: "edit_lines failed")
    }

    fun replaceText(args: JsonObject): String = try {
        val file = resolve(args.str("path"))
        if (!file.exists() || !file.isFile) return err("File not found: ${args.str("path")}")
        val oldText = args.str("oldText").ifBlank { args.str("find") }
        val newText = args.str("newText").ifBlank { args.str("replace") }
        if (oldText.isBlank()) return err("oldText is required: the text to replace.")
        val text = file.readText(Charsets.UTF_8)
        val result = text.replace(oldText, newText)
        if (result == text) return err("Text not found in file.")
        checkWritable(result)?.let { return err(it) }
        backupFile(file)
        file.writeText(result, Charsets.UTF_8)
        ok("path" to rel(file), "changed" to true)
    } catch (e: Exception) {
        err(e.message ?: "replace_text failed")
    }

    fun replaceRegex(args: JsonObject): String = try {
        val file = resolve(args.str("path"))
        if (!file.exists() || !file.isFile) return err("File not found: ${args.str("path")}")
        val pattern = args.str("pattern").ifBlank { args.str("regex") }
        if (pattern.isBlank()) return err("pattern is required.")
        val replacement = args.str("replacement").ifBlank { args.str("replace") }
        val text = file.readText(Charsets.UTF_8)
        val result = Regex(pattern).replace(text, replacement)
        if (result == text) return err("Regex matched nothing.")
        checkWritable(result)?.let { return err(it) }
        backupFile(file)
        file.writeText(result, Charsets.UTF_8)
        ok("path" to rel(file), "changed" to true)
    } catch (e: Exception) {
        err(e.message ?: "replace_regex failed")
    }

    fun insertText(args: JsonObject): String = try {
        val file = resolve(args.str("path"))
        if (!file.exists() || !file.isFile) return err("File not found: ${args.str("path")}")
        val insert = args.str("text")
        val line = args.int("line", -1)
        val text = file.readText(Charsets.UTF_8)
        val result = if (line < 0) text + insert else {
            val lines = text.lines().toMutableList()
            lines.add(line.coerceIn(0, lines.size), insert)
            lines.joinToString("\n")
        }
        checkWritable(result)?.let { return err(it) }
        backupFile(file)
        file.writeText(result, Charsets.UTF_8)
        ok("path" to rel(file))
    } catch (e: Exception) {
        err(e.message ?: "insert_text failed")
    }

    fun deleteFile(args: JsonObject): String = try {
        val file = resolve(args.str("path"))
        if (!file.exists()) return err("File not found: ${args.str("path")}")
        // resolve() 返回 canonical 路径，必须与 canonical 的根比较；直接比 File 在
        // /sdcard 是符号链接的 ROM 上会判等失败，导致传空 path 删掉整个工作区。
        val filePath = file.toPath()
        if (filePath == root.canonicalFile.toPath()) return err("Cannot delete workspace root.")
        if (filePath == backupRoot.canonicalFile.toPath()) return err("Cannot delete the backup directory.")
        backupFile(file)
        val deleted = if (file.isDirectory) file.deleteRecursively() else file.delete()
        ok("path" to rel(file), "deleted" to deleted)
    } catch (e: Exception) {
        err(e.message ?: "delete_file failed")
    }

    // ---------------- 差异 ----------------

    /**
     * 查看差异：当前文件与备份（或显式 beforeContent）对比，输出 unified diff。
     *
     * 不传 backupId 时自动取该路径最近一次自动备份，方便"改完立刻自查"。
     * expectedContains / expectedNotContains / expectedRegex 用于轻量校验改动是否生效。
     */
    fun diffFile(args: JsonObject): String = try {
        val file = resolve(args.str("path"))
        if (!file.exists() || !file.isFile) return err("File not found: ${args.str("path")}")
        val after = file.readText(Charsets.UTF_8)
        val explicitId = args.str("backupId").ifBlank { args.str("name") }
        val beforeSource: String
        val before: String
        if (explicitId.isNotBlank()) {
            val backup = resolveBackup(explicitId)
            if (!backup.exists() || !backup.isFile) return err("Backup not found: $explicitId")
            beforeSource = "backup"
            before = backup.readText(Charsets.UTF_8)
        } else {
            val inline = args.str("beforeContent")
            if (inline.isNotEmpty()) {
                beforeSource = "beforeContent"
                before = inline
            } else {
                val latest = latestBackupOf(file)
                    ?: return err("backupId or beforeContent is required, and no backup was found for this path.")
                beforeSource = "latestBackup"
                before = latest.readText(Charsets.UTF_8)
            }
        }
        val contextLines = args.int("contextLines", 3).coerceIn(0, 20)
        val maxChars = args.int("maxChars", MAX_DIFF_CHARS).coerceIn(1000, 80_000)
        val expectedContains = args.str("expectedContains").ifEmpty { null }
        val expectedNotContains = args.str("expectedNotContains").ifEmpty { null }
        val expectedRegex = args.str("expectedRegex").ifEmpty { null }
        val regexOk = expectedRegex?.let { raw ->
            runCatching { Regex(raw, flagsOf(args.str("expectedRegexFlags"))).containsMatchIn(after) }.getOrNull()
        }
        ok(
            "path" to rel(file),
            "beforeSource" to beforeSource,
            "changed" to (before != after),
            "expectedContainsOk" to expectedContains?.let { after.contains(it) },
            "expectedNotContainsOk" to expectedNotContains?.let { !after.contains(it) },
            "expectedRegexOk" to regexOk,
            "diff" to unifiedDiff(before, after, contextLines, maxChars)
        )
    } catch (e: Exception) {
        err(e.message ?: "diff_file failed")
    }

    /** 极简 unified diff：公共前后缀裁剪后的单 hunk，足够模型判断"改没改对"。 */
    private fun unifiedDiff(before: String, after: String, contextLines: Int, maxChars: Int): String {
        if (before == after) return ""
        val beforeLines = before.lines()
        val afterLines = after.lines()
        var prefix = 0
        val minSize = minOf(beforeLines.size, afterLines.size)
        while (prefix < minSize && beforeLines[prefix] == afterLines[prefix]) prefix++
        var suffix = 0
        while (
            suffix < beforeLines.size - prefix &&
            suffix < afterLines.size - prefix &&
            beforeLines[beforeLines.lastIndex - suffix] == afterLines[afterLines.lastIndex - suffix]
        ) {
            suffix++
        }
        val beforeStart = (prefix - contextLines).coerceAtLeast(0)
        val afterStart = (prefix - contextLines).coerceAtLeast(0)
        val beforeEnd = (beforeLines.size - suffix + contextLines).coerceAtMost(beforeLines.size)
        val afterEnd = (afterLines.size - suffix + contextLines).coerceAtMost(afterLines.size)
        val changedBeforeStart = prefix
        val changedBeforeEnd = beforeLines.size - suffix
        val changedAfterStart = prefix
        val changedAfterEnd = afterLines.size - suffix
        val sb = StringBuilder()
        sb.append("--- before\n+++ after\n")
        sb.append("@@ -").append(beforeStart + 1).append(',')
            .append((beforeEnd - beforeStart).coerceAtLeast(0))
            .append(" +").append(afterStart + 1).append(',')
            .append((afterEnd - afterStart).coerceAtLeast(0)).append(" @@\n")
        for (i in beforeStart until changedBeforeStart) sb.append("  ").append(beforeLines[i]).append('\n')
        for (i in changedBeforeStart until changedBeforeEnd) sb.append("- ").append(beforeLines[i]).append('\n')
        for (i in changedAfterStart until changedAfterEnd) sb.append("+ ").append(afterLines[i]).append('\n')
        for (i in changedBeforeEnd until beforeEnd) sb.append("  ").append(beforeLines[i]).append('\n')
        return if (sb.length > maxChars) {
            sb.substring(0, maxChars) + "\n...<diff truncated>"
        } else {
            sb.toString()
        }
    }

    // ---------------- 备份 ----------------

    /** 手动打一个备份点，返回的 backupId 可直接传给 restore_backup / diff_file。 */
    fun createBackup(args: JsonObject): String = try {
        val file = resolve(args.str("path"))
        if (!file.exists() || !file.isFile) return err("File not found: ${args.str("path")}")
        val id = backupFile(file) ?: return err("Backup failed for ${rel(file)}.")
        ok("path" to rel(file), "backupId" to id)
    } catch (e: Exception) {
        err(e.message ?: "create_backup failed")
    }

    fun listBackups(args: JsonObject): String = try {
        val files = backupRoot.listFiles()?.filter { it.isFile }
            ?.sortedByDescending { it.lastModified() }
            ?.map { mapOf("name" to it.name, "size" to it.length(), "time" to it.lastModified()) }
            .orEmpty()
        ok("count" to files.size, "backups" to files)
    } catch (e: Exception) {
        err(e.message ?: "list_backups failed")
    }

    fun restoreBackup(args: JsonObject): String = try {
        val name = args.str("name").ifBlank { args.str("backupId") }
        if (name.isBlank()) return err("name is required.")
        val backup = resolveBackup(name)
        if (!backup.exists() || !backup.isFile) return err("Backup not found: $name")
        val targetPath = args.str("target")
        if (targetPath.isBlank()) return err("target is required: restore destination path.")
        val target = resolve(targetPath)
        target.parentFile?.mkdirs()
        backup.copyTo(target, overwrite = true)
        ok("restoredTo" to rel(target), "from" to name)
    } catch (e: Exception) {
        err(e.message ?: "restore_backup failed")
    }

    // ---------------- 书源（工作区文件工作流） ----------------

    /** 把工作区里的 JSON 解析成书源；缺 bookSourceUrl 视为无效文件。 */
    private fun readBookSource(file: File): BookSource? = runCatching {
        GSON.fromJson(file.readText(Charsets.UTF_8), BookSource::class.java)
    }.getOrNull()?.takeIf { it.bookSourceUrl.isNotBlank() }

    private fun bookSourcePathOf(source: BookSource): String =
        "book_sources/${safeName(source.bookSourceName.ifBlank { source.bookSourceUrl })}.json"

    /**
     * 创建书源 JSON 文件，只落盘不进数据库。
     *
     * 这是"工作区式书源开发"的起点：建文件 → 编辑 → 调试 → 应用，全程可回滚。
     */
    fun createBookSourceFile(args: JsonObject): String = try {
        val rawJson = args.str("sourceJson").ifBlank {
            val url = args.str("bookSourceUrl")
            if (url.isBlank()) return err("sourceJson or bookSourceUrl is required.")
            GSON.toJson(
                BookSource().apply {
                    bookSourceUrl = url
                    bookSourceName = args.str("bookSourceName").ifBlank { url }
                    bookSourceGroup = args.str("bookSourceGroup").takeIf { it.isNotBlank() }
                    searchUrl = args.str("searchUrl").takeIf { it.isNotBlank() }
                }
            )
        }
        val source = runCatching { GSON.fromJson(rawJson, BookSource::class.java) }.getOrNull()
            ?: return err("sourceJson is not a valid BookSource JSON.")
        if (source.bookSourceUrl.isBlank()) return err("bookSourceUrl must not be empty.")
        val json = GSON.toJson(source)
        checkWritable(json)?.let { return err(it) }
        val file = resolve(args.str("path").ifBlank { bookSourcePathOf(source) })
        backupFile(file)
        file.parentFile?.mkdirs()
        file.writeText(json, Charsets.UTF_8)
        ok(
            "path" to rel(file),
            "bookSourceUrl" to source.bookSourceUrl,
            "bookSourceName" to source.bookSourceName
        )
    } catch (e: Exception) {
        err(e.message ?: "create_book_source_file failed")
    }

    /** 把书源库里的现有书源导出成工作区 JSON 文件（注意方向：数据库 → 文件）。 */
    fun importBookSource(args: JsonObject): String = try {
        val url = args.str("bookSourceUrl")
        val searchKey = args.str("searchKey")
        if (url.isBlank() && searchKey.isBlank()) {
            return err("bookSourceUrl or searchKey is required.")
        }
        var source = if (url.isNotBlank()) appDb.bookSourceDao.getBookSource(url) else null
        if (source == null && searchKey.isNotBlank()) {
            // flowSearch 是 Flow，需要在协程里取第一条；工具本身在 IO 线程上执行。
            val hit = runBlocking { appDb.bookSourceDao.flowSearch(searchKey).first() }.firstOrNull()
            if (hit != null) source = appDb.bookSourceDao.getBookSource(hit.bookSourceUrl)
        }
        if (source == null) return err("Book source not found: ${url.ifBlank { searchKey }}")
        val json = GSON.toJson(source)
        checkWritable(json)?.let { return err(it) }
        val file = resolve(args.str("path").ifBlank { bookSourcePathOf(source) })
        backupFile(file)
        file.parentFile?.mkdirs()
        file.writeText(json, Charsets.UTF_8)
        ok(
            "path" to rel(file),
            "bookSourceUrl" to source.bookSourceUrl,
            "bookSourceName" to source.bookSourceName
        )
    } catch (e: Exception) {
        err(e.message ?: "import_book_source failed")
    }

    /**
     * 把工作区里的书源 JSON 写进书源库（方向：文件 → 数据库）。
     *
     * 覆盖已有书源前，先把库里的旧版本导出到 `book_sources/db_backups/`，
     * 这样误覆盖还能找回。
     */
    fun applyBookSource(args: JsonObject): String = try {
        val file = resolve(args.str("path"))
        if (!file.exists() || !file.isFile) return err("File not found: ${args.str("path")}")
        val source = readBookSource(file)
            ?: return err("Not a valid book source JSON (bookSourceUrl is required).")
        if (source.bookSourceName.isBlank()) return err("bookSourceName must not be empty.")
        val existing = appDb.bookSourceDao.getBookSource(source.bookSourceUrl)
        var databaseBackupPath: String? = null
        if (existing != null) {
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
            val backup = resolve("book_sources/db_backups/${safeName(source.bookSourceName)}_$stamp.json")
            backup.parentFile?.mkdirs()
            backup.writeText(GSON.toJson(existing), Charsets.UTF_8)
            databaseBackupPath = rel(backup)
        }
        appDb.bookSourceDao.insert(source)
        ok(
            "path" to rel(file),
            "saved" to true,
            "bookSourceUrl" to source.bookSourceUrl,
            "bookSourceName" to source.bookSourceName,
            "databaseBackupPath" to databaseBackupPath
        )
    } catch (e: Exception) {
        err(e.message ?: "apply_book_source failed")
    }

    /**
     * 用原生调试流程跑工作区里的书源。
     *
     * MD3 的 [Debug] 是 Session + Flow 模型（与 Archive 的 Callback 不同），
     * 调试期间 [Debug.hasActiveSession] 为 true；界面正在手动调试时这里直接失败，
     * 避免两边抢同一个全局调试状态。
     */
    fun debugBookSource(args: JsonObject): String = runBlocking {
        try {
            val file = resolve(args.str("path"))
            if (!file.exists() || !file.isFile) return@runBlocking err("File not found: ${args.str("path")}")
            val source = readBookSource(file)
                ?: return@runBlocking err("Not a valid book source JSON (bookSourceUrl is required).")
            if (Debug.hasActiveSession) {
                return@runBlocking err("A book source debug session is already running (yours or the UI's). Close it first.")
            }
            val key = args.str("key")
                .ifBlank { source.ruleSearch?.checkKeyWord.orEmpty() }
                .ifBlank { "我的" }
            val timeout = args.int("timeoutMs", 45_000).coerceIn(10_000, 90_000).toLong()
            val logs = ArrayList<String>()
            var completed = false
            val session = Debug.startDebug(this, source, key)
            try {
                withTimeoutOrNull(timeout) {
                    session.events.collect { event ->
                        logs += event.message
                        if (event.kind == Debug.EventKind.Completed) completed = true
                    }
                }
            } finally {
                session.cancel()
            }
            ok(
                "path" to rel(file),
                "bookSourceUrl" to source.bookSourceUrl,
                "key" to key,
                "finished" to completed,
                "success" to completed,
                "logs" to logs.takeLast(80)
            )
        } catch (e: Exception) {
            err(e.message ?: "debug_book_source failed")
        }
    }

    /**
     * 复制一份备份到 `.backups`，返回备份文件名（即 backupId）。
     *
     * 备份失败返回 null：写操作本身不因备份失败而中断，但 [createBackup] 会把它当错误上报。
     */
    private fun backupFile(file: File): String? = runCatching {
        if (!file.isFile) return@runCatching null
        val ts = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.getDefault()).format(Date())
        val safe = rel(file).replace('/', '_').replace('\\', '_')
        val target = File(backupRoot, "${ts}_$safe")
        file.copyTo(target, overwrite = true)
        pruneBackups(safe)
        target.name
    }.getOrNull()

    /** 按路径只保留最近 [MAX_BACKUPS_PER_FILE] 份，避免长期使用后 `.backups` 无限增长。 */
    private fun pruneBackups(safeSuffix: String) {
        runCatching {
            val olds = backupRoot.listFiles()
                ?.filter { it.isFile && it.name.endsWith("_$safeSuffix") }
                ?.sortedByDescending { it.lastModified() }
                ?: return@runCatching
            olds.drop(MAX_BACKUPS_PER_FILE).forEach { it.delete() }
        }
    }

    /** 找该路径最近一次备份，供 [diffFile] 在未显式指定 backupId 时使用。 */
    private fun latestBackupOf(file: File): File? = runCatching {
        val safe = rel(file).replace('/', '_').replace('\\', '_')
        backupRoot.listFiles()
            ?.filter { it.isFile && it.name.endsWith("_$safe") }
            ?.maxByOrNull { it.lastModified() }
    }.getOrNull()
}
