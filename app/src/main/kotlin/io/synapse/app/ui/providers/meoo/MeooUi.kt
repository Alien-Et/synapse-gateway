@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package io.synapse.app.ui.providers.meoo

import io.synapse.app.R
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Memory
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
import androidx.compose.ui.unit.dp
import com.google.gson.JsonObject
import io.synapse.app.ui.ChoiceChip
import io.synapse.app.ui.OutlineActionButton
import io.synapse.app.ui.SectionCard
import io.synapse.app.ui.SectionLabel
import io.synapse.app.ui.providers.ProviderUi
import io.synapse.app.ui.providers.ProviderUiActions
import io.synapse.core.gateway.ProviderSettings
import io.synapse.core.pool.AccountStatus
import io.synapse.core.provider.ACTION_CHECKIN
import io.synapse.core.provider.meoo.MeooProvider

/**
 * 秒悟供应商的界面。
 *
 * ## 登录
 *
 * 直接打开阿里云官方 SSO 页面，在应用内 WebView 里完成手机号 / 验证码登录。
 * 不再由 App 代发短信、拼风控字段或维护原生/隐藏 WebView 两套会话；
 * 登录成功后由官方回调种下 meoo 会话 Cookie，再交回智能中枢保存。
 *
 * ## 线路
 *
 * 用户选择，存 provider options：
 * - **侧问（btw）**：`POST /api/agent/btw`，不扣积分、秒回，适合日常问答；
 * - **完整 Agent（start）**：`/api/agent/query` + `POST /api/agent/start`，会真跑 Agent 任务、
 *   能改项目文件，按用量扣积分、响应较慢。
 */
object MeooUi : ProviderUi {

    override val id: String = MeooProvider.ID

    override val iconRes: Int = R.drawable.ic_provider_meoo

    override fun description(): String =
        "阿里云账号登录 / 侧问・完整 Agent 双线路 / 每日签到积分"

    @Composable
    override fun Icon(modifier: Modifier) {
        Icon(
            Icons.Filled.Memory,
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
            MeooLoginDialog(
                onCookie = { cookie ->
                    showWebLogin = false
                    actions.onImport(MeooProvider.ID, cookie)
                    actions.onNotice("秒悟登录成功")
                },
                onDismiss = { showWebLogin = false },
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionCard(enterIndex = 0) {
                SectionLabel("阿里云账号登录")
                Text(
                    text = "点下面的按钮打开阿里云官方登录页，直接在网页里完成手机号 / 验证码登录。登录成功后会自动回到智能中枢；不再由 App 代发短信或自行拼风控字段。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { showWebLogin = true },
                ) {
                    Text("打开秒悟登录页")
                }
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
                                "从浏览器开发者工具复制整串 Cookie；必须包含 oneday_sid。",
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
                                actions.onImport(MeooProvider.ID, raw)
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
    override fun SettingsSection(settings: ProviderSettings, onUpdate: (ProviderSettings) -> Unit) {
        // 本地镜像：点击先反转本地状态立即刷新，再异步落库（与豆包/CodeBuddy 同一做法）
        var currentLine by remember(settings.options) {
            mutableStateOf(
                settings.options["line"].orEmpty().ifEmpty { MeooProvider.LINE_BTW },
            )
        }

        fun applyLine(line: String) {
            if (currentLine == line) return
            currentLine = line
            onUpdate(settings.copy(options = settings.options + ("line" to line)))
        }

        SectionCard {
            SectionLabel("对话线路")
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ChoiceChip(
                    text = "侧问（推荐）",
                    selected = currentLine == MeooProvider.LINE_BTW,
                ) { applyLine(MeooProvider.LINE_BTW) }
                ChoiceChip(
                    text = "完整 Agent",
                    selected = currentLine == MeooProvider.LINE_START,
                ) { applyLine(MeooProvider.LINE_START) }
            }
            Text(
                text = if (currentLine == MeooProvider.LINE_START) {
                    "完整 Agent：走秒悟真实任务链路（/api/agent/start），能读取项目、调用工具、" +
                        "产出可预览的应用；按模型用量扣积分，一次通常几十秒。"
                } else {
                    "侧问：走 /api/agent/btw 单次问答，不扣积分、秒回，适合普通对话；" +
                        "不会改动项目，也不会调工具。"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    @Composable
    override fun AccountExtra(status: AccountStatus, actions: ProviderUiActions) {
        SectionCard {
            SectionLabel("秒悟积分")
            Text(
                text = if (status.creditsKnown) {
                    "可用积分：${status.credits}" + if (status.detail.isNotEmpty()) "（${status.detail}）" else ""
                } else {
                    status.detail.ifEmpty { "尚未读取到积分，点额度刷新重试" }
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlineActionButton(
                text = "每日签到（+2000 积分）",
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                onClick = { actions.onAction(id, status.uid, ACTION_CHECKIN, JsonObject()) },
            )
        }
    }
}
