package io.synapse.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.synapse.app.ui.providers.ProviderUiActions
import io.synapse.app.ui.providers.ProviderUiRegistry
import io.synapse.core.gateway.AccountRoutingPolicy
import io.synapse.core.gateway.ProviderSettings
/**
 * 供应商详情：登录入口 + 账号列表 + 专属设置。
 *
 * 账号卡片里的「专属信息区」由该供应商自己的 UI 组件渲染（[ProviderUiRegistry]），
 * 所以这里不需要认识设备指纹、签到、兑换码这些概念。
 */
@Composable
fun ProviderDetailScreen(
    providerId: String,
    state: AppUiState,
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onEditCustom: (String) -> Unit,
) {
    val ui = remember(providerId) { ProviderUiRegistry.require(providerId) }
    val info = state.providerOf(providerId)
    val accounts = state.accountsOf(providerId)

    // 缓存回调集合：30+ 个 lambda 每次重组重建会让账号卡片永远无法跳过重组。
    // creditPacks/taskLists 随 state 变化，用 rememberUpdatedState 读取最新值。
    val creditPacks = rememberUpdatedState(state.creditPacks)
    val taskLists = rememberUpdatedState(state.taskLists)
    val pointsBills = rememberUpdatedState(state.pointsBills)
    val actions = remember(viewModel, providerId) {
        ProviderUiActions(
            // 登录一律交给系统浏览器：本机 WebView 渲染异常（整页缩放错乱、输入框文字镜像），
            // 网关会在本地临时监听回调端口接住登录结果。
            onWebLogin = { id, region -> viewModel.beginBrowserLogin(id, region) },
            onDeviceLogin = { id, region -> viewModel.beginDeviceLogin(id, region) },
            onSmsLogin = { id, phone, code, ccode, onResult ->
                if (code.isEmpty()) {
                    viewModel.sendSmsCode(id, phone, ccode, onResult)
                } else {
                    viewModel.smsLogin(id, phone, code, ccode, onResult)
                }
            },
            onPasswordLogin = { id, phone, password, onResult ->
                viewModel.passwordLogin(id, phone, password, onResult)
            },
            onFetchHumanCheck = { id, phone, onResult -> viewModel.fetchHumanCheck(id, phone, onResult) },
            onHumanCheckPassed = { id -> viewModel.notifyHumanCheckPassed(id) },
            requiresHumanCheck = { id -> viewModel.requiresHumanCheck(id) },
            onImport = { id, raw -> viewModel.importCredentials(id, raw) },
            onAddCustomAccount = { id, nickname, apiKey, models -> viewModel.addCustomAccount(id, nickname, apiKey, models) },
            onRenameAccount = { id, uid, nickname -> viewModel.renameAccount(id, uid, nickname) },
            accountApiKeyOf = { id, uid -> viewModel.accountApiKey(id, uid) },
            onRefreshCredits = { id, uid -> viewModel.refreshCredits(id, uid) },
            onOpenVerification = { id, uid, url -> viewModel.openVerificationPage(id, uid, url) },
            onAction = { id, uid, action, payload -> viewModel.performAction(id, uid, action, payload) },
            onToggleAccount = { id, uid, enabled -> viewModel.setAccountEnabled(id, uid, enabled) },
            onRemoveAccount = { id, uid -> viewModel.removeAccount(id, uid) },
            onUpdateSecret = { id, uid, secret, notice ->
                viewModel.updateAccountSecret(id, uid, secret)
                viewModel.notice(notice)
            },
            deviceIdOf = { id, uid -> viewModel.deviceIdOf(id, uid) },
            regionOf = { id, uid -> viewModel.accountRegion(id, uid) },
            providerOptionOf = { id, key, fallback -> viewModel.providerOption(id, key, fallback) },
            onUpdateProviderOption = { id, key, value -> viewModel.updateProviderOption(id, key, value) },
            creditPacksOf = { id, uid ->
                creditPacks.value["$id/$uid"].orEmpty()
            },
            onLoadCreditPacks = { id, uid -> viewModel.loadCreditPacks(id, uid) },
            taskListOf = { id, uid -> taskLists.value["$id/$uid"] },
            onLoadTaskList = { id, uid -> viewModel.loadTaskList(id, uid) },
            pointsBillsOf = { id, uid -> pointsBills.value["$id/$uid"] },
            onLoadPointsBills = { id, uid -> viewModel.loadPointsBills(id, uid) },
            onRegenerateDeviceId = { id, uid -> viewModel.regenerateDeviceId(id, uid) },
            onSetDeviceId = { id, uid, value -> viewModel.setDeviceId(id, uid, value) },
            onNotice = { viewModel.notice(it) },
            onMoveAccountPriority = { id, uid, up -> viewModel.moveAccountPriority(id, uid, up) },
        )
    }

    PageScaffold(
        title = info?.displayName ?: providerId,
        subtitle = "${accounts.size} 个账号 · 可用 ${accounts.count { it.usable }}",
        leading = {
            Icon(
                Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = "返回",
                tint = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier
                    .clickable(onClick = onBack)
                    .padding(6.dp),
            )
        },
        // 自定义供应商：直接复用新建页那套表单，两个入口卡片与功能完全一致
    ) {
        if (providerId.startsWith(ProviderUiRegistry.CUSTOM_PREFIX)) {
            io.synapse.app.ui.providers.custom.CustomProviderDetailBody(
                providerId = providerId,
                viewModel = viewModel,
                actions = actions,
                onDeleted = onBack,
            )
            return@PageScaffold
        }

        // LoginEntry 自带卡片，这里不再包一层，避免双层卡片
        ui.LoginEntry(accounts, actions)

        // 账号列表由供应商组件自管（如 WorkBuddy 按国内外分区）时，不再重复渲染通用账号卡
        if (accounts.isNotEmpty() && !ui.managesOwnAccounts) {
            SectionCard(enterIndex = 0) {
                SectionLabel("账号")
                PagedAccountList(accounts, keyOf = { it.uid }) { pageIndex, account ->
                    AccountRow(account, ui, actions, index = pageIndex)
                }
                OutlineActionButton("刷新额度") { actions.onRefreshCredits(providerId, null) }
            }
        }

        AccountRoutingSection(
            settings = viewModel.providerSettings(providerId),
            onUpdate = { updated -> viewModel.updateProviderSettings(providerId, updated) },
        )

        ui.SettingsSection(viewModel.providerSettings(providerId)) { updated ->
            viewModel.updateProviderSettings(providerId, updated)
        }
    }
}

