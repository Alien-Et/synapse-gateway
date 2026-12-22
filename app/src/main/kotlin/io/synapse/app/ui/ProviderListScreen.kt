package io.synapse.app.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.synapse.app.ui.providers.ProviderUiRegistry
import io.synapse.app.ui.theme.ProviderIconStyle

/**
 * 供应商列表：每个供应商一张卡片（图标、说明、账号统计、启用开关），点进详情。
 *
 * 页面本身不认识任何具体供应商——图标与说明都由各自的 [ProviderUi] 组件提供。
 */
@Composable
fun ProviderListScreen(
    state: AppUiState,
    onOpen: (String) -> Unit,
    onAddCustom: () -> Unit,
) {
    PageScaffold(
        title = "供应商",
        subtitle = "共 ${state.providers.size} 个",
        actions = {
            Icon(
                Icons.Filled.Add,
                contentDescription = "添加自定义供应商",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.clickable(onClick = onAddCustom).padding(6.dp),
            )
        },
    ) {
        if (state.providers.isEmpty()) {
            SectionCard {
                EmptyHint(
                    title = "还没有供应商",
                    message = "内置供应商会在启动时自动登记；自定义供应商可点右上角「+」添加。",
                    actionLabel = "添加自定义供应商",
                    onAction = onAddCustom,
                )
            }
            return@PageScaffold
        }
        // 图标底色渐变整页只建一次，不随每张卡片重建
        val primaryContainer = MaterialTheme.colorScheme.primaryContainer
        val secondaryContainer = MaterialTheme.colorScheme.secondaryContainer
        val iconBrush = remember(primaryContainer, secondaryContainer) {
            Brush.linearGradient(listOf(primaryContainer, secondaryContainer))
        }
        val iconStyle = state.providerIconStyle
        val monochromeTint = MaterialTheme.colorScheme.onSurface
        for ((index, provider) in state.providers.withIndex()) {
            val ui = remember(provider.id) { ProviderUiRegistry.of(provider.id) }
            // enterIndex 交给 SectionCard 自己做错峰入场（不要叠两次 staggeredAppear，延迟会叠加）
            SectionCard(
                enterIndex = index,
                pressable = true,
                modifier = Modifier.clickable { onOpen(provider.id) },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    // 图标框：按外观设置里的底框样式渲染（白色圆角底框 / 渐变底框 / 无底框）
                    val iconBoxModifier = when (iconStyle) {
                        ProviderIconStyle.White -> Modifier
                            .size(48.dp)
                            .clip(MaterialTheme.shapes.medium)
                            .background(Color.White)
                            .border(
                                1.dp,
                                MaterialTheme.colorScheme.outlineVariant,
                                MaterialTheme.shapes.medium,
                            )
                        ProviderIconStyle.Gradient -> Modifier
                            .size(48.dp)
                            .clip(MaterialTheme.shapes.medium)
                            .background(iconBrush)
                        ProviderIconStyle.None -> Modifier.size(48.dp)
                    }
                    Box(modifier = iconBoxModifier, contentAlignment = Alignment.Center) {
                        val iconRes = ui?.iconRes
                        if (iconRes != null) {
                            // 单色图标（ChatGPT / Cline）：白底保持原色；渐变 / 无底框时染成前景色
                            // （深色主题自动反白），否则黑色图标会和暗底糊在一起。
                            val colorFilter = if (ui.iconMonochrome && iconStyle != ProviderIconStyle.White) {
                                ColorFilter.tint(monochromeTint)
                            } else {
                                null
                            }
                            Image(
                                painter = painterResource(iconRes),
                                contentDescription = null,
                                modifier = Modifier.size(28.dp),
                                colorFilter = colorFilter,
                            )
                        } else {
                            // 自定义供应商等没有专属图标的，回退到各自 Icon() 画的 Material 图标
                            ui?.Icon(Modifier.size(28.dp))
                        }
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            text = provider.displayName,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = ui?.description() ?: provider.id,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        // 账号统计胶囊
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            AccountBadge(
                                text = "账号 ${provider.accountCount}",
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                textColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (provider.usableCount > 0) {
                                AccountBadge(
                                    text = "可用 ${provider.usableCount}",
                                    color = MaterialTheme.colorScheme.tertiaryContainer,
                                    textColor = MaterialTheme.colorScheme.onTertiaryContainer,
                                )
                            } else if (provider.accountCount > 0) {
                                // 有账号但一个都用不了才叫「不可用」；一个账号都没添加是正常状态，不该报红
                                AccountBadge(
                                    text = "不可用",
                                    color = MaterialTheme.colorScheme.errorContainer,
                                    textColor = MaterialTheme.colorScheme.onErrorContainer,
                                )
                            }
                        }
                    }
                    Icon(
                        Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
    }
}

@Composable
private fun AccountBadge(text: String, color: androidx.compose.ui.graphics.Color, textColor: androidx.compose.ui.graphics.Color) {
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(color)
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(text, style = MaterialTheme.typography.labelSmall, color = textColor)
    }
}
