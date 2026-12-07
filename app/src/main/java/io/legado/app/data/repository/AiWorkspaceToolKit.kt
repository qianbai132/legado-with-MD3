package io.legado.app.data.repository

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import io.legado.app.ui.ai.chat.AiWorkspaceFiles
import io.legado.app.utils.GSON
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

    private fun rel(file: File): String = runCatching {
        root.canonicalFile.toPath().relativize(file.canonicalFile.toPath()).toString().replace('\\', '/')
    }.getOrElse { file.name }

    private fun JsonObject.str(name: String): String =
        get(name)?.takeIf { !it.isJsonNull }?.asString.orEmpty()

    private fun JsonObject.int(name: String, def: Int): Int =
        runCatching { get(name)?.takeIf { !it.isJsonNull }?.asInt }.getOrNull() ?: def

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
        if (file.exists()) backupFile(file)
        file.parentFile?.mkdirs()
        file.writeText(content, Charsets.UTF_8)
        ok("path" to rel(file), "bytes" to content.toByteArray(Charsets.UTF_8).size)
    } catch (e: Exception) {
        err(e.message ?: "write_file failed")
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
        backupFile(file)
        file.writeText(result, Charsets.UTF_8)
        ok("path" to rel(file))
    } catch (e: Exception) {
        err(e.message ?: "insert_text failed")
    }

    fun deleteFile(args: JsonObject): String = try {
        val file = resolve(args.str("path"))
        if (!file.exists()) return err("File not found: ${args.str("path")}")
        if (file == root) return err("Cannot delete workspace root.")
        backupFile(file)
        val deleted = if (file.isDirectory) file.deleteRecursively() else file.delete()
        ok("path" to rel(file), "deleted" to deleted)
    } catch (e: Exception) {
        err(e.message ?: "delete_file failed")
    }

    // ---------------- 备份 ----------------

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
        val backup = File(backupRoot, name)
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

    private fun backupFile(file: File) {
        runCatching {
            if (!file.isFile) return@runCatching
            val ts = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.getDefault()).format(Date())
            val safe = rel(file).replace('/', '_').replace('\\', '_')
            file.copyTo(File(backupRoot, "${ts}_${safe}"), overwrite = true)
        }
    }
}
