package io.synapse.app.ui.providers.doubaowork

import io.synapse.app.R
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Work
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
import io.synapse.app.ui.OutlineActionButton
import io.synapse.app.ui.SectionCard
import io.synapse.app.ui.SectionLabel
import io.synapse.app.ui.providers.ProviderUi
import io.synapse.app.ui.providers.ProviderUiActions
import io.synapse.core.pool.AccountStatus
import io.synapse.core.provider.doubaowork.DoubaoWorkProvider

/**
 * 豆包工作供应商的界面。
 *
 * ## 登录走内嵌 WebView
 *
 * 豆包是纯 Cookie 会话，没有回调地址。点按钮开全屏网页，用户在里面登录，
 * 攒到会话 Cookie 后自动关闭并导入。
 *
 * ## 额度显示的是「窗口剩余」而不是单一余额
 *
 * 豆包的额度按窗口切分（订阅额度 / 活动赠送 / 赠金卡），每块单独计时重置。
 * 把它们加成一个数字会误导用户，所以 detail 里逐块列出，主数字取总计。
 *
 * ## 没有签到按钮
 *
 * 签到只能在电脑客户端完成，网页接口会返回 `710010702` 拒绝。
 * 界面只显示「今日可签到 / 已签到」，不提供代签按钮 —— 放一个必然失败的按钮
 * 比没有按钮更糟。
 */
object DoubaoWorkUi : ProviderUi {

    override val id: String = DoubaoWorkProvider.ID

    override val iconRes: Int = R.drawable.ic_provider_doubaowork

    override fun description(): String =
        "豆包网页工作台 / 办公模式全模型 / 支持工具调用与图片 / 只读签到状态"

    @Composable
    override fun Icon(modifier: Modifier) {
        Icon(
            Icons.Filled.Work,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = modifier,
        )
    }

    @Composable
    override fun LoginEntry(accounts: List<AccountStatus>, actions: ProviderUiActions) {
        var showWebLogin by rememberSaveable { mutableStateOf(false) }
        var showManual by rememberSaveable { mutableStateOf(false) }
        var cookieText by remember { mutableStateOf("") }

        if (showWebLogin) {
            DoubaoWorkLoginDialog(
                onCookie = { cookie ->
                    showWebLogin = false
                    actions.onImport(DoubaoWorkProvider.ID, cookie)
                    actions.onNotice("豆包工作登录成功")
                },
                onDismiss = { showWebLogin = false },
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionCard(enterIndex = 0) {
                SectionLabel("豆包账号登录")
                Text(
                    text = "点下面的按钮打开豆包网页，在网页里完成登录。登录成功后会自动回到智能中枢，" +
                        "并同步办公模式的模型列表。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    onClick = { showWebLogin = true },
                ) {
                    Text("打开豆包登录页")
                }
                Text(
                    text = "这是「豆包工作」（www.doubao.com 网页工作台），与「豆包APP」是两套独立通道：" +
                        "账号、模型、额度都不通用。",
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
                    text = if (showManual) "收起手动导入" else "手动粘贴 Cookie（备用）",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { showManual = !showManual },
                )
                if (showManual) {
                    OutlinedTextField(
                        value = cookieText,
                        onValueChange = { cookieText = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Cookie") },
                        supportingText = {
                            Text(
                                "从浏览器开发者工具复制整串 Cookie；必须包含 sessionid 或 sessionid_ss。" +
                                    "导入时会真的打一次上游校验，不能用会当场报错。",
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
                            val raw = cookieText.trim()
                            if (raw.isEmpty()) {
                                actions.onNotice("请先粘贴 Cookie")
                            } else {
                                actions.onImport(DoubaoWorkProvider.ID, raw)
                                cookieText = ""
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
        SectionCard {
            SectionLabel("额度与签到")
            if (status.creditsKnown) {
                Text(
                    text = if (status.memberLevel.isNotEmpty()) status.memberLevel else "已连接",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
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
                text = "豆包的额度按窗口切分（订阅 / 活动赠送 / 赠金卡），各自独立重置，" +
                    "所以这里逐块列出而不是合成一个数字。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "签到只能在豆包电脑版完成，网页接口会被服务端拒绝，这里只显示状态不代签。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
