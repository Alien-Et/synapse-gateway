package io.synapse.app.ui.providers.qoder

import io.synapse.app.R
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.google.gson.JsonObject
import io.synapse.app.ui.ChoiceChip
import io.synapse.app.ui.OutlineActionButton
import io.synapse.app.ui.SectionCard
import io.synapse.app.ui.SectionLabel
import io.synapse.app.ui.providers.ProviderUi
import io.synapse.app.ui.providers.ProviderUiActions
import io.synapse.core.pool.AccountStatus
import io.synapse.core.provider.ACTION_CHECKIN
import io.synapse.core.provider.qoder.QoderProvider

/**
 * Qoder（国内站）供应商的界面。
 *
 * ## 登录只有一个入口
 *
 * 只做国内站：国际站 `qoder.com` 在部分国内网络被解析到 `28.0.0.0/8`，
 * TLS 根本建不起来，放一个必然打不开的入口没有意义。
 *
 * ## 额度要按池展示
 *
 * Qoder 分三轮花额度（套餐 / 附加 / 团队共享），主数字只给「已连接」，
 * 具体每个池用多少放在 detail 里逐条列。把三个池加成一个数字会让用户
 * 误以为「套餐用完了账号就不能用了」——实际上附加额度还在就还能跑。
 *
 * ## 签到是「领奖励活动」
 *
 * 老的每日签到接口上游已经停了（只回 `DISABLED`）。现在的签到实际是
 * 「活动列表里有可领的奖励就领」，所以按钮文案写「领取奖励」而不是「签到」，
 * 免得用户对着「今日已签到」以为功能坏了。
 */
object QoderUi : ProviderUi {

    override val id: String = QoderProvider.ID

    override val iconRes: Int = R.drawable.ic_provider_qoder

    override fun description(): String =
        "Qoder（国内站）/ 设备流登录 / agent 对话 / COSY 签名 / 奖励活动领取"

    @Composable
    override fun Icon(modifier: Modifier) {
        Icon(
            Icons.Filled.Terminal,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = modifier,
        )
    }

    @Composable
    override fun LoginEntry(accounts: List<AccountStatus>, actions: ProviderUiActions) {
        var showManual by rememberSaveable { mutableStateOf(false) }
        var manualText by remember { mutableStateOf("") }

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionCard(enterIndex = 0) {
                SectionLabel("Qoder 账号登录")
                Text(
                    text = "点下面的按钮打开 Qoder 授权页，在里面登录并同意授权；回到 App 后会自动" +
                        "完成换取凭证并加入账号池（通常 3~10 秒）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    onClick = { actions.onDeviceLogin(id, "") },
                ) {
                    Text("打开 Qoder 授权页")
                }
                Text(
                    text = "只支持国内站（qoder.cn）。国际站 qoder.com 在部分网络下连不上，" +
                        "所以没有做那个入口。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "当前账号数：${accounts.size}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            SectionCard(enterIndex = 1) {
                OutlineActionButton(
                    text = if (showManual) "收起手动导入" else "手动粘贴凭证（备用）",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { showManual = !showManual },
                )
                if (showManual) {
                    OutlinedTextField(
                        value = manualText,
                        onValueChange = { manualText = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("凭证") },
                        supportingText = {
                            Text(
                                "两种写法都行：完整凭证 JSON（从另一台设备导出），" +
                                    "或简写 `uid|accessToken|machineId`（machineId 可省，会随机生成）。",
                                style = MaterialTheme.typography.labelSmall,
                            )
                        },
                        minLines = 3,
                        maxLines = 6,
                    )
                    OutlineActionButton(
                        text = "导入",
                        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                        onClick = {
                            val raw = manualText.trim()
                            if (raw.isEmpty()) {
                                actions.onNotice("请先粘贴凭证")
                            } else {
                                actions.onImport(id, raw)
                                manualText = ""
                                showManual = false
                            }
                        },
                    )
                }
            }
        }
    }

    @Composable
    override fun AccountExtra(status: AccountStatus, actions: ProviderUiActions) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionCard {
                SectionLabel("额度")
                Text(
                    text = if (status.creditsKnown) "已连接" else "—",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = if (status.creditsKnown) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                if (status.detail.isNotEmpty()) {
                    Text(
                        text = status.detail,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = "Qoder 的额度按池分三轮花：套餐额度 → 附加额度 → 团队共享额度。" +
                        "只有三个池同时用完，这个账号才算没额度。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            SectionCard {
                SectionLabel("奖励活动")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ChoiceChip("领取奖励", false) {
                        actions.onAction(id, status.uid, ACTION_CHECKIN, JsonObject())
                    }
                }
                Text(
                    text = "Qoder 的旧每日签到接口上游已停用，现在的「签到」是领活动列表里的奖励。" +
                        "没有可领的奖励时点一下不会产生任何写操作。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
