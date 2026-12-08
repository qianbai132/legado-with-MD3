package io.legado.app.ui.config.ai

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
 * AI 设置里的「Agent 工作区 / 沙箱文件夹」。
 *
 * 阅读 Archive 的做法：工作区不是聊天框里的装饰，而是这个 agent 真正读写的文件夹。
 * 这里直接展示 agent 工具（write_file / read_file 等）使用的沙箱根目录
 * [AiWorkspaceFiles.exportDir]/ai_files，以及产物导出的 .md 文件，可点开查看文本。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AiAgentWorkspaceSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val exportDir = AiWorkspaceFiles.exportDir
    val sandboxRoot = File(exportDir, "ai_files")

    var browsingDir by remember { mutableStateOf(sandboxRoot) }
    var previewFile by remember { mutableStateOf<File?>(null) }
    var previewText by remember { mutableStateOf<String?>(null) }

    fun refreshList(): List<File> {
        browsingDir.mkdirs()
        return browsingDir.listFiles()
            ?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase(Locale.ROOT) }))
            .orEmpty()
    }
    var files by remember(browsingDir) { mutableStateOf(refreshList()) }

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
                text = context.getString(R.string.ai_agent_workspace_desc),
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
                AppText(
                    text = previewText ?: context.getString(R.string.ai_agent_workspace_no_content),
                    style = LegadoTheme.typography.bodySmall,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .padding(8.dp),
                )
                Spacer(Modifier.height(8.dp))
                MediumTonalButton(
                    onClick = { previewFile = null; previewText = null },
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
                                            previewFile = file
                                            previewText = runCatching {
                                                file.readText(Charsets.UTF_8).take(8000)
                                            }.getOrNull()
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
