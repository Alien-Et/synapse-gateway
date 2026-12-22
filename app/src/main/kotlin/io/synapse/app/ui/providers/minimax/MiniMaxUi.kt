package io.synapse.app.ui.providers.minimax

import io.synapse.app.R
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
 * `AccountStatus.credits` 只有一个数字、没有单位字段，MiniMax 的两种额度形态共用它，
 * 界面按 `detail` 的前缀区分：
 *
 * - **Coding Plan 订阅**（查得到 `model_remains`）：`credits` 是各模型里最紧张的剩余百分比，
 *   界面显示「剩余 xx%」，明细在 detail 里逐模型列出；
 * - **积分兜底**（没订阅：两条 `remains` 接口都查不到，改用 `credit/details` 积分明细）：
 *   `credits` 是积分数量，`detail` 是「积分 4399 / 4400」这种，界面必须显示「剩余 N 积分」。
 *   **不能统一拼「%」**——否则 4399 积分会被显示成「剩余 4399%」。
 */
object MiniMaxUi : ProviderUi {

    override val id: String = MiniMaxProvider.ID

    override val iconRes: Int = R.drawable.ic_provider_minimax

    /** 积分兜底时 `detail` 的固定前缀，见 [io.synapse.core.provider.minimax.MiniMaxProvider.creditInfo]。 */
    private const val POINTS_DETAIL_PREFIX = "积分"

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
        // 积分兜底时 detail 是「积分 4399 / 4400」（MiniMaxProvider.creditInfo 拼的固定前缀），
        // 订阅时是「模型名 剩余 xx%」——据此区分 credits 的数字是积分数量还是剩余百分比。
        val pointsCredit = status.detail.startsWith(POINTS_DETAIL_PREFIX)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionCard {
                SectionLabel("额度")
                if (status.creditsKnown) {
                    Text(
                        text = if (pointsCredit) {
                            "剩余 ${status.credits} 积分"
                        } else {
                            "剩余 ${status.credits}%"
                        },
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
                    text = if (pointsCredit) {
                        "当前账号没有 Coding Plan 订阅，余额取自账号积分。"
                    } else {
                        "余额取各模型里最紧张的那个百分比；每个模型的剩余明细见上面一行。"
                    },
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
