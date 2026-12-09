package io.legado.app.ui.config.ai

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.legado.app.R
import io.legado.app.ui.ai.chat.AiWorkspaceFiles
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.widget.components.button.series.MediumTonalButton
import io.legado.app.ui.widget.components.text.AppText
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * AI 设置里的「Agent 工作区 / 文件沙箱」。
 *
 * 这是 AI 智能体真正读写的文件夹：AI 通过文件工具（write_file / replace_text /
 * insert_text / delete_file 等）在 [AiWorkspaceFiles.exportDir]/ai_files 下创建和编辑文件，
 * 每次改动前自动备份到同目录的 .backups。这里把沙箱、备份、导出三个目录都呈现出来，
 * 文本文件以文本预览，图片以图片预览（不再把二进制当 UTF-8 读成乱码）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AiAgentWorkspaceSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val exportDir = AiWorkspaceFiles.exportDir
    val sandboxRoot = File(exportDir, "ai_files")
    val backupRoot = File(sandboxRoot, ".backups")

    var browsingDir by remember { mutableStateOf(sandboxRoot) }
    var previewFile by remember { mutableStateOf<File?>(null) }
    // 预览内容：文本 / 图片 Bitmap / null（二进制无法预览）
    var previewText by remember { mutableStateOf<String?>(null) }
    var previewBitmap by remember { mutableStateOf<android.graphics.Bitmap?>(null) }

    fun refreshList(): List<File> {
        browsingDir.mkdirs()
        return browsingDir.listFiles()
            ?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase(Locale.ROOT) }))
            .orEmpty()
    }
    var files by remember(browsingDir) { mutableStateOf(refreshList()) }

    val imageExts = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp")

    fun openPreview(file: File) {
        previewFile = file
        previewBitmap = null
        previewText = null
        val ext = file.extension.lowercase(Locale.ROOT)
        if (ext in imageExts) {
            previewBitmap = runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
        } else {
            // 仅对疑似文本文件按 UTF-8 解码；二进制可能解出乱码，交给上层判定。
            val bytes = runCatching { file.readBytes() }.getOrNull()
            if (bytes != null && bytes.size <= 2_000_000 &&
                !bytes.contains(0.toByte())
            ) {
                previewText = String(bytes, Charsets.UTF_8).take(8000)
            }
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.FolderOpen,
                    contentDescription = null,
                    tint = LegadoTheme.colorScheme.primary,
                )
                Spacer(Modifier.padding(horizontal = 4.dp))
                AppText(
                    text = context.getString(R.string.ai_agent_workspace_title),
                    style = LegadoTheme.typography.titleMediumEmphasized,
                    modifier = Modifier.weight(1f),
                )
            }
            AppText(
                text = context.getString(R.string.ai_agent_workspace_desc2),
                style = LegadoTheme.typography.bodySmall,
                color = LegadoTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 6.dp),
            )
            AppText(
                text = browsingDir.absolutePath,
                style = LegadoTheme.typography.labelSmall,
                color = LegadoTheme.colorScheme.primary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MediumTonalButton(
                    onClick = {
                        browsingDir = sandboxRoot
                        files = refreshList()
                        previewFile = null
                    },
                    text = context.getString(R.string.ai_agent_workspace_sandbox),
                )
                MediumTonalButton(
                    onClick = {
                        browsingDir = backupRoot
                        files = refreshList()
                        previewFile = null
                    },
                    text = context.getString(R.string.ai_agent_workspace_backups),
                )
                MediumTonalButton(
                    onClick = {
                        browsingDir = exportDir
                        files = refreshList()
                        previewFile = null
                    },
                    text = context.getString(R.string.ai_agent_workspace_exports),
                )
            }
            Spacer(Modifier.height(8.dp))

            previewFile?.let { file ->
                AppText(
                    text = file.name,
                    style = LegadoTheme.typography.titleSmallEmphasized,
                )
                when {
                    previewBitmap != null -> {
                        AppText(
                            text = context.getString(R.string.ai_agent_workspace_image),
                            style = LegadoTheme.typography.labelMedium,
                            color = LegadoTheme.colorScheme.onSurfaceVariant,
                        )
                        Image(
                            bitmap = previewBitmap!!.asImageBitmap(),
                            contentDescription = file.name,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 320.dp)
                                .clip(RoundedCornerShape(12.dp)),
                            contentScale = ContentScale.Fit,
                        )
                    }
                    previewText != null -> {
                        AppText(
                            text = previewText!!,
                            style = LegadoTheme.typography.bodySmall,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 320.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .padding(8.dp),
                        )
                    }
                    else -> {
                        AppText(
                            text = context.getString(R.string.ai_agent_workspace_binary),
                            style = LegadoTheme.typography.bodySmall,
                            color = LegadoTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                MediumTonalButton(
                    onClick = { previewFile = null; previewText = null; previewBitmap = null },
                    text = context.getString(R.string.ai_agent_workspace_back),
                )
                Spacer(Modifier.height(8.dp))
            }

            if (previewFile == null) {
                if (files.isEmpty()) {
                    AppText(
                        text = context.getString(R.string.ai_agent_workspace_empty),
                        style = LegadoTheme.typography.bodyMedium,
                        color = LegadoTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 24.dp),
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 420.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        items(files, key = { it.absolutePath }) { file ->
                            val time = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
                                .format(Date(file.lastModified()))
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable {
                                        if (file.isDirectory) {
                                            browsingDir = file
                                            files = refreshList()
                                        } else {
                                            openPreview(file)
                                        }
                                    }
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                            ) {
                                AppText(
                                    text = file.name,
                                    style = LegadoTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                AppText(
                                    text = time + (if (file.isFile) " · ${file.length()} B" else ""),
                                    style = LegadoTheme.typography.labelSmall,
                                    color = LegadoTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}
