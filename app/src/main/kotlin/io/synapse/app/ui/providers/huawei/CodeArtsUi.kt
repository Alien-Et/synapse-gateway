package io.synapse.app.ui.providers.huawei

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Language
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.google.gson.JsonObject
import io.synapse.app.ui.ChoiceChip
import io.synapse.app.ui.QuotaPackBar
import io.synapse.app.ui.RegionSelector
import io.synapse.app.ui.SectionCard
import io.synapse.app.ui.SectionLabel
import io.synapse.app.ui.providers.ProviderUi
import io.synapse.app.ui.providers.ProviderUiActions
import io.synapse.core.pool.AccountStatus
import io.synapse.core.provider.ACTION_CHECKIN

/**
 * 华为码道（CodeArts）的界面。
 *
 * 区域型供应商：国内 / 国外站是两套独立登录的账号，登录前先选站点——
 * 站点写 provider options（`region`），登录按钮把它一起传给引擎（与 Trae 同一模式）。
 */
object CodeArtsUi : ProviderUi {

    override val id = "codearts"

    override val iconRes: Int = io.synapse.app.R.drawable.ic_provider_codearts

    override fun description() = "华为云账号 OAuth 登录，国内 / 国际站各登一次"

    @Composable
    override fun Icon(modifier: Modifier) {
        Icon(
            Icons.Filled.Cloud,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = modifier,
        )
    }

    @Composable
    override fun LoginEntry(accounts: List<AccountStatus>, actions: ProviderUiActions) {
        var global by rememberSaveable { mutableStateOf(false) }
        SectionCard(enterIndex = 0) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            ) {
                Icon(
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
            SectionLabel(if (global) "登录 · 国际站（ap-southeast-1）" else "登录 · 国内站")
            Button(
                onClick = { actions.onWebLogin(id, if (global) "global" else "cn") },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (global) "在浏览器中打开华为云国际站登录页" else "在浏览器中打开华为云登录页")
            }
        }
    }

    @Composable
    override fun AccountExtra(status: AccountStatus, actions: ProviderUiActions) {
        val packs = actions.creditPacksOf(id, status.uid)
        LaunchedEffect(id, status.uid) {
            if (packs.isEmpty()) {
                actions.onLoadCreditPacks(id, status.uid)
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (status.actionHint.isNotEmpty()) {
                Text(
                    text = status.actionHint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            // 国际站没有「每日领取」（上游回 HDN.1000），只给国内账号渲染签到入口。
            if (actions.regionOf(id, status.uid) != "global") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ChoiceChip("签到", false) {
                        actions.onAction(id, status.uid, ACTION_CHECKIN, JsonObject())
                    }
                }
            }
            if (packs.isEmpty()) {
                if (status.detail.isNotEmpty()) {
                    Text(
                        text = status.detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                return@Column
            }
            for (pack in packs) {
                QuotaPackBar(pack)
            }
        }
    }

}
