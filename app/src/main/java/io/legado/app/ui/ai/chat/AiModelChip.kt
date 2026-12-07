package io.legado.app.ui.ai.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.legado.app.R
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.widget.components.button.series.MediumTonalButton
import io.legado.app.ui.widget.components.card.NormalCard
import io.legado.app.ui.widget.components.modalBottomSheet.AppModalBottomSheet
import io.legado.app.ui.widget.components.text.AppText
import kotlinx.collections.immutable.ImmutableList

/**
 * 顶栏可见的模型切换 chip（参照阅读Archive）。
 * 直接显示当前实际选中的模型名，点击弹出列表一键切换，解决"模型切换藏太深、点了像没反应"的问题。
 */
@Composable
fun AiModelChip(
    models: ImmutableList<AiModelOptionUi>,
    currentModelId: String?,
    enabled: Boolean = true,
    onSelectModel: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    val current = models.firstOrNull { it.id == currentModelId }
    val label = current?.displayName
        ?: currentModelId?.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.ai_select_model)

    MediumTonalButton(
        onClick = { if (models.isNotEmpty()) expanded = true },
        enabled = enabled,
        icon = Icons.Default.AutoAwesome,
        text = label,
        contentDescription = stringResource(R.string.ai_switch_model),
        modifier = modifier,
    )

    AppModalBottomSheet(
        show = expanded,
        onDismissRequest = { expanded = false },
        title = stringResource(R.string.ai_switch_model),
        animateContentSize = false,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 480.dp)
                .verticalScroll(rememberScrollState())
        ) {
            if (models.isEmpty()) {
                AppText(
                    text = stringResource(R.string.ai_model_empty_hint),
                    style = LegadoTheme.typography.bodyMedium,
                    color = LegadoTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 16.dp),
                )
            }
            models.forEach { model ->
                val selected = model.id == currentModelId
                NormalCard(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                    onClick = {
                        onSelectModel(model.id)
                        expanded = false
                    },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            AppText(
                                text = model.displayName,
                                style = LegadoTheme.typography.bodyLarge,
                                fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
                                color = if (selected) LegadoTheme.colorScheme.primary
                                else LegadoTheme.colorScheme.onSurface,
                            )
                            if (model.providerName.isNotBlank()) {
                                AppText(
                                    text = model.providerName,
                                    style = LegadoTheme.typography.bodySmall,
                                    color = LegadoTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        if (selected) {
                            Spacer(Modifier.width(8.dp))
                            Icon(
                                Icons.Default.Check,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = LegadoTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}