/**
 * 账号路由：轮流（默认）/ 用量均衡 / 到期优先。
 *
 * 写进 `provider.options["accountRouting"]`；只影响新对话第一次选号，
 * 会话粘性 / 冷却 / 停用 / 空额度跳过 / 失败换号都不变。
 */
@Composable
private fun AccountRoutingSection(settings: ProviderSettings, onUpdate: (ProviderSettings) -> Unit) {
    // 本地镜像：点击先反转本地状态立即刷新，再异步落库（与豆包 / 秒悟同一做法）
    var current by remember(settings.options) { mutableStateOf(AccountRoutingPolicy.mode(settings)) }

    fun apply(mode: String) {
        if (current == mode) return
        current = mode
        onUpdate(settings.copy(options = settings.options + (AccountRoutingPolicy.OPTION_KEY to mode)))
    }

    val (description, footnote) = when (current) {
        AccountRoutingPolicy.USAGE ->
            "用量均衡：优先用剩余额度比例最高的账号（按额度包剩余百分比计算，不同套餐也能公平比较）；" +
                "读不到比例时退回按余额比较。" to
                "额度包数据最多每 2 分钟刷新一次，读取期间先按余额/优先级选号，不会卡住请求。"
        AccountRoutingPolicy.PACE ->
            "到期优先：优先用快过期的额度（剩余比例 ÷ 距到期小时数，最紧急的先消耗）；" +
                "没有到期时间的数据时按用量均衡的方式比较。" to
                "只有带重置/到期时间的额度包参与（如谷歌、ChatGPT、Trae）；其它供应商自动回退到用量均衡。"
        else ->
            "轮流（默认）：按账号优先级、余额从高到低依次使用；和现在的选号方式完全一样。" to
                "不额外读取额度包，不会增加任何上游请求。"
    }

    SectionCard {
        SectionLabel("账号路由")
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ChoiceChip(
                text = "轮流",
                selected = current == AccountRoutingPolicy.ROTATE,
            ) { apply(AccountRoutingPolicy.ROTATE) }
            ChoiceChip(
                text = "用量均衡",
                selected = current == AccountRoutingPolicy.USAGE,
            ) { apply(AccountRoutingPolicy.USAGE) }
            ChoiceChip(
                text = "到期优先",
                selected = current == AccountRoutingPolicy.PACE,
            ) { apply(AccountRoutingPolicy.PACE) }
        }
        Text(
            text = description,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = footnote,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
        )
    }
}

@Composable
private fun AccountRow(
    account: io.synapse.core.pool.AccountStatus,
    ui: io.synapse.app.ui.providers.ProviderUi,
    actions: ProviderUiActions,
    index: Int,
) {
    // 账号可改名:名字只存本机状态,不写凭证(见 AccountPool.setCustomName)
    var renaming by remember(account.uid) { mutableStateOf(false) }
    AccountCardShell(
        account = account,
        providerId = account.providerId,
        actions = actions,
        modifier = Modifier.fillMaxWidth().staggeredAppear(index),
        onRename = { renaming = true },
        extra = { ui.AccountExtra(account, actions) },
        footer = {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                var confirm by remember { mutableStateOf(false) }
                LinkText("删除账号") { confirm = true }
                if (confirm) {
                    ConfirmDestructiveDialog(
                        title = "删除这个账号？",
                        body = "本地保存的凭证会被清除，之后要重新登录才能再用。此操作不可撤销。",
                        onConfirm = { actions.onRemoveAccount(account.providerId, account.uid) },
                        onDismiss = { confirm = false },
                    )
                }
            }
        },
    )
    if (renaming) {
        AccountRenameDialog(
            account = account,
            onDismiss = { renaming = false },
            onConfirm = { actions.onRenameAccount(account.providerId, account.uid, it) },
        )
    }
}

@Composable
private fun LinkText(text: String, onClick: () -> Unit) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.clickable(onClick = onClick),
    )
}
