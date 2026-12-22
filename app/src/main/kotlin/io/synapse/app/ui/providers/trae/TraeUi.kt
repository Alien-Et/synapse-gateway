package io.synapse.app.ui.providers.trae

import io.synapse.app.R
import androidx.compose.foundation.background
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
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material3.Button
import androidx.compose.material3.Icon as MaterialIcon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.google.gson.JsonObject
import io.synapse.app.ui.AccountCardShell
import io.synapse.app.ui.AccountRenameDialog
import io.synapse.app.ui.ChoiceChip
import io.synapse.app.ui.OutlineActionButton
import io.synapse.app.ui.PagedAccountList
import io.synapse.app.ui.RegionSelector
import io.synapse.app.ui.SectionCard
import io.synapse.app.ui.SectionLabel
import io.synapse.app.ui.accountStatusText
import io.synapse.app.ui.providers.ProviderUi
import io.synapse.app.ui.providers.ProviderUiActions
import io.synapse.core.pool.AccountStatus
import io.synapse.core.provider.ACTION_CHECKIN
import io.synapse.core.provider.trae.TraeRegion

object TraeUi : ProviderUi {

    override val id: String = "trae"

    override val iconRes: Int = R.drawable.ic_provider_trae

    // 国内 / 国际是两套独立账号：账号列表由本组件按滑块区域过滤后自行渲染
    override val managesOwnAccounts: Boolean get() = true

    override fun description(): String = "网页登录导入，走 SOLO 免费通道（国内/国外）"

    @Composable
    override fun Icon(modifier: Modifier) {
        MaterialIcon(
            imageVector = Icons.Filled.SmartToy,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = modifier,
        )
    }

    @Composable
    override fun LoginEntry(accounts: List<AccountStatus>, actions: ProviderUiActions) {
        var expanded by remember { mutableStateOf(false) }
        var raw by remember { mutableStateOf("") }
        // 滑块状态持久化在供应商设置里（region=cn/global）；引擎开登录页时按它选 host
        var global by rememberSaveable {
            mutableStateOf(actions.providerOptionOf(id, "region", "cn") == "global")
        }
        val region = if (global) TraeRegion.INTL.id else TraeRegion.CN.id

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionCard(enterIndex = 0) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        MaterialIcon(
                            Icons.Filled.Language,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                        SectionLabel("服务区域")
                    }
                    RegionSelector(
                        isGlobal = global,
                        onSelectGlobal = { isGlobal ->
                            global = isGlobal
                            actions.onUpdateProviderOption(id, "region", if (isGlobal) "global" else "cn")
                        },
                    )
                }
                SectionLabel(if (global) "登录 · 国外 trae.ai" else "登录 · 国内版 trae.cn")
                Button(
            shape = MaterialTheme.shapes.medium,

                    onClick = { actions.onWebLogin(id, region) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (global) "在浏览器中打开 Trae 国外登录页" else "在浏览器中打开 Trae 登录页")
                }
                OutlineActionButton(
                    text = if (expanded) "收起粘贴导入" else "粘贴凭证 JSON 导入",
                ) { expanded = !expanded }
                if (expanded) {
                    OutlinedTextField(
            shape = MaterialTheme.shapes.medium,

                        value = raw,
                        onValueChange = { raw = it },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 3,
                        maxLines = 8,
                        label = { Text("回调链接 / 凭证 JSON") },
                    )
                    Button(
            shape = MaterialTheme.shapes.medium,

                        onClick = {
                            actions.onImport(id, raw.trim())
                            raw = ""
                        },
                        enabled = raw.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("导入")
                    }
                }
            }
            if (accounts.isNotEmpty()) {
                AccountRegionSection(global, accounts, actions)
            }
        }
    }

    /** 按当前滑块区域过滤账号：国内版只列 trae.cn 账号，国际版只列 trae.ai 账号。 */
    @Composable
    private fun AccountRegionSection(global: Boolean, accounts: List<AccountStatus>, actions: ProviderUiActions) {
        val current = if (global) "global" else "cn"
        val scoped = remember(accounts, current) { accounts.filter { actions.regionOf(id, it.uid) == current } }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (scoped.isEmpty()) {
                SectionCard(enterIndex = 1) {
                    SectionLabel("账号")
                    Text(
                        text = if (global) "还没有国外账号，先登录" else "还没有国内版账号，先登录",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                return
            }
            SectionCard(enterIndex = 1) {
                SectionLabel("账号 · ${scoped.size} 个")
                PagedAccountList(scoped, keyOf = { it.uid }) { _, account ->
                    AccountBlock(account, actions)
                }
                OutlineActionButton("刷新额度") { actions.onRefreshCredits(id, null) }
            }
        }
    }

    @Composable
    private fun AccountBlock(status: AccountStatus, actions: ProviderUiActions) {
        var renaming by remember(status.uid) { mutableStateOf(false) }
        AccountCardShell(
            account = status,
            providerId = id,
            actions = actions,
            onRename = { renaming = true },
            extra = { AccountExtra(status, actions) },
        )
        if (renaming) {
            AccountRenameDialog(
                account = status,
                onDismiss = { renaming = false },
                onConfirm = { actions.onRenameAccount(id, status.uid, it) },
            )
        }
    }

    @Composable
    override fun AccountExtra(status: AccountStatus, actions: ProviderUiActions) {
        val deviceId = actions.deviceIdOf(id, status.uid)
        var manual by remember(status.uid) { mutableStateOf("") }

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("额度", style = MaterialTheme.typography.titleSmall)
            Text(
                text = if (status.creditsKnown) status.credits.toString() else "—",
                style = MaterialTheme.typography.bodyMedium,
            )
            if (status.detail.isNotEmpty()) {
                Text(
                    text = status.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // 国际版没有签到制度，只给国内账号渲染签到入口（设备指纹校验也只对国内有效）
            if (actions.regionOf(id, status.uid) != "global") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ChoiceChip("签到", false) {
                        actions.onAction(id, status.uid, ACTION_CHECKIN, JsonObject())
                    }
                }
            }
            Text("设备指纹", style = MaterialTheme.typography.titleSmall)
            Text(
                text = deviceId.ifEmpty { "—" },
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                text = "设备指纹用于签到校验，非数字格式会被上游拒绝。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ChoiceChip("重新生成", false) { actions.onRegenerateDeviceId(id, status.uid) }
            }
            OutlinedTextField(
            shape = MaterialTheme.shapes.medium,

                value = manual,
                onValueChange = { manual = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("手动填写设备指纹") },
            )
            Button(
            shape = MaterialTheme.shapes.medium,

                onClick = {
                    actions.onSetDeviceId(id, status.uid, manual.trim())
                    manual = ""
                },
                enabled = manual.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("保存")
            }
        }
    }
}
