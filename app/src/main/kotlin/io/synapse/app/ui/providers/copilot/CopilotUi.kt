package io.synapse.app.ui.providers.copilot

import io.synapse.app.R
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Code
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import io.synapse.core.provider.copilot.CopilotProvider

/**
 * GitHub Copilot 供应商的界面。
 *
 * ## 登录
 *
 * GitHub 官方 OAuth 设备流：点按钮 → 浏览器打开 `github.com/login/device` →
 * 输入授权码（已复制到剪贴板，通知栏也会显示）→ 回到 App 自动完成。
 *
 * ## 额度
 *
 * 展示高级请求（premium requests）剩余量与重置日期；chat / completions 百分比在 detail 里。
 */
object CopilotUi : ProviderUi {

    override val id: String = CopilotProvider.ID

    override val iconRes: Int = R.drawable.ic_provider_copilot

    override fun description() = "GitHub 官方设备流登录 / GPT・Claude・Gemini 多模型"

    @Composable
    override fun Icon(modifier: Modifier) {
        Icon(
            Icons.Filled.Code,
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
                Text("打开 GitHub 授权页")
            }
            Text(
                text = "点开后浏览器会打开 GitHub 授权页并显示一个授权码：授权码已复制到剪贴板，" +
                    "通知栏也能看到。确认后回到 App 即可，网关会自动取回凭证。",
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
                        text = "${status.credits}",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold,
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
            }
        }
    }
}
