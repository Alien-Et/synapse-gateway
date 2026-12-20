package io.synapse.app.ui.providers.minimax

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.synapse.app.ui.SectionCard
import io.synapse.app.ui.SectionLabel
import io.synapse.app.ui.providers.ProviderUi
import io.synapse.app.ui.providers.ProviderUiActions
import io.synapse.core.pool.AccountStatus
import io.synapse.core.provider.ACTION_CHECKIN
import io.synapse.core.provider.minimax.MiniMaxProvider

/**
 * MiniMax（Coding Plan）供应商的界面。
 *
 * ## 登录
 *
 * MiniMax 自己的 OAuth 设备流：点按钮 → 浏览器打开授权页 → 输入授权码（已复制到剪贴板）
 * → 回到 App 自动完成。授权码同时显示在通知栏，切到浏览器也能看到。
 *
 * ## 额度
 *
 * Coding Plan 是**按模型计的剩余百分比**（上游 `model_remains`），所以余额显示的是
 * 各模型里最紧张的那个百分比，明细在 detail 里逐模型列出。
 */
object MiniMaxUi : ProviderUi {

    override val id: String = MiniMaxProvider.ID

    override fun description() = "Coding Plan 订阅额度 / MiniMax-M3 系列 / 每日签到"

    @Composable
    override fun Icon(modifier: Modifier) {
        Icon(
            Icons.Filled.AutoAwesome,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = modifier,
        )
    }

    @Composable
    override fun LoginEntry(accounts: List<AccountStatus>, actions: ProviderUiActions) {
        SectionCard(enterIndex = 0) {
            SectionLabel("登录")
            Button(
                shape = MaterialTheme.shapes.medium,
                onClick = { actions.onDeviceLogin(id, "") },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("打开 MiniMax 授权页")
            }
            Text(
                text = "点开后浏览器会打开授权页并显示一个授权码：授权码已复制到剪贴板，" +
                    "通知栏也能看到。确认后回到 App 即可。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    @Composable
    override fun AccountExtra(status: AccountStatus, actions: ProviderUiActions) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionCard {
                SectionLabel("额度")
                if (status.creditsKnown) {
                    Text(
                        text = "剩余 ${status.credits}%",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (status.credits <= 0) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                    )
                } else {
                    Text(
                        text = "—",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (status.detail.isNotEmpty()) {
                    Text(
                        text = status.detail,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = "余额取各模型里最紧张的那个百分比；每个模型的剩余明细见上面一行。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            SectionCard {
                SectionLabel("每日签到")
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        shape = MaterialTheme.shapes.medium,
                        onClick = {
                            actions.onAction(id, status.uid, ACTION_CHECKIN, com.google.gson.JsonObject())
                        },
                    ) {
                        Text("立即签到")
                    }
                }
                Text(
                    text = "签到走 MiniMax Code 的签名账号接口，会先读七天面板，只有今天可领才发领取请求。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
