package io.synapse.app.ui.providers.zcode

import io.synapse.app.R
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Code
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
import io.synapse.app.ui.ChoiceChip
import io.synapse.app.ui.OutlineActionButton
import io.synapse.app.ui.SectionCard
import io.synapse.app.ui.SectionLabel
import io.synapse.app.ui.providers.ProviderUi
import io.synapse.app.ui.providers.ProviderUiActions
import io.synapse.core.gateway.ProviderSettings
import io.synapse.core.pool.AccountStatus
import io.synapse.core.provider.zcode.ZCodeProvider

/**
 * ZCode（GLM Coding Plan）供应商的界面。
 *
 * ## 登录是设备流，但要先选站点
 *
 * ZCode 有三个登录入口，对应两套账号体系：
 *
 * - **Z.ai 国际**（`zai`）：`api.z.ai` 的 Coding Plan，境外网络；
 * - **Z.ai 国内**（`zai_cn`）：zchat.z.ai 登录，但**额度仍在 BigModel**；
 * - **BigModel**（`bigmodel`）：`open.bigmodel.cn`，国内直连。
 *
 * 选错入口的表现是「授权成功了却没有令牌」，所以入口必须显式让用户选，
 * 默认给国内（BigModel）—— 本项目的用户大多在国内网络。
 *
 * ## 额度显示
 *
 * Coding Plan 不暴露「剩余百分比」，所以这里显示的是**套餐名**与 PAT 剩余时间，
 * 界面不做进度条，避免让用户以为那是用量。
 */
object ZCodeUi : ProviderUi {

    override val id: String = ZCodeProvider.ID

    override val iconRes: Int = R.drawable.ic_provider_zcode

    override fun description(): String =
        "GLM Coding Plan / 设备流登录（Z.ai 国际・国内・BigModel）/ Anthropic Messages"

    @Composable
    override fun Icon(modifier: Modifier) {
        Icon(
            Icons.Filled.Code,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = modifier,
        )
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    override fun LoginEntry(accounts: List<AccountStatus>, actions: ProviderUiActions) {
        var site by rememberSaveable { mutableStateOf(SITE_BIGMODEL) }
        var showManual by rememberSaveable { mutableStateOf(false) }
        var keyText by remember { mutableStateOf("") }

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionCard(enterIndex = 0) {
                SectionLabel("登录站点")
                // 三个 chip 放不下一行时自动换行：窄屏上第三个曾被挤成一列竖排
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    ChoiceChip(text = "BigModel（推荐）", selected = site == SITE_BIGMODEL) {
                        site = SITE_BIGMODEL
                    }
                    ChoiceChip(text = "Z.ai 国内", selected = site == SITE_ZAI_CN) {
                        site = SITE_ZAI_CN
                    }
                    ChoiceChip(text = "Z.ai 国际", selected = site == SITE_ZAI) {
                        site = SITE_ZAI
                    }
                }
                Text(
                    text = when (site) {
                        SITE_ZAI -> "国际站：额度在 api.z.ai。国内网络常常连不上这条，需要代理。"
                        SITE_ZAI_CN -> "国内站登录，但额度仍算在 BigModel 上：手机号没在 bigmodel.cn " +
                            "开通 Coding Plan 的话，登录后会提示拿不到凭证。"
                        else -> "国内直连：登录与额度都在 bigmodel.cn，不需要代理。"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    onClick = { actions.onDeviceLogin(id, site) },
                ) {
                    Text("打开 ZCode 授权页")
                }
                Text(
                    text = "点开后浏览器会打开授权页，完成登录并同意授权；回到 App 后会自动换取 " +
                        "API Key 并加入账号池（通常 3~10 秒）。",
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
                    text = if (showManual) "收起手动导入" else "手动粘贴 API Key（备用）",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { showManual = !showManual },
                )
                if (showManual) {
                    OutlinedTextField(
                        value = keyText,
                        onValueChange = { keyText = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("API Key") },
                        supportingText = {
                            Text(
                                "形如 `<id>.<secret>`；也可以在 bigmodel.cn / z.ai 控制台新建一把后粘进来。" +
                                    "导入时会自动探测哪条站点线路可用。",
                                style = MaterialTheme.typography.labelSmall,
                            )
                        },
                        minLines = 2,
                        maxLines = 4,
                    )
                    OutlineActionButton(
                        text = "导入",
                        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                        onClick = {
                            val raw = keyText.trim()
                            if (raw.isEmpty()) {
                                actions.onNotice("请先粘贴 API Key")
                            } else {
                                actions.onImport(id, raw)
                                keyText = ""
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
            SectionLabel("套餐与凭证")
            if (status.memberLevel.isNotEmpty()) {
                Text(
                    text = status.memberLevel,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            } else {
                Text(
                    text = if (status.creditsKnown) "已连接" else "—",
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
                text = "Coding Plan 按 5 小时窗口限流，上游不提供「剩余百分比」，" +
                    "所以这里显示套餐名而不是余额。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    @Composable
    override fun SettingsSection(settings: ProviderSettings, onUpdate: (ProviderSettings) -> Unit) = Unit

    private const val SITE_ZAI = "zai"
    private const val SITE_ZAI_CN = "zai_cn"
    private const val SITE_BIGMODEL = "bigmodel"
}
